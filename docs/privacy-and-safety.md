# Privacy and safety

Wani can see your screen and act in any app, so it is built to send as little as possible off the phone
and to ask before doing anything consequential. This page describes what the current code does.

## What stays on the phone

- **The wake word.** "Hey Wani" is detected offline by Vosk. Until you say it (or tap the bubble, tile,
  widget or notification), no audio leaves the device.
- **Speech-to-text.** Moonshine transcribes on the phone. Audio is sent to the cloud only when the local
  transcript looks unreliable (see `voice/TranscriptCheck.kt`) or when conversation mode is on.
- **Contact names** used as speech hints are read on the phone and never uploaded as a list.
- **Settings.** Your API key is encrypted with an Android Keystore key (AES-GCM) in app-private storage
  and is never logged. Cloud backup and device-to-device transfer are disabled
  (`android:allowBackup="false"` and `data_extraction_rules.xml`).
- **Learned shortcuts and the activity log** are stored in the app's private files.

## What is sent to the model provider

When a task needs the agent, Wani sends Google's Gemini API:

- your request (text, or the audio clip when it has to be heard again);
- a text description of the current screen: element roles, labels, states and positions;
- a screenshot, only when the model asks for one (`look`) and never in sensitive apps;
- in conversation mode, your voice after the wake word, streamed to Gemini Live.

The requests use **your** API key, so Google's terms for that key apply. Instant commands and learned
shortcuts don't call the model at all.

## Sensitive apps and lock screen

In banking, payment and wallet, password-manager, authenticator, crypto-wallet and health apps
(`agent/Sensitive.kt`, which uses a package list plus a word heuristic for the long tail):

- the agent still sees the layout and button names, so it can navigate;
- numbers, amounts, emails, 3-digit CVVs/PINs and text-field contents are **masked** before anything
  reaches the model; in password managers, authenticators and crypto wallets, non-clickable text is
  hidden too;
- password fields (`isPassword`) are hidden in **every** app, and verification/OTP codes are masked in
  system notification windows;
- screenshots are **refused** (and re-checked before and after capture).

While the phone is locked (`KeyguardManager`), wake-word listening, voice streaming and task execution
stay paused until you unlock.

## Confirmations

`agent/SafetyGate.kt` asks you before a tap, coordinate tap, tap-like swipe, non-editable `type`
fallback, direct phone call (`ACTION_CALL`) or deep link to an unrecognised web host when either:

- the target is a consequential command (in English, Spanish or Hindi/Hinglish): *send, pay, buy,
  order, checkout, delete, remove, uninstall, reset, transfer, withdraw, confirm, subscribe, post,
  publish, share, reply, call, book, donate, sign out, block, report, accept, approve, allow, grant,
  install, submit*, … (plus system permission/installer prompts); or
- the model itself flags the step as risky.

Only a real tap on **Allow** approves it (or `scripts/ud.sh allow` on debug builds, restricted to
`DUMP` callers such as `adb`). The model, a timer, an obscured overlay touch or a synthetic
accessibility click can never approve. Deep links are limited to an explicit scheme allowlist.

## Stopping Wani

- Press **Volume Down** while Wani is acting.
- Tap **Stop** on the floating panel, or tap the mic bubble.
- Say "Hey Wani" again to interrupt with a new command.
- Mute the always-on mic from the notification or the Quick Settings tile.

Once stopped, `Executor` refuses all further input until the next task.

## Execution rules

Based on Opensky's review rules (MIT):

- targets come from the latest screen snapshot and are re-checked just before input; if an element
  moved or changed, Wani refuses instead of guessing;
- taps and typing are never retried automatically;
- the stop flag is checked before every input.

## Logs

`files/activity.jsonl` keeps one line per task: the goal (which may include dictated text), the
outcome message, how it was started and short action names without typed-field values.
`files/shortcuts.json` stores learned replay steps in app-private storage (tasks using deep links or
sensitive apps are not saved). Release builds suppress content-bearing logcat messages via `SafeLog`.
Debug builds additionally write the full prompts and replies of the **last** task to `files/trace.txt`.
Check a trace before sharing it.

## Reporting problems

A privacy or safety bug (for example an action that should have asked first, or data that should have
been masked) is a security issue. Please report it as described in [SECURITY.md](../SECURITY.md).
