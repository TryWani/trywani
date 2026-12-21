# Third-party notices

Apart from the Joyride adaptation noted below, no third-party source code is included.

Libraries and models (binary, unmodified):
- Moonshine Voice 0.1.6 (MIT) — on-device speech-to-text library, `ai.moonshine:moonshine-voice`.
  https://github.com/moonshine-ai/moonshine
- Moonshine Tiny Streaming English model, quantized_26_11_02 (MIT) — fetched by `scripts/fetch-moonshine.sh`.
- ONNX Runtime (MIT) — bundled inside the Moonshine library.
- Vosk Android 0.3.47 + small English model 0.15 (Apache-2.0) — offline wake word.
- JNA 5.13.0 (Apache-2.0) — Vosk's native bridge.
- OkHttp 4.12.0 (Apache-2.0) — WebSocket client for Gemini Live. https://square.github.io/okhttp/

Test-only (not shipped in the app):
- JUnit 4.13.2 (EPL-1.0) and org.json 20240303 (Public Domain) — JVM unit tests.

Design references (ideas, not code):
- Opensky (MIT) — desktop-control safety rules: re-check target before input, no automatic retries.
- Freefall (MIT) — decision model → planner → safety gate → executor pipeline.

## Joyride (cursor idle motion)

The cursor's idle rocking in `service/HighlightOverlay.kt` (two-sine rock around the tip, eased
in after the cursor rests) follows `CursorIdle.kt` from Joyride by fun.inc,
https://github.com/fundotinc/joyride, MIT License, Copyright (c) fun.inc.
