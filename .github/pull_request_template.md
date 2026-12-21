## What and why

<!-- What does this change, and why is it needed? Link the issue: "Fixes #123". -->

## How it was tested

- [ ] `./gradlew testDebugUnitTest assembleDebug` passes
- [ ] Tried on a device or emulator (model, Android version): 
- [ ] `scripts/bench.sh` before/after (needed for changes to the agent loop, prompts, fast path or executor)

<!-- Paste the benchmark tables or describe the manual test. -->

## Checklist

- [ ] Consequential actions still go through `SafetyGate`; sensitive-app masking is unchanged or stronger
- [ ] No API keys, screen content or typed text are logged
- [ ] Docs updated (README / `docs/`) if behaviour, commands or setup changed
- [ ] Any borrowed code is MIT/Apache-2.0 and recorded in `THIRD_PARTY_NOTICES.md`
