#include "engine.h"

#include "ggml-cpu.h"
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
// why: measured on Pixel 10 (KleidiAI=ON, OpenMP=OFF), n_rs_seq=4 cuts decode 1.20x short, 1.33x medium, 2.00x long with exact greedy parity.
constexpr int kLookupMaxDraft = 4;

struct BatchGuard {
    llama_batch batch;
    explicit BatchGuard(int32_t capacity) : batch(llama_batch_init(capacity, 0, 1)) {}
    ~BatchGuard() { llama_batch_free(batch); }
    BatchGuard(const BatchGuard &) = delete;
    BatchGuard & operator=(const BatchGuard &) = delete;
};

void lookup_propose(const std::vector<llama_token> & user_toks,
                    const std::vector<llama_token> & out,
                    int & cursor,
                    std::vector<llama_token> & draft) {
    draft.clear();
    const int ulen = static_cast<int>(user_toks.size());
    if (ulen < 2 || out.empty()) return;

    auto try_ngram = [&](int n, int max_start_pos) -> bool {
        if (static_cast<int>(out.size()) < n || ulen <= n) return false;
        const int lim = std::min(ulen - n - 1, max_start_pos);
        if (lim < 0) return false;
        const int tail0 = static_cast<int>(out.size()) - n;
        auto match_at = [&](int rel) -> bool {
            for (int j = 0; j < n; ++j) {
                if (user_toks[rel + j] != out[tail0 + j]) return false;
            }
            return true;
        };
        int hit = -1;
        const int start_min = std::max(0, std::min(cursor - 4, lim));
        for (int rel = start_min; rel <= lim; ++rel) {
            if (match_at(rel)) { hit = rel + n; break; }
        }
        if (hit < 0) {
            for (int rel = 0; rel < start_min; ++rel) {
                if (match_at(rel)) { hit = rel + n; break; }
            }
        }
        if (hit < 0) return false;
        const int take = std::min(kLookupMaxDraft, ulen - hit);
        if (take <= 0) return false;
        for (int j = 0; j < take; ++j) draft.push_back(user_toks[hit + j]);
        cursor = hit;
        return true;
    };

    if (try_ngram(3, ulen - 4)) return;
    if (try_ngram(2, ulen - 3)) return;
    if (out.size() <= 3) try_ngram(1, std::min(8, ulen - 2));
}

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
    struct FreeThreadpool {
        void operator()(ggml_threadpool * pool) const { ggml_threadpool_free(pool); }
    };

    llama_model_ptr model;
    // why: members are destroyed in reverse order, and the context uses the pool until it is destroyed.
    std::unique_ptr<ggml_threadpool, FreeThreadpool> threadpool;
    llama_context_ptr context;
    llama_sampler_ptr sampler;
    const llama_vocab * vocab;
    std::string cached_head;
    std::vector<uint8_t> state;
    std::string prefilled_head;
    std::string prefilled_before;
    int head_tokens = 0;
    int prefix_len = 0;
    bool prefix_ready = false;

    std::vector<llama_token> tokenize_all(const std::string & text) const {
        const int n = -llama_tokenize(vocab, text.data(), text.size(), nullptr, 0, false, true);
        if (n <= 0) return {};
        std::vector<llama_token> out(n);
        const int w = llama_tokenize(vocab, text.data(), text.size(), out.data(), out.size(), false, true);
        if (w < 0) return {};
        out.resize(w);
        return out;
    }

    static void fill_batch(llama_batch & batch, const llama_token * toks, int count, int pos0, bool all_logits) {
        batch.n_tokens = count;
        for (int i = 0; i < count; ++i) {
            batch.token[i] = toks[i];
            batch.pos[i] = pos0 + i;
            batch.n_seq_id[i] = 1;
            batch.seq_id[i][0] = 0;
            batch.logits[i] = (all_logits || i == count - 1) ? 1 : 0;
        }
    }

    static std::string build_head(const std::string & mode_line, const RefineRequest & request) {
        std::string head =
            "<|startoftext|><|im_start|>system\nRewrite the raw dictation transcript into the exact text "
            "the speaker intended. Fix recognition errors and technical terms, keep the speaker's wording "
            "and casing style, do not add or drop content.\n" + mode_line;
        if (!request.vocabulary.empty()) head += "\nVocabulary the speaker may use: " + request.vocabulary;
        return head;
    }

    static std::string build_before_block(const RefineRequest & request) {
        const auto before = request.before_text();
        return (before.empty() ? std::string{} : "\nBefore cursor: " + before) + "<|im_end|>\n<|im_start|>user\n";
    }

    bool load_head(const std::string & head) {
        auto * ctx = context.get();
        auto * memory = llama_get_memory(ctx);
        llama_memory_clear(memory, true);
        if (head == cached_head && !state.empty() && llama_state_seq_set_data(ctx, state.data(), state.size(), 0)) {
            return true;
        }
        const auto toks = tokenize_all(head);
        if (toks.empty() || static_cast<int>(toks.size()) >= static_cast<int>(llama_n_ctx(ctx))) return false;
        llama_memory_clear(memory, true);
        BatchGuard bg(static_cast<int32_t>(toks.size()));
        fill_batch(bg.batch, toks.data(), static_cast<int>(toks.size()), 0, false);
        if (llama_decode(ctx, bg.batch) != 0) return false;
        cached_head = head;
        head_tokens = static_cast<int>(toks.size());
        state.clear();
        state.resize(llama_state_seq_get_size(ctx, 0));
        if (!state.empty()) state.resize(llama_state_seq_get_data(ctx, state.data(), state.size(), 0));
        return true;
    }

    void prefill_prefix(const std::string & mode_line, const RefineRequest & request) {
        prefix_ready = false;
        const auto head = build_head(mode_line, request);
        const auto before_block = build_before_block(request);
        if (!load_head(head)) return;
        const auto btoks = tokenize_all(before_block);
        auto * ctx = context.get();
        if (btoks.empty() || head_tokens + static_cast<int>(btoks.size()) >= static_cast<int>(llama_n_ctx(ctx))) {
            return;
        }
        BatchGuard bg(static_cast<int32_t>(btoks.size()));
        fill_batch(bg.batch, btoks.data(), static_cast<int>(btoks.size()), head_tokens, false);
        if (llama_decode(ctx, bg.batch) != 0) return;
        prefilled_head = head;
        prefilled_before = before_block;
        prefix_len = head_tokens + static_cast<int>(btoks.size());
        prefix_ready = true;
    }

    std::string generate(const std::string & raw, const std::string & mode_line, const RefineRequest & request,
                         int & prompt_tokens, int & generated) {
        auto * ctx = context.get();
        auto * memory = llama_get_memory(ctx);
        const int n_ctx = static_cast<int>(llama_n_ctx(ctx));

        const auto head = build_head(mode_line, request);
        const auto before_block = build_before_block(request);
        const auto joined_raw = request.join(raw);
        const std::string user_tail = joined_raw + "<|im_end|>\n<|im_start|>assistant\n<think></think>";

        const auto user_toks = tokenize_all(joined_raw);
        if (user_toks.empty()) return {};

        const bool use_prefilled = prefix_ready && prefilled_head == head && prefilled_before == before_block;
        prefix_ready = false;

        std::vector<llama_token> suffix_toks;
        int pos = 0;
        if (use_prefilled) {
            suffix_toks = tokenize_all(user_tail);
            pos = prefix_len;
        } else {
            if (!load_head(head)) return {};
            suffix_toks = tokenize_all(before_block + user_tail);
            pos = head_tokens;
        }
        if (suffix_toks.empty() || pos + static_cast<int>(suffix_toks.size()) >= n_ctx) return {};

        prompt_tokens = pos + static_cast<int>(suffix_toks.size());
        BatchGuard bg(std::max(static_cast<int32_t>(suffix_toks.size()), static_cast<int32_t>(kLookupMaxDraft + 1)));
        fill_batch(bg.batch, suffix_toks.data(), static_cast<int>(suffix_toks.size()), pos, false);
        if (llama_decode(ctx, bg.batch) != 0) return {};
        pos += static_cast<int>(suffix_toks.size());

        llama_sampler_reset(sampler.get());
        const int limit = static_cast<int>(user_toks.size()) * 3 / 2 + 32;
        std::vector<llama_token> out;
        out.reserve(limit);
        std::vector<llama_token> draft;
        int cursor = 0;

        llama_token next_tok = llama_sampler_sample(sampler.get(), ctx, bg.batch.n_tokens - 1);
        if (!llama_vocab_is_eog(vocab, next_tok)) {
            out.push_back(next_tok);
            while (static_cast<int>(out.size()) < limit) {
                lookup_propose(user_toks, out, cursor, draft);
                const int n_in = 1 + static_cast<int>(draft.size());
                if (pos + n_in > n_ctx) return {};
                bg.batch.n_tokens = n_in;
                bg.batch.token[0] = next_tok;
                bg.batch.pos[0] = pos;
                bg.batch.n_seq_id[0] = 1;
                bg.batch.seq_id[0][0] = 0;
                bg.batch.logits[0] = 1;
                for (int i = 0; i < static_cast<int>(draft.size()); ++i) {
                    bg.batch.token[i + 1] = draft[i];
                    bg.batch.pos[i + 1] = pos + i + 1;
                    bg.batch.n_seq_id[i + 1] = 1;
                    bg.batch.seq_id[i + 1][0] = 0;
                    bg.batch.logits[i + 1] = 1;
                }
                if (llama_decode(ctx, bg.batch) != 0) return {};

                int accepted = 0;
                bool done = false;
                llama_token corrected = 0;
                for (int i = 0; i < n_in; ++i) {
                    const llama_token pred = llama_sampler_sample(sampler.get(), ctx, i);
                    if (llama_vocab_is_eog(vocab, pred)) {
                        done = true;
                        break;
                    }
                    if (i < static_cast<int>(draft.size()) && pred == draft[i]) {
                        out.push_back(pred);
                        accepted++;
                        if (static_cast<int>(out.size()) >= limit) {
                            done = true;
                            break;
                        }
                    } else {
                        corrected = pred;
                        accepted = i;
                        break;
                    }
                }
                if (done) break;

                const int keep_end = pos + accepted + 1;
                if (accepted < static_cast<int>(draft.size()) && !llama_memory_seq_rm(memory, 0, keep_end, -1)) {
                    return {};
                }
                pos = keep_end;
                next_tok = corrected;
                out.push_back(next_tok);
            }
        }
        generated = static_cast<int>(out.size());
        if (generated == 0) return {};
        const int bytes = -llama_detokenize(vocab, out.data(), generated, nullptr, 0, false, false);
        if (bytes < 0) return {};
        std::string output(bytes, '\0');
        const int written = llama_detokenize(vocab, out.data(), generated, output.data(), bytes, false, false);
        if (written < 0) return {};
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
    if (!mode_line_.empty()) {
        try {
#ifdef __ANDROID__
            RefinerAffinity affinity;
#endif
            ensure_refiner();
            if (refiner_ && !cancelled_.load(std::memory_order_acquire)) {
                refiner_->prefill_prefix(mode_line_, request_);
            }
        } catch (...) {
            if (refiner_) refiner_->prefix_ready = false;
        }
    }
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
        params.n_rs_seq = kLookupMaxDraft;
        next->context.reset(llama_init_from_model(next->model.get(), params));
        // why: without a pool, ggml creates and joins its threads on every decode; workers inherit the RefinerAffinity of the calling thread.
        auto pool_params = ggml_threadpool_params_default(kRefinerThreads);
        next->threadpool.reset(ggml_threadpool_new(&pool_params));
        next->sampler.reset(llama_sampler_init_greedy());
        next->vocab = llama_model_get_vocab(next->model.get());
        if (!next->context || !next->sampler || !next->vocab) {
            throw std::runtime_error("initialization failed");
        }
        llama_attach_threadpool(next->context.get(), next->threadpool.get(), next->threadpool.get());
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
    if (refiner_) refiner_->prefix_ready = false;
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
