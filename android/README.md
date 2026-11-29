# Aria for Android

Aria on your phone. It's the existing BridgeDesk Android app with an **Aria chat tab**
added: you type a question, and your PC answers it. The phone holds no AI key and runs no
model — it relays your prompt to the **Claude CLI running on your PC** (the same engine the
Aria desktop app drives) through the BridgeDesk hub, and streams the reply back. Because the
PC does the thinking, Aria can see and drive your whole **BridgeDesk fleet** (your PCs and
this phone) while answering.

The app still does everything BridgeDesk did — the **Fleet** tab is the PC dashboard, and the
phone can still be shared to / controlled by your PCs — so nothing you had before is lost.

Three tabs: **Aria** (chat), **Dashboard** (native, below), **Fleet** (the PC web dashboard).

### Assistant front-end

The Aria chat shows the PC working as it happens: each step renders a friendly activity line
("Checking email", "Running a command", "Taking a screenshot") with a short `→ result` snippet
under it (from the relay's `ai.tool` / `ai.tool.result` events), then the final answer. A
**capability launcher** (scrollable chips above the box) kicks off common jobs — Check fleet, Run
on fleet, Triage email, Draft email, "What can you do?" — by sending the right prompt.

Capability scope — two modes, chosen automatically by the hub:

- **Full Aria (preferred):** when the PC runs the desktop Aria assistant, Aria sets
  `ARIA_ASSISTANT_URL` / `ARIA_ASSISTANT_TOKEN` on the hub, and `ai.ask` relays the prompt to
  Aria's own agent (every `aria-*` helper, browser, orchestrator, business) — streaming text, tool
  activity and **real per-action approval requests** back to the phone. So the phone has Aria's
  *full* capability.
- **Fallback (no Aria attached):** `ai.ask` runs a local `claude -p` with the fleet (`bridge_*`)
  and email (`email_*`) tools only; built-in shell denied.

Either way the phone UI is the same (activity lines + approval cards). See
`hub/assistant_relay.go` (relay client) and `hub/approvals.go` (fallback approvals).

### Standalone mode — the phone's own Claude (no PC needed)

The app can also run **entirely on the phone**, talking to the Anthropic API directly — useful when
no PC is reachable. Set it up in ⚙ → Phone access → **Assistant**: paste an Anthropic API key (stored
encrypted in the Android Keystore via `SecureKey.java` — never logged or synced), pick a model
(Sonnet / Opus / Haiku; default `claude-sonnet-5-5`), and choose a mode:

- **Auto** (default): use the PC's full Aria when a PC is paired, else the phone's own Claude.
- **Standalone**: always on-device.
- **Connected**: always relay to the PC.

Standalone runs the Messages API tool-use loop in the app (`Anthropic.java`) with an on-device tool
set (`StandaloneTools.java`): device info, files (read/list/write), shell, clipboard, notifications,
SMS/calls (read + send/dial), HTTP fetch, and **web search** (Anthropic's server-side tool). It
reuses the same activity lines and Allow/Deny approval cards as Connected mode.

**Memory + phone actions.** Aria keeps a long-term **memory** on the phone (`remember` / `recall`
tools; recent memories are fed into its system prompt, so it carries promises, names and
preferences across chats). It can also **set alarms/timers** (`set_alarm` / `set_timer`) and **add
calendar events** (`add_calendar_event`, opens the calendar prefilled to confirm).

**Listening mode.** Home → *Listening mode → Start* (one-time explanation + microphone permission).
While it's on, a permanent "🎙 Aria is listening" notification shows (with Stop). Aria runs speech-to-text
in a loop (on-device recognition preferred) and every few minutes sends the transcript chunk to Claude,
which may **only** `remember` notes (promises, tasks, names, dates, decisions) and `notify_me` when it can
help — no alarms, messages or other actions from overheard speech. The audio and raw transcript are
never stored; only the notes go to memory. It never restarts itself — only you turn it on. Recording
other people may need their consent where you live; tell people when it's on. (`ListenService.java`)

**Watch link.** ⚙ → *Watch link → Start* runs a small token-guarded HTTP server on the phone (port
47820, local Wi-Fi only) so the **Aria watch app** can use this phone's Aria — tools, memory, Gmail —
with no PC. Copy the `aria://…` link it shows and paste it on the watch (⚙ → Phone link). Requests
from the watch stream back, and any change asks Allow/Deny **on the watch**. *Rotate* issues a new token
(unpairs old watches). (`WatchLinkService.java`)

**On-device email (Gmail).** Connect Gmail in ⚙ → Assistant → *Gmail* (loopback+PKCE with Gmail
scopes, using your Google OAuth client; refresh token stored on the phone). Standalone then gets
`email_search` (Gmail search syntax — "is:unread", "from:bank"), `email_read`, and `email_send`
(gated), calling the Gmail API directly — so "search my email" works with no PC. See
`StandaloneTools` (gmail*) and `GoogleAuth.signInGmail` / `freshGmailToken`.

**Honest scope.** "Fully autonomous on the phone" means a *capable* assistant — reasoning, web
search/fetch, and phone-native actions — **not** literally everything the desktop can do. A phone
can't run the AWS CLI, Terraform, the desktop browser-automation, the orchestrator, or arbitrary OS
control; those still need **Connected** mode (the PC's full Aria). Camera, location, calendar,
contacts, and an in-app WebView browser aren't wired into Standalone yet (planned). The API key is
sensitive: it lives only in the Keystore, and outward actions still require Allow/Deny.

### Home — the phone Command Center

The app opens on a **Home** tab that's a command center for the phone: big **Ask Aria** and **Brief
my day** buttons, quick controls (assistant mode, start the floating bubble), **Today** (your
calendar events for the rest of the day), **Needs attention** (current notifications), and quick-ask
chips (triage email, summarize, remind me…). It reads the calendar and notifications directly for an
at-a-glance view; tapping an action hands off to Aria. Tabs: **Home · Aria · Dashboard · Fleet**.

**Suggested replies.** In the Command Center's **Needs attention** list, message notifications
(anything with an inline Reply action, e.g. WhatsApp/SMS/chat) get a **Suggest reply** button: Aria
drafts a reply in your voice, shows it, and — once you Allow — sends it back through the app's own
inline reply (`notification_reply` tool). Nothing is sent without your approval.

### Floating bubble — Aria on top of every app

Turn on **⚙ → Phone access → Floating Aria → Start** (grant "Display over other apps" once) and a
draggable **bubble** sits over everything. Tap it anywhere — home screen, email, a game — to expand
a mini chat that runs the same on-device Aria (tools + Allow/Deny cards), so Aria is your go-to
without leaving the app you're in. Drag to reposition; "Stop" from its notification removes it.
Implemented as `BubbleService.java` (a `SYSTEM_ALERT_WINDOW` overlay foreground service).

**Organize my day.** A **Brief my day** action (in the bubble and the chat launcher) has Aria read
your **calendar** (`read_calendar`) and current notifications, build a short prioritized plan, and
push it to you as a phone notification (`notify_me`). Grant Calendar access when prompted.
*(Automatic scheduled check-ins — a morning brief that fires on its own — are the next step.)*

### Operate any app (and hand off to the Claude app)

With **⚙ → Phone access → Allow remote touch & typing** on (the `ControlService` accessibility
service), Aria can drive any app step by step: `open_app` (by name), `read_screen` (a numbered list
of the visible buttons/text/fields of the app in front — Aria's own bubble is skipped), `tap`
(by element id or visible text), `type_text`, `scroll`, and `press` (back/home/recents/
notifications/quick settings/lock). It re-reads the screen after every action. `share_to_app`
sends text to another app — by default the **Claude app** (`com.anthropic.claude`) — so you can
hand a draft or question over. Taps, typing and sharing ask Allow/Deny (unless Auto-approve is on);
Aria refuses password fields and stops at logins, payments, 2FA and security prompts. Use it from
the **bubble** so the approval card shows on top of the app being controlled.

### Offline brain — no API key, no internet

Aria can also think with an open model that runs **entirely on the phone**: ⚙ → Assistant →
**Offline brain** → *Download* one of:

| Option | Model | Size | Notes |
|---|---|---|---|
| Fast | Qwen2.5 1.5B Instruct (Q4_K_M) | 1.1 GB | quickest, basic tasks |
| Balanced | Qwen2.5 3B Instruct (Q4_K_M) | 2.1 GB | better at tools, ~4 GB free RAM |
| Smart | Qwen3 4B (Q4_K_M) | 2.5 GB | smartest offline, flagship phones |

Downloads run in a foreground service (pause/resume) and are checked against a pinned size +
SHA-256 before use. **Brain** picks how Aria thinks: *Auto* (Claude when you have a key and
internet, offline otherwise — also if Claude can't be reached), *Claude only*, or *Offline only*.
Offline is much weaker than Claude: short answers and simple tool use (alarms, calendar, notes,
SMS, basic app control), no web search, more battery.

How it works: `native/build-llama.sh` cross-compiles llama.cpp's `llama-server` (pinned tag) for
arm64 with the NDK into `jniLibs/arm64-v8a/libllama_server.so`; `build.sh` packages it and the
manifest sets `extractNativeLibs` so Android lets the app execute it. `LocalLlm.java` starts it on
`127.0.0.1` with a random per-launch API key (other apps can't use it), waits for `/health`, talks
OpenAI-style chat + tool calls, and stops it after 5 idle minutes. CI builds the engine (cached);
a local build without the NDK simply ships without offline mode.

### Claude through your PC (no API key)

With a PC paired, **Auto** sends each chat to the Claude CLI on that PC (`claude -p`, using the
Claude login you already have there), so no Anthropic API key is needed on the phone. With the
Cloudflare relay this works from anywhere. If the PC can't be reached, Auto answers on the phone
instead, with Gemini or the offline brain.

### About you

⚙ → Assistant → **About you**: write who you are, the people in your life, your routines and how you
like answers. Every brain reads it before each chat, together with what Aria has remembered.

### Work profile

⚙ → Assistant → **Work profile** is off by default. When it is on, Aria can:
- see work-profile notifications (marked `work`) and reply to them;
- open work apps (`open_app` with `work=true`, or "open work Outlook") and list them (`work_apps`);
- read and tap work apps' screens through the accessibility service.

It cannot read work files or app data, because Android keeps those sealed from the personal
profile. The work profile's admin can block any of these. By default, work content is only shown to
the **offline brain** on the phone ("Keep work content on the phone"), because company policy often
forbids sending work data to outside AI. Turn that off only if your company allows it. Phone
notifications mirrored to a paired PC (for example Okta approvals) are not affected by this switch.

### Gemini brain

Paste a Gemini API key (aistudio.google.com, free tier available) in ⚙ → Assistant → **Gemini**
and pick **Gemini** as the brain (or leave **Auto**: Claude → Gemini → offline). Aria then runs on
Gemini (`gemini-flash-latest` / `gemini-pro-latest`) with the same tools, app control and Allow/Deny
gates; the key is Keystore-encrypted like the Claude key. `share_to_app` can also hand text to the
Gemini app. (Samsung Galaxy AI has no API for other apps; Aria can still operate its features —
Interpreter, Notes summaries — through app control.)

### Look

Deep-space gradient, frosted-glass cards with hairline neon edges, a cyan → violet accent, the
ARIA wordmark with a live pulse, pill tabs, a Home hero with a greeting and which brain is active,
animated chat bubbles and mono tool chips (`Ui.java` holds the whole palette and shapes). New
gradient spark icon (the white spark doubles as the tile / notification glyph).

### Live listening shortcuts

Start/stop listening mode in one tap: long-press the Aria icon → **Live listening** (also
**Ask Aria** and **Brief my day**), or add the **Aria listen** tile to Quick Settings (it shows
on while listening). Shortcuts carry a per-install secret so other apps can't switch the mic on;
the first use still walks you through consent and microphone permission, and the listening
notification with its **Stop** button is always shown.

### Per-action approvals

By default, when the PC's Aria wants to make a **change** (run a command, send an email, control a
device, move files…), it does *not* just do it — the phone shows an **Allow / Deny card** for that
specific action (with the command/recipient/path shown), and the model proceeds only if you tap
Allow. This uses the Claude CLI's `--permission-prompt-tool`: the relay starts a per-turn approval
MCP server (`hub/approvals.go`) that blocks on your decision (`ai.approval` → you → `ai.approve`).
Built-in shell and other escape tools are always hard-denied (no card). Flip **Auto-approve
changes** to skip the prompts for the current chat. Reads never prompt. Fleet "Run on fleet" workers
stay read-only unless Auto-approve is on (they have no per-device card yet).

## Dashboard tab

A native screen that mirrors the desktop Aria views, reading the hub over the same pinned-TLS
`/api/*` endpoints (`Api.java`), reads-only:

- **My Aria fleet** — every machine/phone in the mesh with an online/offline dot and how it's
  reached (this PC, direct, or *via &lt;hub&gt; · N hops*). From `/api/devices`.
- **Notifications** — what's waiting (messages, codes, alerts), each card with an **"Ask Aria what
  to do"** button that jumps to the chat and asks Aria for a one-line what-to-do + a drafted reply
  (nothing is sent — sending stays gated by *Allow changes*). From `/api/notifications`.
- **Local models** — the PC's Ollama models with a loaded/idle dot, or a note if Ollama isn't
  running. From a new hub endpoint `/api/models` (proxies `127.0.0.1:11434`; read-only).

Tap **↻ Refresh** to re-pull. Everything here is a read; the dashboard never changes a device.

```
 Phone                         PC (hub + Claude CLI)
 ┌───────────────┐   wss /ws   ┌──────────────────────────────┐
 │ Aria chat tab │────────────▶│ hub  ──spawn──▶ claude -p      │
 │  (AiClient)   │  ai.ask     │                 (stream-json)  │
 │               │◀────────────│   ai.delta / ai.tool / result  │
 └───────────────┘             │        │ bridge_* MCP (:47811) │
                               │        ▼                        │
                               │   BridgeDesk fleet (PCs/phone)  │
                               └──────────────────────────────┘
```

## Architecture

- **Transport:** the chat opens its own TLS-pinned WebSocket to the hub's dashboard channel
  `wss://<pc>:47810/ws?key=…` — the same pinning and access key used for pairing. No new
  ports, no new trust.
- **Brain:** the hub's new `ai.ask` handler (`hub/ai.go`) runs
  `claude -p --output-format stream-json` on the PC, with the BridgeDesk MCP server
  (`http://127.0.0.1:47811/mcp`) wired in so Claude can call the `bridge_*` fleet tools.
- **Phone side:** `AiClient.java` sends the prompt and dispatches `ai.delta` (text),
  `ai.tool` (a fleet tool the PC is about to run) and the final result (which carries a
  `--resume` session id so the conversation continues across messages). The UI lives in
  `MainActivity` as the **Aria** tab.

### Fleet assistant

Two quick actions sit above the chat box:

- **Check fleet** — one coordinating turn: Aria lists every online device and, per device, reports
  what needs attention (notifications, pending 2FA, anything waiting). Read-only.
- **Run on fleet…** — type a task, then tap it: the hub runs **one Claude worker per online
  device** (`ai.fleet`, capped at 4 in parallel), each scoped to its own machine, and the phone
  shows a live section per device. Honours the **Allow changes** toggle — off = the workers can
  only read.

`ai.fleet` lives in `hub/ai.go` (`runFleet`): it enumerates `hub.List()`, spawns a `runAI` turn
per device with a device-scoped prompt, tags every streamed event with the device name
(`ai.fleet.start` / `ai.delta` / `ai.tool` / `ai.fleet.done`), and returns a per-device summary.
You can also pass a `devices` list to target specific machines instead of all.

### Safety model (same spirit as Aria desktop)

- **Reading is free:** list devices/files, read a file, screenshot a device, read
  notifications and 2FA codes.
- **Changes are gated:** running a command, writing/moving files, remote tap/type, sending
  SMS/WhatsApp, dialing, mounting/transferring, acting on a notification — these are only
  offered to the model when you turn on **"Allow changes"** for that message. The relay
  enforces this on the PC with `--allowedTools` / `--disallowedTools`, so even your PC's
  global Claude permissions can't silently auto-approve a change requested from the phone.
  Built-in escape tools (Bash, Read, Write, Monitor, Task, web, …) are always denied; the
  phone can only use the fleet tools.
- Aria never asks for, stores, or types passwords, PINs, or 2FA/OTP codes.

What's intentionally **not** on the phone: PC-only desktop autonomy (screen-watch, the
orchestrator, local browser automation). Email and the business tools live in the Aria
desktop app and are a possible phase 2 (see below).

## Build

Needs the Android command-line tools (build-tools + a platform) and a JDK 17+. No Gradle,
no Android Studio. Works on Linux/macOS (CI) and on Windows via Git Bash (the script now
resolves `.bat`/`.exe` tools and falls back to Python when `zip` is absent).

```bash
export ANDROID_SDK=/path/to/android/sdk      # or ANDROID_HOME
cd android
bash build.sh                                 # -> android/BridgeDesk.apk (signed)
```

The hub (which carries the relay) builds as before:

```bash
cd hub
bash build.sh                                 # -> dist/BridgeDesk.exe (+ other targets)
```

Install the APK on the phone (`adb install -r android/BridgeDesk.apk`, or copy + tap it).
It installs over any existing BridgeDesk build because the package and release key are
unchanged.

## Use

1. On the PC, start BridgeDesk and make sure you're signed in to the Claude CLI there
   (`claude` runs on your existing login — subscription, API key, or Bedrock, whatever the
   desktop Aria uses). The relay uses the PC's own Claude login; nothing is stored on the phone.
2. On the phone, open **Aria** and pair: scan the dashboard QR, paste a `bd://…` link, or
   type the PC address + access key (+ fingerprint). This is unchanged from BridgeDesk.
3. The **Aria** tab is home. Ask a question. Flip **Allow changes** on before asking Aria to
   do something that changes a device. The **Fleet** tab is still the full PC dashboard, and
   **⚙ → Phone access** still shares this phone with your PCs.

## Reach it from anywhere (DNS name)

You can connect over the internet, not just the LAN, by entering a **DNS name** in the connect
screen instead of a LAN IP. Because the phone pins the hub's certificate by SHA-256 fingerprint and
does no hostname check, a home **dynamic-DNS** name whose WAN IP changes still verifies — the pin
is the identity, not the address. The Aria chat (`wss://<host>:47810`), the Fleet dashboard and the
phone↔PC link all use that same host, so all three work with the hostname.

On your router:

1. **Port-forward** TCP **47810** → this PC's LAN IP (give the PC a static DHCP lease). If your ISP
   blocks 47810, forward **443 → 47810** and use port 443 in the app.
2. Point a **dynamic-DNS** name at your home — DuckDNS/No-IP, or your router's built-in DDNS
   (e.g. `myhome.duckdns.org`).

Then in the app enter that DNS name, the same access key, and the fingerprint (strongly recommended
over the internet — it's what makes the changing-IP pinning safe). No hub change is needed: the hub
already listens on all interfaces (`0.0.0.0:47810`) and the fingerprint pin covers the new host.
Combine with the Google-account lock above so a leaked key alone can't connect. The loopback MCP
port (47811) is never exposed.

## Config knobs

- `ARIA_CLAUDE_BIN` (PC env): path to the `claude` binary if it isn't auto-found.
- The chat's working directory on the PC is `~/.bridgedesk/aria-mobile` (keeps per-chat
  session state for `--resume`).

## Verifying the relay without a phone

The hub ships a guarded self-test that drives the real relay against a running hub's MCP:

```bash
cd hub
ARIA_AI_SELFTEST=1 go test -run Selftest -v          # single-turn + fleet; real Claude calls, skipped otherwise
```

## Restrict access to your Google account(s)

When the hub is reachable from the internet, you can require that every client is **signed in to
one of your Google accounts** — on top of the TLS pin and the access key (defense in depth). The
real gate is an **email allowlist**; the access key still applies.

How it works: the phone signs in with Google (loopback + PKCE, same as Aria desktop — no Google
Play Services), gets a signed **ID token**, and sends it on every connection. The hub verifies the
token offline (RS256 signature via Google's published keys, issuer, expiry, `email_verified`) and
checks the email against the allowlist. Pure Go stdlib, no new deps. See `hub/google_auth.go`
(+ tests in `hub/google_auth_test.go`) and `android/.../GoogleAuth.java`.

**Turn it on (PC):**

```bash
bridgedesk google on you@gmail.com            # require sign-in; allow this account (comma-separate more)
bridgedesk google status                      # show current setting
bridgedesk google off                         # back to key-only
```

(or POST `requireGoogle` / `googleEmails` / `googleClients` to `/api/settings`.)

**Sign in (phone):** Aria → ⚙ Phone access → *Google account* → paste your **OAuth client ID**
(and secret, for a Desktop-type client) → **Sign in**. Reuse the same client you set up for Aria
desktop. Anyone else you allow simply uses **their own** OAuth client and their own allowlisted
email — the hub accepts any Google client by default; set `googleClients` to pin specific ones.

Notes: ID tokens last ~1 h and the phone refreshes silently via the stored refresh token; the
dashboard WebView gets a short-lived `aria_gid` cookie after a verified load. The MCP port (47811)
stays loopback-only and is unaffected. **Loopback is always exempt** — your own PC dashboard/MCP on
127.0.0.1 keeps working without a Google sign-in, so enabling this never locks you out locally.

### Hub-to-hub (peer) sign-in

The same gate covers hubs joining each other's mesh, not just phones/dashboards. Each hub gets its
own Google identity; when it dials a peer's `/link` (or registers via `/api/links`) it attaches a
fresh ID token (`X-Aria-Google` header), and the receiving hub — when `requireGoogle` is on —
verifies it with the email allowlist, on top of the access key and pinned cert. So a peer **hub** is
admitted to the fleet only if it presents a valid token for an allowed account.

Give each hub (each PC) its own identity, then require it fleet-wide:

```bash
bridgedesk google login <your-oauth-client-id> [client-secret]   # sign this hub in (opens the browser)
bridgedesk google on you@gmail.com                               # require it; allow this account
```

The token is read from the `X-Aria-Google` header, the `gid` query param, or the `aria_gid` cookie
— the same contract every client uses, so desktop Aria passes its own ID token the same way.

## Multi-account email (Gmail + Outlook)

Aria can read and help with several mailboxes from the phone — **no phone changes needed**: the
hub exposes `email_*` tools on its MCP, so the relay's Claude gets them automatically and you just
ask in chat ("any unread from the bank?", "reply to Sam that I'll call tomorrow"). Each mailbox is
a Gmail or Outlook/Microsoft-365 account you enrol **on the PC**; the hub keeps only a refresh
token and mints short-lived access tokens per call. See `hub/email.go`.

Tools: `email_accounts`, `email_list` (optional provider search — Gmail syntax like `is:unread
from:bob`, or Outlook keywords), `email_read`, `email_send`. Reading is free; **`email_send` is a
change** — gated by *Allow changes* and Aria shows you the recipient/subject/body first.

**Enrol a mailbox (on the PC):**

```bash
bridgedesk email add-gmail   <your-oauth-client-id> [client-secret]   # opens Google in your browser
bridgedesk email add-outlook <your-oauth-client-id> [client-secret]   # opens Microsoft sign-in
bridgedesk email list                                                 # show connected mailboxes
bridgedesk email remove you@gmail.com
```

- **Gmail:** reuse the same Google OAuth client as Aria desktop (it already grants
  `gmail.modify` + `gmail.send`). Enable the Gmail API for that client if you haven't.
- **Outlook/Microsoft 365:** an Azure app registration (public client) with delegated
  `Mail.Read`, `Mail.Send`, `offline_access`, and `http://127.0.0.1` as a redirect URI.

Add as many accounts as you like; when more than one is set up, tell Aria which (`account=`) or
she'll ask. End-to-end verification needs a mailbox enrolled and the new hub running; the offline
tests cover the MCP wiring and the ID-token/relay logic.

## Other possible work

A standalone on-phone engine (so the phone works when the PC is off). Out of scope for this build,
which keeps everything inside this repo (hub + APK) with no changes to the Aria desktop app.
