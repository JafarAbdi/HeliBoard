#include "engine.h"

#include "transcribe.h"

#include <limits>
#include <stdexcept>
#include <string>

namespace pixel_voice {
namespace {

// Cohere Transcribe 2 rejects audio shorter than two 10 ms frame hops (320 samples at 16 kHz).
constexpr size_t kMinAudioSamples = 320;

std::string status_message(int status, const char * operation) {
    const char * detail = transcribe_status_string(status);
    return std::string(operation) + " failed: " + (detail == nullptr ? "unknown status" : detail);
}

}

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
        // why: measured on Pixel 10 (5 big cores + 1 prime core); encoder uses 5 threads,
        // while single-stream CPU decoder drops to 1 thread in cohere_v2.
        session_params.n_threads = 5;
        session_params.kv_type = TRANSCRIBE_KV_TYPE_F16;
        status = transcribe_session_init(model_, &session_params, &session_);
        check_status(status, "session creation");
        transcribe_set_abort_callback(session_, &Engine::abort_requested, &cancelled_);
    } catch (...) {
        release();
        throw;
    }
}

void Engine::start() {
    if (session_ == nullptr) {
        throw std::logic_error("model is not loaded");
    }
    if (active_) {
        throw std::logic_error("recording is already active");
    }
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

std::string Engine::finish() {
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
    return text == nullptr ? std::string{} : std::string(text);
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
