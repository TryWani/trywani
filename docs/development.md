# Development guide

## Prerequisites

- **JDK 17.** Android Studio's bundled JBR works. On Windows with Git Bash:
  `export JAVA_HOME="/c/Program Files/Android/Android Studio/jbr"`
- **Android SDK** with platform 35 (Gradle reads it from `local.properties` or `ANDROID_HOME`).
- **adb**, and a phone or emulator running Android 11 (API 30) or newer.
- **bash** for the helper scripts in `scripts/` (Git Bash on Windows).

## Building

```bash
scripts/fetch-models.sh        # Vosk wake-word model → app/src/main/assets/vosk-en (~68 MB)
scripts/fetch-moonshine.sh     # Moonshine STT model → app/src/main/assets/moonshine-en (~45 MB)
./gradlew assembleDebug        # or ./gradlew installDebug, which picks the phone's ABI
adb install -r app/build/outputs/apk/debug/app-arm64-v8a-debug.apk
```

The models are kept out of git. They aren't needed to compile or run the unit tests.

### APK variants

Each ABI gets its own APK (`arm64-v8a`, `armeabi-v7a`, `x86_64`), plus a universal APK. Each one has
its own `versionCode` (`versionCode * 10 + n`, with `n = 0` for universal).

By default the speech models are bundled when the fetch scripts have been run, so voice works the
moment the app starts. Build with `-Pupdraft.bundleModels=false` to leave them out. The app then
downloads them on first run (`voice/ModelStore.kt`: ~86 MB, SHA-256 checked, resumes after failures).
Voice stays off until they are in, but typed commands work in the meantime. Follow the download with
`adb logcat -s Updraft | grep model`.

| Debug APK | Models bundled | Without models |
|---|---:|---:|
| arm64-v8a | 113 MB | 31 MB |
| armeabi-v7a | 108 MB | 26 MB |
| x86_64 | 115 MB | 33 MB |
| universal | 163 MB | 81 MB |

### Enabling the service

On a phone: **Settings › Accessibility › Wani**. On an emulator or a dev device:

```bash
adb shell settings put secure enabled_accessibility_services \
  ai.updraft.app/ai.updraft.app.service.UpdraftService
```

### Model key

Paste a [Gemini API key](https://aistudio.google.com/apikey) in the app, or, on debug builds:

```bash
adb shell am broadcast -a ai.updraft.SETKEY -p ai.updraft.app --es key "$KEY"
```

The key is kept in app-private storage and is never logged. The default step model is
`gemini-flash-lite-latest` with minimal thinking (~0.5–1.5 s per step). Instant commands and learned
shortcuts work without a key.

## Driving Wani from a computer (debug builds)

`debug/DebugBridge.kt` registers a broadcast receiver **only in debuggable builds**. The scripts wrap it:

```bash
scripts/ud.sh read                    # print the numbered screen the model would see
scripts/ud.sh "open Settings"         # run a single action (see the grammar in docs/architecture.md)
scripts/ud.sh "tap 0"
scripts/ud.sh "type 1 battery"
scripts/ud.sh "scroll down"
scripts/ud.sh back
scripts/ud.sh stop                    # / resume
scripts/ud.sh allow                   # / deny: answer a pending confirmation
scripts/task.sh "turn on dark mode"   # run a whole task, print each agent step
scripts/voice.sh cmd.wav              # feed a 16 kHz mono 16-bit WAV as if spoken into the bubble
scripts/hear.sh "Hey Wani, open YouTube"   # Windows host: TTS → always-on mic loop (wake word + command)
```

Useful files and logs:

| What | How |
|---|---|
| Logs | `adb logcat -s Updraft` |
| Last result | `adb shell run-as ai.updraft.app cat files/last_result.txt` |
| Last 20 tasks | `adb shell am broadcast -a ai.updraft.LOG -p ai.updraft.app`, then read `files/last_result.txt` |
| Full prompt/reply trace of the last task | `adb shell run-as ai.updraft.app cat files/trace.txt` |
| Activity log | `files/activity.jsonl` |
| Learned shortcuts | `files/shortcuts.json` |

## Tests

```bash
./gradlew testDebugUnitTest
```

Unit tests run on the JVM (`app/src/test/`). Android framework calls return defaults
(`unitTests.isReturnDefaultValues = true`), and the real `org.json` is on the test classpath. Keep
decision logic in pure functions or objects (as in `FastPath`, `SafetyGate`, `BargeIn` and
`TranscriptCheck`) so it can be tested this way.

CI (`.github/workflows/ci.yml`) runs the unit tests and a debug build on every push to `main` and on
every pull request.

## Benchmark

```bash
scripts/bench.sh               # every task
scripts/bench.sh dark_on       # a single task
```

Each task has a setup step, a natural-language goal and a check against the **real device state**
(for example `dumpsys wifi`, `settings get system screen_brightness`, or the screen text). The output is
a table of task, pass/FAIL, steps, seconds and final message, and per-task logs and traces go to
`build/bench/`. Confirmations are answered *Allow* automatically, except for tasks named `draft_*`,
which must reach the composer and are then answered *Not now*, so the benchmark never sends anything.

Run the benchmark before and after any change to the agent loop, prompts, the fast path or the
executor, and put the numbers in your pull request.

## Releasing

```bash
UPDRAFT_KEYSTORE=/path/release.jks UPDRAFT_KEY_ALIAS=updraft \
UPDRAFT_STORE_PASSWORD=... UPDRAFT_KEY_PASSWORD=... scripts/release.sh
```

1. Bump `versionCode` and `versionName` in `app/build.gradle.kts`.
2. `scripts/release.sh` fetches the models if needed, runs the unit tests, builds signed release APKs,
   verifies the signature and writes `updraft.apk` (universal), `updraft-<abi>.apk` and
   `updraft.apk.sha256` to `app/build/outputs/apk/release/`.

Signing comes only from environment variables. **Never commit a keystore or passwords.**
