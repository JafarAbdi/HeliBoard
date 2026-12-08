#include "transcribe.h"
#include "wav.h"

#include <charconv>
#include <chrono>
#include <fstream>
#include <iomanip>
#include <iostream>
#include <memory>
#include <stdexcept>
#include <string>
#include <vector>

namespace {

using Clock = std::chrono::steady_clock;

double elapsed_ms(Clock::time_point start, Clock::time_point end) {
    return std::chrono::duration<double, std::milli>(end - start).count();
}

void check(transcribe_status status, const char * operation) {
    if (status != TRANSCRIBE_OK) {
        throw std::runtime_error(std::string(operation) + ": " + transcribe_status_string(status));
    }
}

int positive_int(const char * arg, const char * name) {
    const std::string text(arg);
    int value = 0;
    const auto parsed = std::from_chars(text.data(), text.data() + text.size(), value);
    if (parsed.ec != std::errc{} || parsed.ptr != text.data() + text.size() || value <= 0) {
        throw std::invalid_argument(std::string(name) + " must be a positive int");
    }
    return value;
}

void print_allowed_cpus() {
    std::ifstream status("/proc/self/status");
    std::string line;
    while (std::getline(status, line)) {
        if (line.compare(0, 18, "Cpus_allowed_list:") == 0) {
            std::cout << "process_" << line << '\n';
            return;
        }
    }
    std::cout << "process_Cpus_allowed_list: unavailable\n";
}

}

int main(int argc, char ** argv) {
    if (argc < 3 || argc > 6) {
        std::cerr << "usage: pixel_voice_benchmark MODEL.gguf WAV [THREADS=4] [RUNS=3] [LANG=auto]\n";
        return 2;
    }

    try {
        const int threads = argc >= 4 ? positive_int(argv[3], "THREADS") : 4;
        const int runs = argc >= 5 ? positive_int(argv[4], "RUNS") : 3;
        const std::string lang = argc >= 6 ? argv[5] : "auto";

        std::vector<float> pcm;
        std::string wav_error;
        if (!transcribe_cli::load_wav_mono_16k(argv[2], pcm, wav_error)) {
            throw std::runtime_error(wav_error);
        }
        const double audio_s = static_cast<double>(pcm.size()) / 16000.0;

        print_allowed_cpus();

        transcribe_model_load_params load_params;
        transcribe_model_load_params_init(&load_params);
        load_params.backend = TRANSCRIBE_BACKEND_CPU;

        transcribe_model * raw_model = nullptr;
        const auto load_start = Clock::now();
        check(transcribe_model_load_file(argv[1], &load_params, &raw_model), "model load");
        const auto load_end = Clock::now();
        std::unique_ptr<transcribe_model, decltype(&transcribe_model_free)> model(
            raw_model, &transcribe_model_free);

        transcribe_session_params session_params;
        transcribe_session_params_init(&session_params);
        session_params.n_threads = threads;
        transcribe_session * raw_session = nullptr;
        const auto init_start = Clock::now();
        check(transcribe_session_init(model.get(), &session_params, &raw_session), "session init");
        const auto init_end = Clock::now();
        std::unique_ptr<transcribe_session, decltype(&transcribe_session_free)> session(
            raw_session, &transcribe_session_free);

        std::cout << std::fixed << std::setprecision(1)
                  << "threads=" << threads
                  << " audio_s=" << audio_s
                  << " load_ms=" << elapsed_ms(load_start, load_end)
                  << " session_init_ms=" << elapsed_ms(init_start, init_end)
                  << " lang=" << lang << '\n';

        const bool supports_style =
            transcribe_model_supports(model.get(), TRANSCRIBE_FEATURE_TRANSCRIPT_STYLE);

        for (int i = 0; i < runs; ++i) {
            transcribe_run_params params;
            transcribe_run_params_init(&params);
            params.language = (lang == "auto") ? nullptr : lang.c_str();
            params.timestamps = TRANSCRIBE_TIMESTAMPS_NONE;
            if (supports_style) {
                params.transcript_style = TRANSCRIBE_TRANSCRIPT_STYLE_CLEAN;
            }
            const auto run_start = Clock::now();
            check(transcribe_run(session.get(), pcm.data(), static_cast<int>(pcm.size()), &params),
                  "transcribe_run");
            const auto run_end = Clock::now();
            const double wall_ms = elapsed_ms(run_start, run_end);
            const double xrt = (audio_s * 1000.0) / wall_ms;
            const char * text = transcribe_full_text(session.get());
            std::cout << "run=" << i
                      << " wall_ms=" << wall_ms
                      << " xrt=" << xrt
                      << " text=\"" << (text == nullptr ? "" : text) << "\"\n";
        }
        return 0;
    } catch (const std::exception & error) {
        std::cerr << "FAIL " << error.what() << '\n';
        return 1;
    }
}
