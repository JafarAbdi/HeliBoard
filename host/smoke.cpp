#include "engine.h"
#include "wav.h"

#include <algorithm>
#include <cstdlib>
#include <exception>
#include <future>
#include <iostream>
#include <stdexcept>
#include <string>
#include <vector>

namespace {

constexpr size_t kBlockSamples = 1600;
constexpr size_t kSubMinSamples = 160;
const char * const kExpectedTranscript =
    "And so, my fellow Americans, ask not what your country can do for you, ask what you can do for your country.";

std::vector<int16_t> to_pcm16(const std::vector<float> & source) {
    std::vector<int16_t> result(source.size());
    std::transform(source.begin(), source.end(), result.begin(), [](float sample) {
        const float scaled = std::clamp(sample, -1.0f, 32767.0f / 32768.0f) * 32768.0f;
        return static_cast<int16_t>(scaled);
    });
    return result;
}

std::string drain_and_finish(pixel_voice::Engine & engine, const std::vector<int16_t> & pcm,
                             size_t block_samples = kBlockSamples) {
    for (size_t offset = 0; offset < pcm.size(); offset += block_samples) {
        const size_t count = std::min(block_samples, pcm.size() - offset);
        if (!engine.feed(pcm.data() + offset, count).empty()) {
            throw std::runtime_error("batch engine unexpectedly returned partial text during feed");
        }
    }
    return engine.finish();
}

}

int main(int argc, char ** argv) {
    if (argc != 3) {
        std::cerr << "usage: pixel_voice_smoke MODEL.gguf jfk.wav\n";
        return 2;
    }

    try {
        std::vector<float> wav;
        std::string wav_error;
        if (!transcribe_cli::load_wav_mono_16k(argv[2], wav, wav_error)) {
            throw std::runtime_error(wav_error);
        }
        const std::vector<int16_t> pcm = to_pcm16(wav);

        pixel_voice::Engine engine;
        engine.load(argv[1]);

        engine.start();
        const std::string empty_transcript = engine.finish();
        if (!empty_transcript.empty()) {
            throw std::runtime_error("zero-audio finalize returned text: " + empty_transcript);
        }

        engine.start();
        engine.feed(pcm.data(), kSubMinSamples);
        const std::string sub_min_transcript = engine.finish();
        if (!sub_min_transcript.empty()) {
            throw std::runtime_error("sub-20ms finalize returned text: " + sub_min_transcript);
        }

        engine.start();
        engine.feed(pcm.data(), kBlockSamples);
        const std::string short_transcript = engine.finish();

        engine.start();
        engine.feed(pcm.data(), pcm.size());
        std::promise<void> finish_started;
        std::future<void> finish_gate = finish_started.get_future();
        std::future<std::string> cancelled_finish = std::async(std::launch::async, [&] {
            finish_started.set_value();
            try {
                return engine.finish();
            } catch (const std::exception & error) {
                return std::string("ERROR: ") + error.what();
            }
        });
        finish_gate.get();
        engine.cancel();
        const std::string cancel_result = cancelled_finish.get();
        if (cancel_result.find("aborted") == std::string::npos) {
            throw std::runtime_error("concurrent cancel request did not abort finish: " + cancel_result);
        }

        engine.reset();
        engine.start();
        const std::string transcript = drain_and_finish(engine, pcm);
        if (transcript != kExpectedTranscript) {
            throw std::runtime_error("unexpected transcript\nexpected: " + std::string(kExpectedTranscript) +
                                     "\nactual:   " + transcript);
        }

        engine.start();
        if (drain_and_finish(engine, pcm) != transcript) {
            throw std::runtime_error("warm restart changed the transcript or carried stale tokens");
        }

        engine.start();
        if (drain_and_finish(engine, pcm, pcm.size()) != transcript) {
            throw std::runtime_error("one-feed transcript differs from 100 ms feeds");
        }

        std::cout << "PASS transcript: " << transcript << '\n';
        std::cout << "PASS 100 ms versus one-feed transcript invariance\n";
        std::cout << "PASS 100 ms short audio finalize: " << short_transcript << '\n';
        std::cout << "PASS warm restart invariance\n";
        std::cout << "PASS zero-audio and sub-20ms finalize\n";
        std::cout << "PASS concurrent cancel request, reset, and native full-audio finalize\n";
        return 0;
    } catch (const std::exception & error) {
        std::cerr << "FAIL " << error.what() << '\n';
        return 1;
    } catch (...) {
        std::cerr << "FAIL unknown exception\n";
        return 1;
    }
}
