#include "engine.h"
#include "wav.h"

#include <algorithm>
#include <chrono>
#include <cstdlib>
#include <filesystem>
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
    auto result = engine.finish();
    if (result.raw != result.text) throw std::runtime_error("transcript changed without a refiner");
    return result.text;
}

}

int main(int argc, char ** argv) {
    if (argc != 3 && argc != 4) {
        std::cerr << "usage: pixel_voice_smoke MODEL.gguf jfk.wav [REFINER.gguf]\n";
        return 2;
    }

    try {
        const struct { std::string before, raw, expected; } joins[] = {
            {"and then", "", ""},
            {"and then", "42 items.", "42 items."},
            {"and then", "A few more.", "a few more."},
            {"and then", "already lower.", "already lower."},
            {"and then", "API keys rotate.", "API keys rotate."},
            {"and then", "GitHub is down.", "GitHub is down."},
            {"and then", "I, for one, agree.", "I, for one, agree."},
            {"and then", "If so, fine.", "if so, fine."},
            {"and then", "I’ll go.", "I’ll go."},
            {"and then", "I'm done.", "I'm done."},
            {"and then", "I think so.", "I think so."},
            {"and then", "  Leading space.", "  leading space."},
            {"and then", "OK, sure.", "OK, sure."},
            {"and then", "Paris is nice.", "paris is nice."},
            {"and then", "\"Quoted\" text.", "\"Quoted\" text."},
            {"he said \"stop\"", "Then left.", "then left."},
            {"he said \"stop.\"", "Then left.", "Then left."},
            {"is it done?", "Yes it is.", "Yes it is."},
            {"", "Next step.", "Next step."},
            {"please draft a summary for", "Pull request four", "pull request four"},
            {"the plan -", "Next step.", "Next step."},
            {"the plan \n ", "Next step.", "Next step."},
            {"the plan\n", "Next step.", "Next step."},
            {"the value (x)", "Is ten.", "is ten."},
            {"version 2", "Is out.", "is out."},
            {"we met yesterday,", "And then we left.", "and then we left."},
            {"we met yesterday.", "And then we left.", "And then we left."},
            {"we met yesterday;", "Then we left.", "then we left."},
            {"Wow!", "That worked.", "That worked."},
            {"You could have the model decide:", "Hey, I see.", "Hey, I see."},
        };
        for (const auto & c : joins) {
            if (pixel_voice::RefineRequest{"MINIMAL", "", c.before}.join(c.raw) != c.expected) {
                throw std::runtime_error("join failed after " + c.before + " for " + c.raw);
            }
        }
        std::string last40 = "one";
        for (int i = 2; i <= 40; ++i) last40 += " " + std::to_string(i);
        pixel_voice::RefineRequest request{"MINIMAL", "", "skip\n\t" + last40 + "  "};
        if (request.before_text() != last40) throw std::runtime_error("wrong context window");
        request.before_cursor = " \tI\n talked\u00a0to   Sam \r";
        if (request.before_text() != "I talked to Sam") throw std::runtime_error("wrong context whitespace");
        std::cout << "PASS cursor context and join rule\n";
        std::vector<float> wav;
        std::string wav_error;
        if (!transcribe_cli::load_wav_mono_16k(argv[2], wav, wav_error)) {
            throw std::runtime_error(wav_error);
        }
        const std::vector<int16_t> pcm = to_pcm16(wav);

        namespace fs = std::filesystem;
        struct Models {
            fs::path directory;
            ~Models() {
                std::error_code ignored;
                if (!directory.empty()) fs::remove_all(directory, ignored);
            }
        } models;
        fs::path model = argv[1];
        if (argc == 4) {
            std::string dir = fs::temp_directory_path() / "pixel-voice-XXXXXX";
            if (!mkdtemp(dir.data())) throw std::runtime_error("cannot create temporary model directory");
            models.directory = dir;
            model = models.directory / model.filename();
            fs::create_symlink(fs::absolute(argv[1]), model);
        }
        pixel_voice::Engine engine;
        engine.load(model);

        engine.start({"MINIMAL", "", ""});
        const std::string empty_transcript = engine.finish().text;
        if (!empty_transcript.empty()) {
            throw std::runtime_error("zero-audio finalize returned text: " + empty_transcript);
        }

        engine.start({"MINIMAL", "", ""});
        engine.feed(pcm.data(), kSubMinSamples);
        const std::string sub_min_transcript = engine.finish().text;
        if (!sub_min_transcript.empty()) {
            throw std::runtime_error("sub-20ms finalize returned text: " + sub_min_transcript);
        }

        engine.start({"MINIMAL", "", ""});
        engine.feed(pcm.data(), kBlockSamples);
        const std::string short_transcript = engine.finish().text;

        engine.start({"MINIMAL", "", ""});
        engine.feed(pcm.data(), pcm.size());
        std::promise<void> finish_started;
        std::future<void> finish_gate = finish_started.get_future();
        std::future<std::string> cancelled_finish = std::async(std::launch::async, [&] {
            finish_started.set_value();
            try {
                return engine.finish().text;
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
        engine.start({"MINIMAL", "", ""});
        const std::string transcript = drain_and_finish(engine, pcm);
        if (transcript != kExpectedTranscript) {
            throw std::runtime_error("unexpected transcript\nexpected: " + std::string(kExpectedTranscript) +
                                     "\nactual:   " + transcript);
        }

        engine.start({"MINIMAL", "", ""});
        if (drain_and_finish(engine, pcm) != transcript) {
            throw std::runtime_error("warm restart changed the transcript or carried stale tokens");
        }

        engine.start({"MINIMAL", "", ""});
        if (drain_and_finish(engine, pcm, pcm.size()) != transcript) {
            throw std::runtime_error("one-feed transcript differs from 100 ms feeds");
        }

        std::cout << "PASS transcript: " << transcript << '\n';
        std::cout << "PASS 100 ms versus one-feed transcript invariance\n";
        std::cout << "PASS 100 ms short audio finalize: " << short_transcript << '\n';
        std::cout << "PASS warm restart invariance\n";
        std::cout << "PASS zero-audio and sub-20ms finalize\n";
        std::cout << "PASS concurrent cancel request, reset, and native full-audio finalize\n";
        if (argc == 4) {
            fs::create_symlink(fs::absolute(argv[3]), models.directory / "phonon-refiner-1.7b-Q4_K_S-e4.gguf");
            const std::string raw = "um so run v llm on black well no wait on the H100 tonight";
            engine.start({"MINIMAL", "", ""});
            const auto start = std::chrono::steady_clock::now();
            const auto refined = engine.refine(raw);
            const auto elapsed = std::chrono::steady_clock::now() - start;
            if (refined.empty() || refined == raw) {
                throw std::runtime_error("refiner did not clean the transcript");
            }
            std::cout << "PASS refiner MINIMAL (including lazy load, "
                      << std::chrono::duration_cast<std::chrono::milliseconds>(elapsed).count()
                      << " ms): " << refined << '\n';
            engine.finish();
            engine.start({"FORMAL", "", ""});
            const auto formal = engine.refine(raw);
            if (formal.empty() || formal == raw) throw std::runtime_error("formal refinement failed");
            std::cout << "PASS refiner FORMAL: " << formal << '\n';
            engine.reset();
            engine.start({"MINIMAL", "Kyro", ""});
            const auto vocab = engine.refine("send it to kai row tomorrow");
            std::cout << "Vocabulary: " << vocab << '\n';
            if (vocab.find("Kyro") == std::string::npos) throw std::runtime_error("missing vocabulary term");
            engine.reset();
            engine.start({"MINIMAL", "", "I talked to Sam and"});
            const auto joined = engine.refine("He said it's fine");
            std::cout << "Before cursor: " << joined << '\n';
            if (joined.rfind("he ", 0) != 0) throw std::runtime_error("wrong continuation");
        }
        return 0;
    } catch (const std::exception & error) {
        std::cerr << "FAIL " << error.what() << '\n';
        return 1;
    } catch (...) {
        std::cerr << "FAIL unknown exception\n";
        return 1;
    }
}
