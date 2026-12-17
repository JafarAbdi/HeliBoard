# Maintain the fork

`main` is unmodified HeliBoard v4.3-beta2 at `106386356f0ff5b13ab6617bca4d1cea4d9513e6`. Keep changes on `pixel-voice`. `origin` is [the public fork](https://github.com/JafarAbdi/HeliBoard). `upstream` is [HeliBoard](https://github.com/HeliBorg/HeliBoard), with pushing disabled.

## Update HeliBoard

Start with a clean checkout and save the current branch before rebasing.

```sh
git fetch upstream
old_base=$(git rev-parse main)
git switch main
git merge --ff-only upstream/main
git switch pixel-voice
git rebase --onto main "$old_base"
git submodule update --init --recursive
```

Resolve conflicts in the keyboard integration and build files. Keep upstream names, icons, repository files, and version metadata. Update the selected base above, `app/build.gradle.kts`, and the version check in `scripts/check.sh` together.

## Update the native engine

[transcribe.cpp](https://github.com/handy-computer/transcribe.cpp) is pinned to `fcdf11ce393741db1bf7a84c9d3b6d74c6684866`. [llama.cpp](https://github.com/ggml-org/llama.cpp) (MIT) is pinned to `6d5f6487219ec7171a5558aa5d75b97c5720dad6`. Read each project's contribution rules before changing it.

Keep both submodules on the same upstream ggml sync. CMake adds transcribe.cpp first so static llama.cpp reuses its patched ggml target. Check both pins before updating either submodule.

```sh
git -C third_party/transcribe.cpp fetch origin
git -C third_party/transcribe.cpp checkout --detach <commit>
git -C third_party/llama.cpp fetch origin
git -C third_party/llama.cpp checkout --detach <matching-commit>
git add third_party/transcribe.cpp third_party/llama.cpp
```

On a clean checkout, run `git -C third_party/transcribe.cpp apply ../transcribe.cpp.patch` before building, as CI does. Leave the patch application uncommitted.

Adapt `dictation/src/main/cpp/` and `CMakeLists.txt` if the engine API changes. Update the pins above. Keep CPU inference, credential-protected model storage, capture closure, and safe editor ownership intact. If the model changes, update `ModelStore.PRODUCTION_ARTIFACT`, `ModelStore.MODEL_URL`, `scripts/check.sh`, and the workflow download URL together. Never commit weights, recordings, or signing keys.

## Model acquisition

The app has no INTERNET permission or model downloader. **Download in browser** opens the pinned `ModelStore.MODEL_URL` externally; return to the app and choose **Import model file** in the Android document picker. Alternatively, transfer an externally downloaded file from another device and import it offline. The app never polls for files or owns/cancels browser downloads. SAF import verifies the pinned size and SHA-256 before atomic installation; no model is bundled.

For optional cleanup, choose **Download refiner in browser**, then **Import refiner file**. The user downloads [Phonon Refiner 1.7B Q4_K_S-e4](https://huggingface.co/Infatoshi/phonon-refiner-1.7b/resolve/90e40ad29f234f3c3e8261e2af6acd9d126bf8d8/phonon-refiner-1.7b-Q4_K_S-e4.gguf) under the LFM Open License v1.0. The APK does not include the weights. Keep `ModelStore.REFINER_URL`, `ModelStore.REFINER_ARTIFACT`, and the filename in `engine.cpp` and `host/smoke.cpp` in sync.

## Verify an update

Use JDK 17 and the SDK, NDK, and CMake versions pinned in the Gradle files and `.github/workflows/build-debug-apk.yml`. If those versions change, update the workflow and script tool paths too.

```sh
export PIXEL_VOICE_TOOLCHAIN=/home/juruc/.local/share/pixel-voice-toolchain
export JAVA_HOME="$PIXEL_VOICE_TOOLCHAIN/jdk17"
export ANDROID_HOME="$PIXEL_VOICE_TOOLCHAIN/android-sdk"
export PIXEL_VOICE_MODEL=/path/to/cohere-transcribe-2.0-nano-Q8_0.gguf
scripts/check.sh
```

To test a refiner installed after the engine starts, run `build/host/pixel_voice_smoke "$PIXEL_VOICE_MODEL" third_party/transcribe.cpp/samples/jfk.wav /path/to/refiner.gguf` after the build.

`scripts/check.sh` builds and checks the ARM64 release APK, signer, native inference, debug unit tests, release lint, permissions, bundled assets, and alignment. `scripts/build.sh` defaults to release: `pixel-voice-<abi>-release.apk`, package `helium314.keyboard`, label `HeliBoard`, v4.3-beta2/code 4301, minified and non-debuggable. Keep the existing signing key and checks. Confirm any changed permission, native-library, or lint-baseline expectation against the actual APK.

For editor checks, use an owned API 35 emulator. Explicitly build and install the x86_64 debug APK (`helium314.keyboard.debug`) and verified model before running the debug instrumentation fixtures; these do not instrument release.

```sh
PIXEL_VOICE_ABI=x86_64 PIXEL_VOICE_BUILD_TYPE=debug scripts/build.sh
./gradlew -PpixelVoiceAbi=x86_64 :app:assembleDebugAndroidTest
export PIXEL_VOICE_DEVICE=emulator-5556
for mode in keyboard-native keyboard-web-native keyboard-compose-protocol keyboard-web-compose-protocol keyboard-defaults; do
	PIXEL_VOICE_KEYBOARD_MODE="$mode" scripts/check-keyboard.sh
done
```

The APKs are under `app/build/outputs/pixelVoice/<abi>/`. Emulator results do not establish physical-device speech quality or performance.

## Publish a release

Keep `ANDROID_DEBUG_KEYSTORE_BASE64` in the fork's Actions secrets. It contains the existing `~/.android/debug.keystore`, encoded as base64, reused for release signing without generating a new key. The workflow checks its pinned signer and publishes the ARM64 release APK as `HeliBoard.apk` with its checksum. Pushes and manual dispatch on `pixel-voice` build, check, and update the existing `continuous` prerelease. Native compilation and Gradle task caches are enabled.

Use the permanent [APK download](https://github.com/JafarAbdi/HeliBoard/releases/download/continuous/HeliBoard.apk). The single `continuous` tag moves to the verified build commit; do not create a tag per build. Publication drafts the release before replacing its assets. An interrupted publication leaves a draft; rerun the workflow to complete the update.

Use `git absorb --base main --and-rebase` for staged fixes to existing commits. Get approval before force-pushing published history. Preserve [licenses and attribution](NOTICE). Handy is [reference-only](https://github.com/cjpais/Handy), observed at `29bd2c0d6b4b705df5fd6d2f387e5db5ecc27480`, and is not built or shipped.
