# Verifying local GGUF inference

## Host integration test

The JVM suite exercises GGUF import, parameter validation, tool messages, local routing and checkpoint persistence. The optional native test also uses a real model. The following commands use Linux, JDK 17, CMake 3.24 or newer and Ninja. Set `JAVA_HOME` to a JDK with JNI headers.

```bash
cmake -S app/src/main/cpp -B build/gguf-host -G Ninja -DCMAKE_BUILD_TYPE=Release
cmake --build build/gguf-host --target closepaw_gguf
export CLOSEPAW_TEST_GGUF=/absolute/path/to/qwen2.5-0.5b-instruct-q4_k_m.gguf
./gradlew :app:testDebugUnitTest -PggufHostDir="$PWD/build/gguf-host" --tests 'ai.closepaw.llm.GgufTest'
```

The optional test uses [Qwen2.5 0.5B Instruct Q4_K_M](https://huggingface.co/Qwen/Qwen2.5-0.5B-Instruct-GGUF) with greedy sampling. It checks a short answer, native unload, refusal to generate while unloaded, reload, streaming, a weather tool request, context overflow and cleanup. The weather tool is only a schema. The test never contacts a weather service. Run the test with a local file and keep model weights out of version control.

## Download catalog

`app/src/main/assets/gguf-catalog.json` lists public single-file GGUFs, grouped by family. Each model records the Hugging Face repository, commit SHA and supported context. Each variant uses the exact filename, byte count and LFS SHA-256 from that revision. Keep the revision and digests together when updating models. Files are stored in private app storage. Check the model card for license terms, tool capabilities and memory requirements before using a model.

The offline tests cover search, duplicate prevention, cancellation, failed requests, integrity checks and retries. For an optional live test, run the following command with about 230 MB of free storage and network access. It downloads LFM2 350M Q4_K_M to a temporary test directory.

```bash
CLOSEPAW_TEST_DOWNLOAD=1 ./gradlew :app:testDebugUnitTest --tests 'ai.closepaw.llm.GgufCatalogTest.optionalLiveCatalogDownload' --rerun
```

## Android checks

1. Build with `./gradlew :app:assembleDebug -Parm64Only` and install the resulting debug APK on an arm64 phone. Complete the accessibility and overlay permission steps.
2. Select **Set up a local GGUF model** without entering credentials. Select **Available**, search for a model, choose a quantization, check its size and tap **Download**. Verify that progress and **Cancel** appear in the model row. Collapse the group and confirm the transfer stays accessible in the list. Verify that cancellation leaves no entry under **On device**, then retry. Also try **Import GGUF model** with a local file.
3. Choose a context that fits your model and available RAM, set temperature to zero, and tap **Load** on the model row. Check for **Loaded** and **Unload**. Restart the process and confirm the saved settings remain and the model needs to be loaded again.
4. In airplane mode, tap **Load** and start a new session with a simple goal such as opening Settings. Review approval prompts. Try stopping during generation and starting a fresh session.
5. Tap **Unload** between turns. Verify that sending prompts opens Local settings and that reloading the same file lets the conversation continue. Switch between two local models and verify that each retains its settings. Confirm that a cloud conversation cannot silently resume as a cloud request while Local is selected.
6. With a device attached, run `./gradlew :app:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=ai.closepaw.qa.SettingsLlmAuthTest` to check the settings screen.

## Gemma device regression

Use a clean debug install on a test emulator or phone. Install the app and its Android test APK from the same build. Copy the verified Gemma 3 1B Q4_K_M from the catalog into the debug app's private test directory, then run the test.

```bash
adb shell run-as ai.closepaw mkdir -p no_backup/gguf
adb shell -T run-as ai.closepaw dd of=no_backup/gguf/test_gemma.gguf bs=65536 < gemma-3-1b-it-Q4_K_M.gguf
adb shell am instrument -w -e class ai.closepaw.qa.LocalGemmaTest ai.closepaw.test/androidx.test.runner.AndroidJUnitRunner
```

The test taps **Load**, sends two consecutive user items to Gemma through the native engine, checks the answer, then unloads and reloads the same file. It skips when the fixture is absent. ClosePaw combines adjacent text items from the same speaker before applying the chat template. Tool calls and results stay separate.
