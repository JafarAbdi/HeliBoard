#include "engine.h"

#include "llama-cpp.h"
#include "transcribe.h"
#include "unicode.h"

#ifdef __ANDROID__
#include <android/log.h>
#include <fstream>
#include <sched.h>
#include <unistd.h>
#endif

#include <algorithm>
#include <chrono>
#include <filesystem>
#include <limits>
#include <stdexcept>
#include <string>
#include <string_view>

namespace pixel_voice {
namespace {

// Cohere Transcribe 2 rejects audio shorter than two 10 ms frame hops (320 samples at 16 kHz).
constexpr size_t kMinAudioSamples = 320;
// why: measured on Pixel 10 (5 big cores + 1 prime), Cohere uses 5 encoder threads and 1 decoder thread.
constexpr int kThreads = 5;
// why: measured on Pixel 10 with cached head, 4 big-core threads took 0.76-1.03 s short, 2.09-2.34 s long vs 1.0-1.2 / 2.6-3.1 s with 5 unpinned. 5 pinned tied; 6 took 2.5-2.7 s long.
constexpr int kRefinerThreads = 4;

#ifdef __ANDROID__
struct RefinerAffinity {
    cpu_set_t saved;
    bool pinned = false;

    RefinerAffinity() {
        const long count = sysconf(_SC_NPROCESSORS_CONF);
        if (count <= 0 || count > CPU_SETSIZE || sched_getaffinity(0, sizeof(saved), &saved)) return;
        int capacity[CPU_SETSIZE];
        int peak = 0;
        for (int i = 0; i < count; ++i) {
            std::ifstream file("/sys/devices/system/cpu/cpu" + std::to_string(i) + "/cpu_capacity");
            if (!(file >> capacity[i])) return;
            peak = std::max(peak, capacity[i]);
        }
        cpu_set_t big;
        CPU_ZERO(&big);
        for (int i = 0; i < count; ++i) {
            if (capacity[i] * 2 >= peak && CPU_ISSET(i, &saved)) CPU_SET(i, &big);
        }
        pinned = sched_setaffinity(0, sizeof(big), &big) == 0;
    }

    ~RefinerAffinity() {
        if (pinned) sched_setaffinity(0, sizeof(saved), &saved);
    }
};
#endif

constexpr char kWhitespace[] = " \t\r\n\f\v";

std::string trim(const std::string & text) {
    const auto start = text.find_first_not_of(kWhitespace);
    return start == std::string::npos ? "" : text.substr(start, text.find_last_not_of(kWhitespace) - start + 1);
}

size_t words(const std::string & text) {
    size_t count = 0;
    size_t start = text.find_first_not_of(kWhitespace);
    while (start != std::string::npos) {
        ++count;
        start = text.find_first_not_of(kWhitespace, text.find_first_of(kWhitespace, start));
    }
    return count;
}

std::string status_message(int status, const char * operation) {
    const char * detail = transcribe_status_string(status);
    return std::string(operation) + " failed: " + (detail == nullptr ? "unknown status" : detail);
}

}

std::string RefineRequest::before_text() const {
    std::string text;
    std::vector<size_t> starts;
    bool space = true;
    for (auto c : unicode_cpts_from_utf8(before_cursor)) {
        if (unicode_cpt_flags_from_cpt(c).is_whitespace) {
            space = true;
            continue;
        }
        if (space) {
            if (!text.empty()) text += ' ';
            starts.push_back(text.size());
            space = false;
        }
        text += unicode_cpt_to_utf8(c);
    }
    constexpr size_t training_words = 40;
    return starts.size() > training_words ? text.substr(starts[starts.size() - training_words]) : text;
}

std::string RefineRequest::join(const std::string & raw) const {
    auto before = unicode_cpts_from_utf8(before_cursor);
    while (!before.empty() && (before.back() == ' ' || before.back() == '\t')) before.pop_back();
    if (before.empty() || before.back() == '\n' || before.back() == '\r') return raw;
    while (!before.empty() && unicode_cpt_flags_from_cpt(before.back()).is_whitespace) before.pop_back();
    constexpr std::u32string_view closing = U"'\")]";
    while (!before.empty() && closing.find(before.back()) != closing.npos) before.pop_back();
    if (before.empty()) return raw;
    const auto last = before.back();
    const auto end = unicode_cpt_flags_from_cpt(last);
    if (!end.is_letter && !end.is_number && last != ',' && last != ';') return raw;

    size_t offset = 0;
    while (offset < raw.size()) {
        const size_t lead = offset;
        const auto first = unicode_cpt_from_utf8(raw, offset);
        const auto flags = unicode_cpt_flags_from_cpt(first);
        if (flags.is_whitespace) continue;
        if (!flags.is_letter || !flags.is_uppercase) return raw;
        const size_t rest = offset;
        bool pronoun = first == 'I';
        while (offset < raw.size()) {
            const bool second = offset == rest;
            const auto c = unicode_cpt_from_utf8(raw, offset);
            const auto next = unicode_cpt_flags_from_cpt(c);
            if (next.is_whitespace) break;
            if (next.is_uppercase || (pronoun && second && (c == '\'' || c == U'’'))) return raw;
            if (next.is_letter || next.is_number || c == '_' || c == '\'' || c == U'’') pronoun = false;
        }
        if (pronoun) return raw;
        return raw.substr(0, lead) + unicode_cpt_to_utf8(unicode_tolower(first)) + raw.substr(rest);
    }
    return raw;
}

struct Engine::Refiner {
    llama_model_ptr model;
    llama_context_ptr context;
    llama_sampler_ptr sampler;
    const llama_vocab * vocab;
    std::string cached_head;
    std::vector<uint8_t> state;

    std::string generate(const std::string & raw, const std::string & mode_line, const RefineRequest & request,
                         int & prompt_tokens, int & generated) {
        std::string head =
            "<|startoftext|><|im_start|>system\nRewrite the raw dictation transcript into the exact text "
            "the speaker intended. Fix recognition errors and technical terms, keep the speaker's wording "
            "and casing style, do not add or drop content.\n" + mode_line;
        if (!request.vocabulary.empty()) head += "\nVocabulary the speaker may use: " + request.vocabulary;
        const auto before = request.before_text();
        std::string tail;
        if (!before.empty()) tail = "\nBefore cursor: " + before;
        tail += "<|im_end|>\n<|im_start|>user\n" + request.join(raw) + "<|im_end|>\n<|im_start|>assistant\n<think></think>";
        auto * ctx = context.get();
        std::vector<llama_token> tokens(llama_n_ctx(ctx));
        auto tokenize = [&](const std::string & text) {
            return llama_tokenize(vocab, text.data(), text.size(), tokens.data(), tokens.size(), false, true);
        };
        const int raw_tokens = tokenize(raw);
        const int head_tokens = tokenize(head);
        if (raw_tokens <= 0 || head_tokens <= 0) return {};
        // why: LFM's recurrent state cannot be rewound by removing a suffix of the KV cache.
        auto memory = llama_get_memory(ctx);
        llama_memory_clear(memory, true);
        if (head != cached_head || state.empty() || !llama_state_seq_set_data(ctx, state.data(), state.size(), 0)) {
            if (head == cached_head) llama_memory_clear(memory, true);
            if (llama_decode(ctx, llama_batch_get_one(tokens.data(), head_tokens)) != 0) return {};
            cached_head = head;
            state.clear();
            state.resize(llama_state_seq_get_size(ctx, 0));
            if (!state.empty()) state.resize(llama_state_seq_get_data(ctx, state.data(), state.size(), 0));
        }
        const int tail_tokens = tokenize(tail);
        if (tail_tokens <= 0) return {};
        prompt_tokens = head_tokens + tail_tokens;
        llama_sampler_reset(sampler.get());
        auto batch = llama_batch_get_one(tokens.data(), tail_tokens);
        const int limit = raw_tokens * 3 / 2 + 32;
        while (generated < limit) {
            if (prompt_tokens + generated > static_cast<int>(tokens.size()) || llama_decode(ctx, batch) != 0) {
                return {};
            }
            const llama_token token = llama_sampler_sample(sampler.get(), ctx, -1);
            if (llama_vocab_is_eog(vocab, token)) {
                break;
            }
            tokens[generated++] = token;
            batch = llama_batch_get_one(&tokens[generated - 1], 1);
        }
        const int bytes = -llama_detokenize(vocab, tokens.data(), generated, nullptr, 0, false, false);
        std::string output(bytes, '\0');
        const int written = llama_detokenize(vocab, tokens.data(), generated, output.data(), bytes, false, false);
        if (written < 0) {
            return {};
        }
        output.resize(written);
        return trim(output);
    }
};

Engine::Engine() = default;

Engine::~Engine() {
    release();
}

void Engine::load(const std::string & model_path) {
    if (model_path.empty()) {
        throw std::invalid_argument("model path is empty");
    }
    release();

    transcribe_model_load_params load_params;
    transcribe_model_load_params_init(&load_params);
    load_params.backend = TRANSCRIBE_BACKEND_CPU;
    transcribe_status status = transcribe_model_load_file(model_path.c_str(), &load_params, &model_);
    if (status != TRANSCRIBE_OK) {
        model_ = nullptr;
        throw std::runtime_error(status_message(status, "model load"));
    }

    try {
        transcribe_capabilities capabilities;
        transcribe_capabilities_init(&capabilities);
        check_status(transcribe_model_get_capabilities(model_, &capabilities), "capability query");
        if (capabilities.native_sample_rate != 16000) {
            throw std::runtime_error("model does not accept 16 kHz audio");
        }
        if (!transcribe_model_supports(model_, TRANSCRIBE_FEATURE_CANCELLATION)) {
            throw std::runtime_error("model does not support cancellation");
        }
        supports_transcript_style_ =
            transcribe_model_supports(model_, TRANSCRIBE_FEATURE_TRANSCRIPT_STYLE);

        transcribe_session_params session_params;
        transcribe_session_params_init(&session_params);
        session_params.n_threads = kThreads;
        session_params.kv_type = TRANSCRIBE_KV_TYPE_F16;
        status = transcribe_session_init(model_, &session_params, &session_);
        check_status(status, "session creation");
        transcribe_set_abort_callback(session_, &Engine::abort_requested, &cancelled_);
        refiner_path_ = std::filesystem::path(model_path).replace_filename("phonon-refiner-1.7b-Q4_K_S-e4.gguf");
    } catch (...) {
        release();
        throw;
    }
}

void Engine::start(const RefineRequest & request) {
    const auto & mode = request.mode;
    if (session_ == nullptr) {
        throw std::logic_error("model is not loaded");
    }
    if (active_) {
        throw std::logic_error("recording is already active");
    }
    if (mode == "OFF") mode_line_.clear();
    else if (mode == "MINIMAL") mode_line_ = "Writing mode: minimal (notes and documents).";
    else if (mode == "CASUAL") mode_line_ = "Writing mode: casual (a chat message).";
    else if (mode == "FORMAL") mode_line_ = "Writing mode: formal (an email or document).";
    else if (mode == "PROMPT") mode_line_ = "Writing mode: prompt (an instruction to an AI assistant).";
    else throw std::invalid_argument("unknown writing mode");
    request_ = request;
    cancelled_.store(false, std::memory_order_release);
    float_pcm_.clear();
    active_ = true;
}

std::string Engine::feed(const int16_t * pcm, size_t sample_count) {
    if (!active_) {
        throw std::logic_error("recording is not active");
    }
    if (pcm == nullptr || sample_count == 0) {
        throw std::invalid_argument("audio block is empty");
    }
    if (cancelled_.load(std::memory_order_acquire)) {
        active_ = false;
        float_pcm_.clear();
        check_status(TRANSCRIBE_ERR_ABORTED, "audio feed");
    }
    const size_t max_samples = static_cast<size_t>(std::numeric_limits<int>::max());
    if (sample_count > max_samples || float_pcm_.size() > max_samples - sample_count) {
        throw std::invalid_argument("audio buffer is too large");
    }

    const size_t base = float_pcm_.size();
    float_pcm_.resize(base + sample_count);
    for (size_t i = 0; i < sample_count; ++i) {
        float_pcm_[base + i] = static_cast<float>(pcm[i]) / 32768.0f;
    }
    return {};
}

Transcript Engine::finish() {
    if (!active_) {
        throw std::logic_error("recording is not active");
    }
    active_ = false;
    if (cancelled_.load(std::memory_order_acquire)) {
        float_pcm_.clear();
        check_status(TRANSCRIBE_ERR_ABORTED, "transcribe");
    }
    if (float_pcm_.size() < kMinAudioSamples) {
        float_pcm_.clear();
        return {};
    }

    transcribe_run_params run_params;
    transcribe_run_params_init(&run_params);
    // Automatic language detection across all 14 supported languages.
    run_params.language = nullptr;
    run_params.timestamps = TRANSCRIBE_TIMESTAMPS_NONE;
    if (supports_transcript_style_) {
        run_params.transcript_style = TRANSCRIBE_TRANSCRIPT_STYLE_CLEAN;
    }

    const transcribe_status status = transcribe_run(
        session_, float_pcm_.data(), static_cast<int>(float_pcm_.size()), &run_params);
    float_pcm_.clear();
    check_status(status, "transcribe");
    if (transcribe_was_truncated(session_)) {
        throw std::runtime_error("transcribe failed: transcript was truncated");
    }
    const char * text = transcribe_full_text(session_);
    Transcript result{text == nullptr ? "" : text, {}};
    result.text = mode_line_.empty() ? result.raw : refine(result.raw);
    return result;
}

void Engine::ensure_refiner() {
    if (refiner_) {
        return;
    }
    try {
        if (!std::filesystem::exists(refiner_path_)) {
            return;
        }
        llama_backend_init();
        auto next = std::make_unique<Refiner>();
        auto model_params = llama_model_default_params();
        model_params.n_gpu_layers = 0;
        model_params.load_mode = LLAMA_LOAD_MODE_MMAP;
        next->model.reset(llama_model_load_from_file(refiner_path_.c_str(), model_params));
        if (!next->model) {
            throw std::runtime_error("model load failed");
        }
        auto params = llama_context_default_params();
        params.n_ctx = 2048;
        params.n_threads = params.n_threads_batch = kRefinerThreads;
        next->context.reset(llama_init_from_model(next->model.get(), params));
        next->sampler.reset(llama_sampler_init_greedy());
        next->vocab = llama_model_get_vocab(next->model.get());
        if (!next->context || !next->sampler || !next->vocab) {
            throw std::runtime_error("initialization failed");
        }
        llama_set_abort_callback(next->context.get(), &Engine::abort_requested, &cancelled_);
        refiner_ = std::move(next);
    } catch (...) {
#ifdef __ANDROID__
        __android_log_print(ANDROID_LOG_WARN, "PixelVoice", "Refiner load failed");
#endif
    }
}

std::string Engine::refine(const std::string & transcript) {
#ifdef __ANDROID__
    const auto start = std::chrono::steady_clock::now();
#endif
    int prompt_tokens = 0;
    int generated = 0;
    std::string output;
    try {
        const auto raw = trim(transcript);
        if (!raw.empty()) {
#ifdef __ANDROID__
            RefinerAffinity affinity;
#endif
            ensure_refiner();
            if (refiner_ && !cancelled_.load()) {
                output = refiner_->generate(raw, mode_line_, request_, prompt_tokens, generated);
                if (words(output) > 1.2 * words(raw) + 20) {
                    output.clear();
                }
            }
        }
    } catch (...) {
        output.clear();
    }
    if (cancelled_.load(std::memory_order_acquire)) {
        check_status(TRANSCRIBE_ERR_ABORTED, "transcribe");
    }
#ifdef __ANDROID__
    const auto elapsed = std::chrono::steady_clock::now() - start;
    __android_log_print(output.empty() && refiner_ && !transcript.empty() ? ANDROID_LOG_WARN : ANDROID_LOG_INFO,
        "PixelVoice", "refine %.0f ms prompt_tokens=%d generated_tokens=%d fell_back=%s",
        std::chrono::duration<double, std::milli>(elapsed).count(), prompt_tokens, generated,
        output.empty() ? "yes" : "no");
#endif
    return output.empty() ? transcript : output;
}

void Engine::cancel() noexcept {
    cancelled_.store(true, std::memory_order_release);
}

void Engine::reset() noexcept {
    active_ = false;
    cancelled_.store(false, std::memory_order_release);
    float_pcm_.clear();
}

bool Engine::abort_requested(void * user_data) noexcept {
    if (user_data == nullptr) {
        return true;
    }
    return static_cast<std::atomic<bool> *>(user_data)->load(std::memory_order_acquire);
}

void Engine::check_status(int status, const char * operation) const {
    if (status != TRANSCRIBE_OK) {
        throw std::runtime_error(status_message(status, operation));
    }
}

void Engine::release() noexcept {
    refiner_.reset();
    refiner_path_.clear();
    if (session_ != nullptr) {
        transcribe_session_free(session_);
        session_ = nullptr;
    }
    if (model_ != nullptr) {
        transcribe_model_free(model_);
        model_ = nullptr;
    }
    active_ = false;
    supports_transcript_style_ = false;
    cancelled_.store(false, std::memory_order_release);
    float_pcm_.clear();
}

}
