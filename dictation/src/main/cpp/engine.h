#pragma once

#include <atomic>
#include <cstdint>
#include <memory>
#include <string>
#include <vector>

struct transcribe_model;
struct transcribe_session;

namespace pixel_voice {

struct RefineRequest {
    std::string mode;
    std::string vocabulary;
    std::string before_cursor;

    std::string before_text() const;
    std::string join(const std::string & raw) const;
};

struct Transcript {
    std::string raw;
    std::string text;
};

class Engine final {
public:
    Engine();
    ~Engine();

    Engine(const Engine &) = delete;
    Engine & operator=(const Engine &) = delete;

    void load(const std::string & model_path);
    void start(const RefineRequest & request);
    std::string feed(const int16_t * pcm, size_t sample_count);
    Transcript finish();
    std::string refine(const std::string & transcript);
    void cancel() noexcept;
    void reset() noexcept;

private:
    static bool abort_requested(void * user_data) noexcept;
    void check_status(int status, const char * operation) const;
    void release() noexcept;

    struct Refiner;
    void ensure_refiner();
    RefineRequest request_;
    std::string mode_line_;
    std::string refiner_path_;
    std::unique_ptr<Refiner> refiner_;
    transcribe_model * model_ = nullptr;
    transcribe_session * session_ = nullptr;
    std::atomic<bool> cancelled_{false};
    bool active_ = false;
    bool supports_transcript_style_ = false;
    std::vector<float> float_pcm_;
};

}
