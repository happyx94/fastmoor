# Security

## What Fastmoor can do

Fastmoor deliberately gives itself **ADB shell–level access to the phone it runs on**. After pairing, it can do anything
the `adb shell` user can: change secure settings, toggle radios, inject taps and text, grant permissions with `pm grant`, read screen content through its accessibility service (if you enable it), and run arbitrary shell
commands that your macros contain. Treat it like leaving a computer plugged in with USB debugging authorized.

Risk model, plainly:
- **Wireless debugging stays on.** Anyone on the same network who can pair with, or is already authorized on, your
  phone's `adbd` gets shell access. Only keep it on for networks you trust. The optional fixed port 5555 makes the phone
  easier to find; leave it off unless you need it.
- **Macros run shell commands.** Only import macros you have read. A macro from someone else can do anything ADB can.
- **The webhook trigger** is off by default. When on, it answers only this phone (loopback), Tailscale, and Wi-Fi
  networks you trusted by name; mobile data and other networks get no response (the port is open on every network while the switch is on). Each macro has its own secret token in the
  URL (`/run/<token>`), requests are rate-limited, and tokens are never logged. Anyone with a token on an allowed network
  can fire that macro.
- **Automation broadcasts** (`docs/AUTOMATION.md`) are protected by a signature|privileged permission, so only the ADB
  shell user, root and the system can send them; other apps cannot.
- Fastmoor has no analytics and no server. Network access is used only by macros you write (HTTP actions, webhook).

## Reporting a vulnerability

Please use GitHub's **private vulnerability reporting** on this repository (Security → Report a vulnerability). Do not
open a public issue for security problems.
