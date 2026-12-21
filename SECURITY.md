# Security policy

Wani runs as an Android accessibility service: it can read the screen and act in other apps. We take
security and privacy reports seriously.

## Supported versions

Wani is pre-1.0. Only the latest release and the `main` branch get security fixes.

## Reporting a vulnerability

**Please don't open a public issue.** Report it privately through GitHub:
[**Report a vulnerability**](https://github.com/Rohit-3D2Y/trywani/security/advisories/new)
(Security tab → *Report a vulnerability*).

Please include:

- what an attacker could do, and under what conditions;
- steps to reproduce, with the phone, Android version and Wani version;
- logs or a proof of concept if you have one (remove personal data first).

We aim to acknowledge reports within **3 working days** and to agree on a fix and disclosure timeline
with you. We are happy to credit you in the release notes.

## What counts

Examples of issues we want to hear about:

- a consequential action (send, pay, delete, post, …) running without a real **Allow** tap;
- screen content, typed text, amounts or one-time codes from sensitive apps reaching the model or logs;
- another app or website being able to start tasks, approve confirmations or reach the debug bridge on a
  release build;
- the API key leaking (logs, backups, other apps);
- prompt injection from on-screen content that leads to harmful actions despite the safety gate.

Model mistakes that the safety gate correctly stopped are ordinary bugs, so please file those as
normal issues.
