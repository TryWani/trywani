# Contributing to Wani

Thanks for helping make Wani better. This guide covers how to report issues, set up the project and
send changes.

## Ways to contribute

- **Report a bug.** Use the [bug report form](https://github.com/Rohit-3D2Y/trywani/issues/new?template=bug_report.yml).
  Include what you said or typed, the phone and Android version, and logs if you can.
- **Suggest a feature.** Use the [feature request form](https://github.com/Rohit-3D2Y/trywani/issues/new?template=feature_request.yml).
- **Add or improve an app playbook.** No Kotlin needed. See [docs/playbooks.md](docs/playbooks.md).
- **Fix a bug or build a feature.** For anything larger than a small fix, open an issue first so we can
  agree on the approach.

Security and privacy problems should **not** be filed as public issues. See [SECURITY.md](SECURITY.md).

## Setup

Follow [docs/development.md](docs/development.md). In short:

```bash
scripts/fetch-models.sh && scripts/fetch-moonshine.sh   # optional for compiling and tests
./gradlew testDebugUnitTest assembleDebug
```

## Making a change

1. Fork the repo and create a branch from `main` (`fix/...`, `feat/...`, `docs/...`).
2. Keep each pull request to one topic. Small PRs are reviewed faster.
3. Add or update unit tests for any logic you touch. Put decisions in pure functions so they can run
   on the JVM (see `FastPath`, `SafetyGate`, `BargeIn`).
4. Run `./gradlew testDebugUnitTest assembleDebug` locally. CI runs the same.
5. If you changed the agent loop, prompts, the fast path or the executor, run `scripts/bench.sh` on a
   real device and paste the before/after table in the PR.
6. Update the docs (README or `docs/`) when behaviour, commands or setup change.
7. Open the pull request and fill in the template.

### Code style

- Kotlin, following the official [Kotlin coding conventions](https://kotlinlang.org/docs/coding-conventions.html).
- Short KDoc on every class saying **what it is for and why**, as in the existing files.
- Comments explain *why* (a measured quirk, a phone that behaves differently), not *what*.
- No new dependency without a good reason. The app deliberately keeps them few, to stay small and auditable.
- Never log API keys, screen content or typed text.

### Commit messages

Start with the area and a short summary in the imperative, for example:

```
Voice: shorter end-of-speech wait
Speed: skip opening Settings when a direct page link exists
Docs: add playbook guide
```

## Safety rules for changes

Wani acts on people's phones, so some rules are not negotiable:

- Consequential actions (send, pay, delete, post, …) must go through `SafetyGate`. Only a real tap on
  **Allow** may approve them.
- Don't weaken `Sensitive` masking, and don't send screenshots from sensitive apps.
- The executor must keep re-checking targets before input and must never auto-retry taps or typing.
- The debug bridge must stay limited to debuggable builds.

## Licensing rule for borrowed code

Wani is MIT-licensed. By contributing, you agree that your contribution is licensed under the
[MIT License](LICENSE).

- Only copy or adapt code from **MIT** or **Apache-2.0** projects, and record it in
  [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) with the project, the license, the copyright line and
  what was used.
- **Never** copy from GPL, AGPL or non-commercial projects (for example Blurr, mobilerun-portal, droid
  or Open-Interface), not even small snippets. Reading them for ideas and then writing different code is
  also risky; when in doubt, ask in the issue first.

## Code of conduct

This project follows the [Code of Conduct](CODE_OF_CONDUCT.md). Be kind and assume good intent.
