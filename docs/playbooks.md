# Writing app playbooks

A playbook is a short text file of practical notes about one app: where search is, how sending works,
and which pop-ups appear. The model knows apps in general. Playbooks stop it guessing at the details
that cost steps. They live in [`app/src/main/assets/playbooks/`](../app/src/main/assets/playbooks/),
one file per app, and are loaded by `agent/Playbooks.kt`.

Adding or improving a playbook is one of the easiest ways to contribute, and you don't need to write
any Kotlin.

## Format

```text
title: Clock
names: clock
words: alarm, alarms, timer, stopwatch, bedtime, wake me
packages: com.google.android.deskclock, com.sec.android.app.clockpackage, com.android.deskclock
- Tabs at the bottom: Alarm, Clock/World clock, Timer, Stopwatch (Samsung adds more).
- New alarm: the + button; set the time in the picker (switch to keyboard input if offered), then "OK"/"Save".
- Existing alarms have an on/off switch; don't toggle the wrong one - match the time exactly.
```

| Field | Meaning |
|---|---|
| `title` | Display name of the app |
| `names` | How people say the app's name in a request (*"whatsapp, whats app"*). A strong signal. |
| `words` | Task words that point to this app even when it isn't named (*"alarm"*, *"timer"*). Weaker than a name. Optional. |
| `packages` | Android package ids, including regional or OEM variants. Matched against the app in front. |
| `- note` | One practical note per line |

The file name is the app in `snake_case` (`google_maps.txt`).

## Writing good notes

- **Be concrete.** Use the exact labels on screen (*"the 'Message' box"*, *"'Place order'"*), where
  things are (*"search icon at the top right"*) and what success looks like (*"a sent message appears
  as a new bubble"*).
- **Cover the traps.** Look-alike buttons, pop-ups to dismiss (*"Not now"*, *"Later"*), and steps where
  the model tends to wander.
- **Add deep links when they exist.** For example
  *"Deep link: https://wa.me/&lt;number&gt;?text=&lt;text&gt; opens a prefilled chat (still needs Send)."*
- **Keep it short.** Three to eight notes. Every line is sent with the prompt.
- **Never write a note that skips a confirmation.** Sending, paying and deleting always go through the
  safety gate.
- Notes are for the **app's UI**, not personal data. Don't include names, numbers or accounts.

## Testing

1. Add the file and run `./gradlew testDebugUnitTest` (`PlaybooksTest` checks parsing).
2. Install a debug build and try a few real requests with `scripts/task.sh "..."`.
3. Read `files/trace.txt` to confirm your notes were included and helped.
4. In the pull request, include before/after step counts if you can.
