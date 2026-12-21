# Architecture

Wani is a single Android app (`app/`). Almost everything runs inside one
[accessibility service](https://developer.android.com/guide/topics/ui/accessibility/service),
`UpdraftService`, which gives the agent its "eyes" (the accessibility tree and screenshots) and its
"hands" (gestures, text input and global actions).

> **Naming.** The project started as *Updraft* and was renamed to *Wani*. The user-facing name is
> Wani, but the package (`ai.updraft.app`), class names, broadcast actions and the logcat tag
> (`Updraft`) still use the old name. Renaming them would break installed builds and scripts, so they
> stay as they are for now.

## Overview

```
┌──────────────────────────────── UpdraftService (accessibility service) ────────────────────────────────┐
│                                                                                                         │
│  Input                         Routing                        Doing                     Feedback        │
│  ─────                         ───────                        ─────                     ────────        │
│  HandsFree (mic loop)    ┐                                                                              │
│   ├ Vosk wake word       │     FastPath.plan()  ──► Instant (intents, APIs)             HighlightOverlay│
│   └ Moonshine STT        ├──►  Shortcuts.match() ──► replay recorded steps  ──► Executor  ControlPanel  │
│  LiveVoice (Gemini Live) │     otherwise        ──► Agent loop ─────────────┘            VoiceIsland    │
│  MicBubble / tile /      │                            ├ Planner (strong model)           MicBubble      │
│  widget / typed text     ┘                            ├ Playbooks                        Speaker/AudioOut│
│                                                       ├ Escalation                                      │
│                                                       └ SafetyGate                                      │
└─────────────────────────────────────────────────────────────────────────────────────────────────────────┘
```

## Request lifecycle

1. **Input.** A command arrives as speech (wake word, bubble, Quick Settings tile, widget, notification)
   or as typed text in the app.
2. **Speech-to-text.** `HandsFree` records until you stop talking and streams the audio into
   on-device Moonshine as it arrives. `TranscriptCheck` decides whether the transcript can be trusted.
   If it looks wrong (for example Hindi or Hinglish fed to the English-only model), the audio is sent
   to Gemini to be heard again.
3. **Routing** (`UpdraftService`):
   - **Instant commands.** `FastPath` recognises simple commands such as opening an app, a new tab,
     searches, torch, volume, brightness, timers, alarms, calls, SMS, WhatsApp, email, navigation,
     calendar events and settings pages. `Instant` carries them out directly through Android intents
     and APIs, with no model call. If the command goes on (*"open YouTube and play lofi"*), the first part
     runs instantly and the agent continues from the right screen.
   - **Learned shortcuts.** `Shortcuts` replays the steps that worked last time for a similar request.
     Typed text that appeared in the request becomes a slot, so one shortcut covers many dishes,
     contacts or amounts. If a screen looks different, the agent takes over and the shortcut is re-learned.
   - **Agent loop.** Everything else.
4. **Feedback.** The cursor overlay shows what is about to be touched. The control panel shows progress,
   Stop, and Allow/Deny cards. The voice island shows status. The answer is spoken aloud.
5. **Logging.** The goal, outcome and action names (never screen content) are appended to
   `files/activity.jsonl` (`ActivityLog`).

## The agent loop

`agent/Agent.kt` implements see → think → act, for at most 25 steps:

1. **Read the screen.** `ScreenReader` turns the accessibility tree into a numbered list of elements
   (role, label, state, position). It waits for the screen to settle first, so it never reads a frame
   from the middle of an animation.
2. **Ask the model.** One call per step to the fast model (default `gemini-flash-lite-latest`, minimal
   thinking). It gets the goal, the history so far, the screen, the plan and any relevant app playbook,
   and answers with 1–4 actions in a small text grammar (`agent/Action.kt`):

   | Action | Example |
   |---|---|
   | tap / long-press an element | `tap 14`, `longpress 3` |
   | tap a point on the screenshot (0–1000 coordinates) | `point 500 820` |
   | request a screenshot next turn | `look` |
   | type text | `type 3 hello`, or `type hello` for the focused field |
   | set a slider | `set 7 80` |
   | scroll / swipe | `scroll down`, `scroll 5 up`, `swipe 500 800 500 200` |
   | global actions | `back`, `home`, `recents`, `notifications`, `quicksettings` |
   | open an app / deep link | `open YouTube`, `link https://wa.me/... in com.whatsapp` |
   | wait | `wait 500` |
   | finish | `done Dark mode is on` |

3. **Safety gate.** `SafetyGate` asks the user before any tap whose target is a consequential command
   (*send, pay, buy, delete, post, book, sign out*, …) or that the model flags as risky. Only a real tap
   on **Allow** approves it. See [privacy-and-safety.md](privacy-and-safety.md).
4. **Execute.** `Executor` re-finds each target in the latest snapshot just before acting and refuses
   if it moved or changed. It never retries a tap or typing automatically, and checks the stop flag before
   every input.
5. **Verify.** The next step sees whether the screen changed. `ToggleCheck` confirms simple on/off
   requests from the switch state without another model call.

### Strong model: planning and rescue

- **`Planner`.** At the start of a task, a stronger model writes a short plan (screens to visit, exact
  labels, pitfalls, an optional vetted deep link) in the background. The fast model follows it. The
  plan never blocks or fails a task.
- **`Escalation`.** When the fast model looks lost (failed actions, several steps with no effect, coming
  back to a screen it already saw), a single step is handed to the strong model.

Both are configured with the *planner model* preference; set it to `off` to disable them.

### Playbooks

`assets/playbooks/*.txt` hold short, practical notes for 40+ apps: where search is, how sending works,
and which pop-ups to dismiss. `Playbooks` picks the right one from the goal and the app in front. See
[playbooks.md](playbooks.md) to add one.

## Voice pipeline

| Mode | Component | What happens | Leaves the phone? |
|---|---|---|---|
| Wake | `HandsFree` + Vosk | Listens only for "Hey Wani" | No |
| Command | `HandsFree` + `SpeechToText` (Moonshine) | Records until you stop, transcribing as it goes | No, unless the transcript looks wrong |
| Conversation | `LiveVoice` + `GeminiLive` | Streams your voice to Gemini Live, which answers aloud and hands phone work to the agent through one tool | Yes, after the wake word |
| Duplex | `HandsFree` + `BargeIn` | Mic stays open while a reply plays so you can interrupt; `BargeIn` tells your voice from the phone's own echo | Only once you're talking |

Instant commands always take the on-device path, which is faster. If Live fails, Wani falls back to the
classic path. `ContactNames` gives the speech model contact names as hints; the names stay on the phone.

## Source layout

```
app/src/main/java/ai/updraft/app/
├── MainActivity.kt          Home screen: talk or type, setup checklist, last result
├── Prefs.kt                 Local settings (API key, models, mic mute, Live toggle)
├── ActivityLog.kt           One JSON line per task, no screen content
├── agent/
│   ├── Agent.kt             The see → think → act loop
│   ├── Action.kt            Action grammar and parser
│   ├── ScreenReader.kt      Accessibility tree → numbered element list
│   ├── Executor.kt          Gestures and input, with re-checks and a stop flag
│   ├── SafetyGate.kt        Which actions need the user's OK
│   ├── Sensitive.kt         Banking / payment / password / health apps: masking
│   ├── FastPath.kt          Parses instant commands
│   ├── Instant.kt           Runs instant commands through intents and APIs
│   ├── Shortcuts.kt         Learns and replays finished tasks
│   ├── Planner.kt           Strong-model plan at task start
│   ├── Escalation.kt        When to hand a step to the strong model
│   ├── Playbooks.kt         Loads assets/playbooks
│   ├── ToggleCheck.kt       Model-free check for on/off requests
│   └── Contacts.kt          Spoken name → contact
├── llm/
│   ├── ModelClient.kt       Model interface
│   ├── GeminiClient.kt      Gemini generateContent over HTTPS (rate-limit rotation, hedged calls)
│   └── GeminiLive.kt        Gemini Live WebSocket session
├── service/
│   ├── UpdraftService.kt    The accessibility service; routing; task thread
│   ├── LiveVoice.kt         Conversation mode
│   ├── HighlightOverlay.kt  Click-through cursor showing the next touch
│   ├── ControlPanel.kt      Status, Stop, Allow/Deny
│   ├── VoiceIsland.kt       Status pill around the front camera
│   ├── MicBubble.kt         Floating mic bubble
│   └── QuickStart.kt        Quick Settings tile, widget, notification actions
├── voice/
│   ├── HandsFree.kt         Always-on mic loop (wake / command / duplex / paused)
│   ├── SpeechToText.kt      Moonshine streaming STT
│   ├── TranscriptCheck.kt   Trust the local transcript or ask the cloud?
│   ├── BargeIn.kt           User voice vs. echo
│   ├── ModelStore.kt        Bundled or downloaded speech models (SHA-256 checked)
│   ├── ContactNames.kt      Contact names as speech hints
│   ├── VoiceRecorder.kt     Push-to-talk recorder
│   ├── AudioOut.kt          Streams Live audio replies
│   └── Speaker.kt           System text-to-speech
├── ui/                      Brand palette and shared UI helpers
└── debug/DebugBridge.kt     adb control, debug builds only
```

Unit tests live in `app/src/test/` and cover the pure logic: action parsing, fast-path parsing, deep
links, the planner, playbooks, sensitive-app detection, escalation, toggle checks, barge-in, transcript
checks and the model store.
