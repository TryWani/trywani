# Updraft

Voice + screen agent for Android: say what you want, Updraft reads the screen and taps, types and scrolls for you.

## Status: step 3 — voice works (hold the floating mic, speak, it does it and answers aloud)

- `agent/ScreenReader.kt` turns the accessibility tree into a numbered list the model will read.
- `agent/Executor.kt` runs actions (tap, type, scroll, swipe, back/home, open app) with safety checks:
  targets are re-checked right before input, no automatic retries, a stop flag blocks all input.
- `service/HighlightOverlay.kt` shows what is about to be touched.
- Kill switch: press **Volume Down** while Updraft is acting.

## Build & run (emulator)

```bash
export JAVA_HOME="/c/Program Files/Android/Android Studio/jbr"
scripts/fetch-models.sh      # offline wake-word model (Vosk, 68 MB)
scripts/fetch-moonshine.sh   # on-device speech-to-text model (Moonshine Tiny Streaming, 45 MB)
./gradlew assembleDebug        # or: ./gradlew installDebug (picks the phone's ABI)
adb install -r app/build/outputs/apk/debug/app-arm64-v8a-debug.apk   # or app-universal-debug.apk
# enable the service (emulator / dev only; on a phone use Settings > Accessibility > Updraft)
adb shell settings put secure enabled_accessibility_services ai.updraft.app/ai.updraft.app.service.UpdraftService
```

APK size: there is one APK per ABI (`arm64-v8a`, `armeabi-v7a`, `x86_64`) plus a universal one,
each with its own versionCode. The speech models are bundled when the fetch scripts have been run
(instant voice on first start). `./gradlew assembleDebug -Pupdraft.bundleModels=false` leaves them
out (~31 MB instead of ~113 MB for arm64): the app then downloads them on first run
(`voice/ModelStore.kt`, ~86 MB, SHA-256 checked, resumes after failures). Voice is off until they
are in; typed commands work meanwhile. `adb logcat -s Updraft | grep model` shows progress.

| debug APK              | models bundled | without models |
|------------------------|---------------:|---------------:|
| arm64-v8a              |         113 MB |          31 MB |
| armeabi-v7a            |         108 MB |          26 MB |
| x86_64                 |         115 MB |          33 MB |
| universal              |         163 MB |          81 MB |
| (before: one APK)      |         173 MB |              — |

Privacy: in banking, payment, password-manager, authenticator and health apps (`agent/Sensitive.kt`)
the agent still sees the layout and button names, but numbers, amounts, emails and text-field
contents are masked, and no screenshots are taken. Every task is logged (goal, outcome, actions;
no screen content) to `files/activity.jsonl`; `adb shell am broadcast -a ai.updraft.LOG -p ai.updraft.app`
writes the last 20 to `files/last_result.txt`.

Drive it from the PC (debug builds only):

```bash
scripts/ud.sh read
scripts/ud.sh "open Settings"
scripts/ud.sh "tap 0"
scripts/ud.sh "type 1 battery"
scripts/ud.sh "scroll down"
scripts/ud.sh back
scripts/ud.sh stop     # / resume
scripts/task.sh "turn on dark mode"   # run a whole task, prints each agent step
scripts/ud.sh allow    # / deny — answer a pending confirmation
scripts/voice.sh cmd.wav               # feed a 16 kHz mono WAV as if spoken into the mic bubble
scripts/bench.sh [task...]             # benchmark; per-task logs + traces in build/bench/
```

Model key (debug): `adb shell am broadcast -a ai.updraft.SETKEY -p ai.updraft.app --es key "$KEY"`,
or paste it in the app. Default model `gemini-flash-lite-latest` with minimal thinking (~0.5–1.5s/step);
full Flash took 20–60s/step on the free tier.

## Roadmap

1. ✅ Eyes + hands (accessibility service, overlay, debug bridge)
2. ✅ Agent loop: screen → Gemini → action → verify, Allow/Deny gate, floating Stop
   - "turn on dark mode": 4 steps, 6.5s · "text 5551234 saying hi": 9 steps, asks before Send
3. ✅ Voice: floating mic bubble (hold to talk), spoken replies
   - Speech-to-text runs on the phone (Moonshine Tiny Streaming, English): audio is transcribed
     while you talk, so the text is ready a few ms after you stop. No audio leaves the phone.
   - "open settings and tell me how much storage is used" → spoken answer in ~5s total
   - Next: always-listening / realtime (Gemini Live), Hindi + Hinglish testing
4. Safety gate: confirm before send / pay / delete; floating stop button
5. ✅ Reliability + speed pass (benchmark: `scripts/bench.sh`, 7 real tasks checked against device state)
   - before: 5/7 passed, 5.6 steps, 14.0s avg · after: 7/7 passed (twice), ~4.5 steps, ~12s avg
   - stable-screen reads (no mid-animation reads), moved-target re-find, 1–4 actions per model call,
     "screen changed?" feedback, slider control (`set N value`), verified typing, model rotation on
     free-tier rate limits, full prompt traces in files/trace.txt (debug)
6. iOS guide-mode companion

## Licensing rule

Only copy code from MIT / Apache-2.0 projects and record it in `THIRD_PARTY_NOTICES.md`.
Never copy from GPL / AGPL / non-commercial projects (e.g. Blurr, mobilerun-portal, droid, Open-Interface).
