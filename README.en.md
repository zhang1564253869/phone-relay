# Muse Phone Relay

**English** | [中文](README.md)

An open-source tool that lets an AI agent remotely operate an Android phone inside a chat session—reading the screen, tapping, swiping, typing, launching apps, and taking screenshots—without root, without exposing ports on the phone, and with a self-hosted relay.

![App Icon](assets/icon-512.png)

The phone only initiates outbound HTTPS connections to the relay and never exposes any ports. A controller (such as an AI assistant on a Linux host) submits commands to the relay and waits for the results.

Current version: **v1.6** (`versionCode` 7).

## How It Works

```
Controller (phone_ctl.py) ──HTTPS──> Relay ──long polling──> Android App
     POST /agent/cmd                Command queue            RelayService
     GET  /agent/result/<id>        (token auth)             + accessibility service
```

- **Android app** (`android/`): A thin executor. `RelayService` runs as a foreground service, using long polling to fetch commands from the relay and return results; `PhoneAccessibilityService` uses Android accessibility APIs to perform screen reading, taps, swipes, text input, and screenshots.
- **Relay**: Two interchangeable implementations sharing `relay/core.cjs`.
  - **Cloudflare Workers** (`workers/`): Worker + Durable Object with SQLite storage so the command queue persists across restarts.
  - **Node.js** (`relay/server.js`): Single-instance server with an in-memory queue. Requires `RELAY_TOKEN`; listens on `PORT` (default `3000`). Any upstream reverse proxy must allow requests to stay open for 60+ seconds.
- **Controller** (`client/phone_ctl.py`): Submits commands and waits for results. Configured via `--server` / `--token` flags, or `PHONE_RELAY_SERVER` / `PHONE_RELAY_TOKEN` environment variables.

Every request carries `X-Auth-Token`. The phone, relay, and controller share a random token; anyone with the token can access all endpoints, so keep it secret and always use HTTPS on public networks.

## Relay Endpoints

| Request | Behavior |
| --- | --- |
| `POST /agent/cmd` | Enqueues `{"cmd": {"action": "tap", "params": {"x": 120, "y": 400}}}`; returns `{"id": "…"}` |
| `GET /phone/poll` | Fetches one command; waits up to 25s, returns `204` if the queue is empty |
| `POST /phone/result` | Stores `{"id": "…", "ok": true, "data": {…}}`; first upload wins for a given `id` |
| `GET /agent/result/<id>` | Waits up to 60s for a result; returns `{"pending": true}` on timeout |
| `GET /health` | Returns `{"ok": true}` |

Up to 100 recent commands and 100 recent results are kept. Commands expire if not fetched within 60 seconds. Tap and swipe coordinates are in device screen pixels. `ui_tree` returns up to 30 levels / 2,000 nodes. Screenshots are returned as Base64 JPEG (max width 1080, quality 60) along with the encoded byte size—scale tap coordinates using the ratio between `screen_size` and the screenshot dimensions.

## Commands

```
python3 client/phone_ctl.py ping                  # Liveness check
python3 client/phone_ctl.py size                  # Screen dimensions (pixels)
python3 client/phone_ctl.py tree                  # Accessibility UI tree (JSON)
python3 client/phone_ctl.py shot [out.jpg]        # Screenshot
python3 client/phone_ctl.py tap X Y
python3 client/phone_ctl.py swipe X1 Y1 X2 Y2 [MS]
python3 client/phone_ctl.py input TEXT
python3 client/phone_ctl.py key NAME             # e.g., back, home, recents
python3 client/phone_ctl.py open PACKAGE         # Launch app by package name
```

Starting in v1.2, multiple steps can also be bundled into a single command so an entire flow (open search box → type → search) takes one network round trip instead of one per step.

## Setup

> **Want to set up the full stack yourself?** See [DEPLOY.md](DEPLOY.md) (currently in Chinese): from generating tokens, deploying the Worker, and injecting secrets, to installing the app, enabling accessibility, sending commands from the controller, and troubleshooting—step by step. Below is a quick overview.

### 1. Deploy the Relay

**Cloudflare Workers (recommended):**

```bash
cd workers
# Set the two relay tokens as secrets first, then
npx wrangler deploy
```

Your relay URL will be `https://phone-relay.<your-subdomain>.workers.dev`.

**Or Node.js:**

```bash
RELAY_TOKEN='<generate-a-long-random-token>' PORT=3000 node relay/server.js
```

Place it behind an HTTPS proxy that allows requests to wait 60+ seconds, and run only a single instance (the queue lives in process memory).

### 2. Install the App

Build the APK yourself (see below) or use a signed release build. On the phone:

1. Install the APK.
2. In system settings, enable the accessibility service for **Muse Phone Relay** (only the phone owner can do this).
3. Open the app, enter the relay URL and token, and start the service. The token is stored in the app's private preferences; app backups are disabled.
4. Optional: Tap "Floating window permission", find Muse Phone Relay in system settings, and allow displaying over other apps. Return and tap "Show floating button". If denied, you can still start/stop from the main screen. On HyperOS, if it does not appear, also check the floating window permission in app info.

#### Floating Button

- Single-tap to toggle the relay: green "On" means the service is running, gray "Off" means stopped. "…" means requesting permission or starting. Check the main screen for connection status. The button uses the last saved configuration.
- Drag and release to remember its relative position. Long-press to open the main screen or hide the button. Hiding does not stop the relay. When the process is recreated, the button is restored according to your display preference and current permissions.
- A 44dp button stays visible during execution. Tapping the button to stop halts subsequent steps, though already-submitted actions cannot be undone and the queue is not cleared. The system may hide overlays or cancel touches; the "Stop" notification acts as a fallback.
- Screenshots may include the button; the UI tree only reads the target window. Reading or acting is rejected when the button becomes the active window, opens a menu, or window ownership is unclear. Tap and swipe bounding boxes must avoid the button and a 6dp margin; position changes or system magnification can still cause mis-taps, so drag it to an empty area.

### 3. Test from the Controller

```bash
export PHONE_RELAY_SERVER='https://phone-relay.<your-subdomain>.workers.dev'
export PHONE_RELAY_TOKEN='<same-token>'
python3 client/phone_ctl.py ping
python3 client/phone_ctl.py shot
```

### Phone Tips (Xiaomi / MIUI)

- Set the app's battery saver policy to **No restrictions** and lock it in Recents—background freezing is the most common reason a phone goes "offline."
- MIUI blocks background apps from launching other apps; if launching an app fails, bring the target app to the foreground from Recents first.

## Capabilities and Limitations

**Supported:** UI tree, tap, swipe, text input, four system keys, launching apps that have a launcher entry, screenshots, screen size, ping. `START_STICKY` brings the service back if the system reclaims it.

**Not supported (v1 scope):** Device pairing, multi-device, cross-process persistence (Node.js relay), command cancellation, automatic retry, live video, auto-start on boot, unlocking the phone, bypassing system permissions. Which nodes are readable, which apps can be opened, and whether screenshots work are all governed by Android. Text input falls back to the system clipboard and may overwrite existing clipboard contents.

Irreversible actions (sending messages, paying, deleting, submitting) must receive confirmation from the phone owner before commands are issued—the phone only executes instructions and does not judge what a button means.

## Known Limitations

- One relay connects to one phone.
- Commands expire if not fetched within 60 seconds; failing to fetch a result promptly does not mean the action did not happen—always verify current state via the UI tree or a screenshot before resending a command.
- Restarting the Node.js relay loses the queue (the Workers version stores it in a Durable Object and does not lose it).
- On some Xiaomi models, the accessibility screenshot callback can hang; starting in v1.2, screenshots have a 10-second hard timeout and retry with an alternative method without blocking the whole service.
- Every step takes a network round trip, so remote operation is noticeably slower than tapping directly.

## Building the APK

This project uses a manual build pipeline (no Gradle): aapt2 → kotlinc → standalone R8 (`d8`) → zipalign → apksigner. Requires JDK 17, Android SDK Platform 34, Build Tools 34.0.0, and a signing keystore.

```bash
set -eu
pr_tools="${ANDROID_HOME:?set Android SDK path}/build-tools/34.0.0"
pr_jar="$ANDROID_HOME/platforms/android-34/android.jar"
pr_kotlinc="$(readlink -f "$(command -v kotlinc)")"
pr_kotlin_lib="$(dirname "$(dirname "$pr_kotlinc")")/lib"
pr_build="$(mktemp -d)"

mkdir -p "$pr_build/gen" "$pr_build/classes" "$pr_build/dex"
"$pr_tools/aapt2" compile --dir android/res -o "$pr_build/res.zip"
"$pr_tools/aapt2" link -I "$pr_jar" --manifest android/AndroidManifest.xml \
  --version-code 7 --version-name 1.6 --java "$pr_build/gen" \
  -o "$pr_build/unsigned.apk" "$pr_build/res.zip"
javac -source 8 -target 8 -cp "$pr_jar" -d "$pr_build/classes" "$pr_build/gen/com/zhangkai/phonerelay/R.java"
"$pr_kotlinc" android/src -classpath "$pr_jar:$pr_build/classes" -jvm-target 1.8 -d "$pr_build/classes"
jar cf "$pr_build/app.jar" -C "$pr_build/classes" .
"$pr_tools/d8" --lib "$pr_jar" --min-api 30 --output "$pr_build/dex" \
  "$pr_build/app.jar" "$pr_kotlin_lib/kotlin-stdlib.jar"
zip -j "$pr_build/unsigned.apk" "$pr_build"/dex/classes*.dex
"$pr_tools/zipalign" -f 4 "$pr_build/unsigned.apk" "$pr_build/aligned.apk"
"$pr_tools/apksigner" sign --ks "${PHONE_RELAY_KEYSTORE:?set signing keystore}" \
  --out "$pr_build/phone-relay.apk" "$pr_build/aligned.apk"
"$pr_tools/apksigner" verify "$pr_build/phone-relay.apk"
printf '%s\n' "$pr_build/phone-relay.apk"
```

The Kotlin code uses only public SDK APIs and the Kotlin standard library; the APK contains no native libraries and runs on arm64 (`minSdk` 30, `targetSdk` 34).

## Repository Layout

| Path | Purpose |
| --- | --- |
| `android/` | App source: manifest, resources, Kotlin sources |
| `assets/icon-512.png` | Launcher icon |
| `relay/` | Shared relay core (`core.cjs`) + Node.js server |
| `workers/` | Cloudflare Workers relay (Durable Object) |
| `client/phone_ctl.py` | Controller CLI tool |
| `DEPLOY.md` | Full self-hosted deployment guide |
| `deploy/` | **Not in repo** — production deployment files, tokens, keystore passwords |
| `keystore/` | **Not in repo** — signing keystore |

## Security Notes — Read Before Publishing or Deploying

- **Never commit `deploy/` or `keystore/`**: They contain production relay tokens, Cloudflare API tokens, and the signing keystore. They are covered by `.gitignore`; check `git status` before every push.
- The relay URL and token are entered at runtime in the app (and passed via environment variables on the controller). No credentials are hardcoded in the source code.
- The app does not send data anywhere other than the relay URL you configure.

## License

MIT — see [LICENSE](LICENSE).
