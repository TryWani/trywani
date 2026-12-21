<div align="center">

<img src="docs/brand/updraft-icon-orange.svg" alt="Wani logo" width="96" height="96" />

# Wani

**A voice and screen agent for Android.**
Say what you want. Wani reads the screen, then taps, types and scrolls for you.

[![CI](https://github.com/Rohit-3D2Y/trywani/actions/workflows/ci.yml/badge.svg)](https://github.com/Rohit-3D2Y/trywani/actions/workflows/ci.yml)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)
![Android 11+](https://img.shields.io/badge/Android-11%2B-3DDC84?logo=android&logoColor=white)
![Kotlin](https://img.shields.io/badge/Kotlin-JVM%2017-7F52FF?logo=kotlin&logoColor=white)

[Features](#features) · [Quick start](#quick-start) · [How it works](#how-it-works) · [Docs](#documentation) · [Contributing](#contributing)

</div>

---

> [!NOTE]
> Wani is early-stage software (v0.1). It runs on real phones every day, but expect rough edges.
> It acts on your behalf in other apps, so read the [privacy and safety notes](docs/privacy-and-safety.md) before you try it.

## Features

- **Hands-free voice.** Say *"Hey Wani"*. The wake word is detected offline on the phone and no audio
  leaves the device until you say it. You can also tap the floating bubble, the Quick Settings tile,
  the home-screen widget or the notification.
- **On-device speech-to-text.** [Moonshine](https://github.com/moonshine-ai/moonshine) transcribes while
  you speak, so the text is ready a few milliseconds after you stop.
- **Conversation mode.** With a Gemini key, voice can go through Gemini Live for spoken replies in the
  language you used, including Hindi and Hinglish. You can talk over a reply to interrupt it.
- **Works in any app.** The agent reads the accessibility tree (and a screenshot when it needs one), then
  plans and runs taps, typing, scrolling, swipes and deep links.
- **Instant commands.** Common requests such as *"open YouTube"*, *"torch on"*, *"set a timer for 5 minutes"*,
  *"text Amit I'm late"* or *"navigate to the airport"* skip the model and run in well under a second.
- **Learned shortcuts.** Each finished task is remembered as the steps that worked and replayed without
  model calls the next time you ask for something similar.
- **App playbooks.** Short notes for 40+ popular apps (WhatsApp, Gmail, Maps, Uber, Swiggy, Spotify, …)
  keep the agent from guessing where things are.
- **Safety first.** Wani asks before it sends, pays, deletes, books or posts. Banking, payment,
  password-manager and health apps are masked. Press **Volume Down** at any time to stop it.

<p align="center">
  <img src="docs/screens/step2-confirm.png" alt="Wani asking for approval before sending a message" width="240" />
  &nbsp;&nbsp;
  <img src="docs/screens/step3-bubble.png" alt="The floating mic bubble: idle, listening and working" width="520" />
</p>

## Requirements

| | |
|---|---|
| Phone | Android 11 (API 30) or newer. `arm64-v8a`, `armeabi-v7a` and `x86_64` builds are produced. |
| Build machine | JDK 17 and the Android SDK (the JDK bundled with Android Studio works). |
| Model key | A [Google AI Studio](https://aistudio.google.com/apikey) Gemini API key. The free tier is enough to try it. |

## Quick start

```bash
git clone https://github.com/Rohit-3D2Y/trywani.git
cd trywani

# 1. Fetch the on-device speech models (kept out of git)
scripts/fetch-models.sh       # wake word: Vosk small English, ~68 MB
scripts/fetch-moonshine.sh    # speech-to-text: Moonshine Tiny Streaming, ~45 MB

# 2. Build and install on a connected phone or emulator
./gradlew installDebug
```

Then on the phone:

1. Open **Wani** and follow the setup card: grant the microphone, notifications and (optionally) contacts.
2. Turn Wani on under **Settings › Accessibility › Wani**.
3. Paste your Gemini API key in the app.
4. Say **"Hey Wani, turn on dark mode"**.

> [!TIP]
> On an emulator you can enable the accessibility service from the command line:
> `adb shell settings put secure enabled_accessibility_services ai.updraft.app/ai.updraft.app.service.UpdraftService`

Skipping the model fetch is fine for compiling and for CI. For smaller APKs that download the models on
first run, or for signed release builds, see [Building and releasing](docs/development.md#building).

## How it works

```
 "Hey Wani" ──► wake word (Vosk, offline) ──► speech-to-text (Moonshine, on device)
                                                        │
                                                        ▼
       ┌──────────────── command router ───────────────────────────────┐
       │ 1. Instant command?   ──► Android intents / APIs, no model     │
       │ 2. Learned shortcut?  ──► replay remembered steps, no model    │
       │ 3. Otherwise          ──► agent loop                           │
       └───────────────────────────────────────────────────────────────┘
                                                        │
   agent loop:  read screen ─► Gemini picks 1–4 actions ─► safety gate ─► execute ─► verify
                (accessibility tree,       (fast model;          (Allow / Deny     (re-check target
                 screenshot on request)     strong model plans    on risky taps)    before input)
                                            and rescues)
```

The full tour, with the source file for every box, is in [docs/architecture.md](docs/architecture.md).

## Documentation

| Guide | What's in it |
|---|---|
| [Architecture](docs/architecture.md) | Components, the agent loop, voice pipeline, source layout |
| [Development](docs/development.md) | Building, APK variants, the adb debug bridge, tests, benchmark, releases |
| [Privacy and safety](docs/privacy-and-safety.md) | What leaves the phone, sensitive-app masking, confirmations, the kill switch |
| [Writing app playbooks](docs/playbooks.md) | How to teach Wani about a new app |
| [Contributing](CONTRIBUTING.md) | Workflow, code style, licensing rules for borrowed code |
| [Security policy](SECURITY.md) | How to report a vulnerability |
| [Third-party notices](THIRD_PARTY_NOTICES.md) | Libraries, models and design references we use |

## Benchmarks

`scripts/bench.sh` runs a fixed set of everyday tasks on a real device and checks the real device state
afterwards (for example, that Wi-Fi really is off). On the original 7-task set, the reliability pass took
the agent from **5/7 passing at 5.6 steps and 14.0 s on average** to **7/7 passing at about 4.5 steps and
12 s**. The suite has since grown. See [docs/development.md](docs/development.md#benchmark).

## Roadmap

- [x] Eyes and hands: accessibility service, on-screen cursor overlay, debug bridge
- [x] Agent loop with an Allow/Deny gate and a floating Stop button
- [x] Voice: wake word, on-device speech-to-text, spoken replies
- [x] Reliability and speed pass with a real-device benchmark
- [x] Conversation mode over Gemini Live with barge-in
- [x] Instant commands, learned shortcuts and app playbooks
- [ ] More on-device languages (Hindi and Hinglish currently go through the cloud)
- [ ] Pluggable model providers beyond Gemini
- [ ] iOS guide-mode companion

## Contributing

Contributions are welcome: bug reports, new app playbooks, fixes and features. Start with
[CONTRIBUTING.md](CONTRIBUTING.md). Please note the **licensing rule**: only borrow code from MIT or
Apache-2.0 projects, and record it in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).

Found a bug? [Open an issue](https://github.com/Rohit-3D2Y/trywani/issues/new/choose).
Found a security problem? Please follow [SECURITY.md](SECURITY.md) and don't file it publicly.

## License

Wani is released under the [MIT License](LICENSE). Bundled libraries and models keep their own
licenses, listed in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).

---

## Contributors

Wani is built by these people. Thank you!

<table>
  <tr>
    <td align="center">
      <a href="https://github.com/Rohit-3D2Y">
        <img src="https://github.com/Rohit-3D2Y.png?size=100" width="80" alt="Rohit-3D2Y" /><br />
        <sub><b>Rohit Tiwari</b></sub>
      </a><br />
      <sub>Creator · agent loop, voice, Live conversation</sub>
    </td>
    <td align="center">
      <a href="https://github.com/ReservedSnow673">
        <img src="https://github.com/ReservedSnow673.png?size=100" width="80" alt="ReservedSnow673" /><br />
        <sub><b>ReservedSnow673</b></sub>
      </a><br />
      <sub>On-device speech-to-text, Wani design, speed</sub>
    </td>
  </tr>
</table>

See the full list on the [contributors page](https://github.com/Rohit-3D2Y/trywani/graphs/contributors).

**Built on the work of:** [Moonshine](https://github.com/moonshine-ai/moonshine) (on-device speech-to-text),
[Vosk](https://alphacephei.com/vosk/) (offline wake word), [ONNX Runtime](https://onnxruntime.ai/),
[OkHttp](https://square.github.io/okhttp/) and [JNA](https://github.com/java-native-access/jna).
The cursor's idle motion follows [Joyride](https://github.com/fundotinc/joyride) by fun.inc, and the
safety rules borrow ideas from Opensky and Freefall. Details are in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).

<div align="center">
<sub>Made with care by the Wani contributors · <a href="LICENSE">MIT</a></sub>
</div>
