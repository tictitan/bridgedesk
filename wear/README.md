# Aria for Galaxy Watch (Wear OS)

Aria on your wrist: tap the mic, speak, and Aria answers on the watch. Works on **Wear OS 3+** —
Samsung Galaxy Watch 4 and newer (Watch 4/5/6/7/Ultra), Pixel Watch, etc. *(Galaxy Watch 3 /
Active 2 run Tizen and can't run it.)*

## What it does

- **Speak or type** a request — voice uses the watch's built-in speech input; a keyboard fallback is there too.
- **Three brains** (pick in ⚙ → Mode):
  - **Phone**: uses your phone's Aria over Wi-Fi via the phone app's *Watch link* — its tools, memory,
    Gmail, texts — no PC needed. Changes ask **Allow / Deny** on the watch.
  - **PC** (Connected): relays to your BridgeDesk hub's full Aria — every helper, email, fleet; changes
    come back to the watch as **Allow / Deny**.
  - **Watch** (Standalone): calls Claude directly with the watch's own API key — web search + memory.
  - **Auto** (default): phone if paired, else the PC, else the watch.
- **☀ Brief my day** button, rotating-bezel scrolling, round-screen layout.
- Phone-only actions (texts, calls) stay on the phone app; ask from the watch in PC mode instead.

The watch reuses the phone app's shared classes (`Store`, `SecureKey`, `GoogleAuth`, `WsClient`,
`AiClient`), so it gets the same **pinned-TLS hub connection** and **Keystore-encrypted API key**.

## Setup on the watch

Open Aria → ⚙:
- **Phone mode:** on the phone, Aria → ⚙ → *Watch link → Start → Copy*, then paste the `aria://…`
  link on the watch. Watch and phone must be on the **same Wi-Fi** (the watch's Bluetooth-only mode
  can't reach the phone's local link).
- **PC mode:** paste the same `bd://host:port?key=…&fp=…` pairing link the phone uses.
- **Watch mode:** paste an Anthropic API key (Haiku is the default-friendly choice for quick wrist answers).
Typing long strings is easiest with Samsung's "type on phone" keyboard option.

## Install (sideload)

On the watch: **Settings → About watch → Software → tap "Software version" 5×** (Developer options),
then **Developer options → ADB debugging + Debug over Wi-Fi**. Note the IP:port it shows, then from a PC:

```bash
adb connect <watch-ip>:<port>
adb install -r Aria-Watch.apk
```

(No PC handy? Phone apps like "Wear Installer" can push an APK from your phone to the watch.)

## Build

```bash
cd wear && bash build.sh   # -> wear/Aria-Watch.apk
```

CI builds it on every push and attaches `Aria-Watch.apk` to the release next to the phone's `Aria.apk`.
It's signed with the same release key as the phone app (once the keystore secrets are set).
