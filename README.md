# Muse Phone Relay

Remotely operate an Android phone from a chat session: read the screen,
tap, swipe, type, launch apps and take screenshots — through a small
accessibility-service app on the phone and a relay in the middle.

![App icon](assets/icon-512.png)

The phone only makes outbound HTTPS connections to the relay; it never
exposes a port. A controller (for example, an AI assistant on a Linux host)
submits commands to the relay and waits for results.

Tested on a REDMI K90. Current release: **v1.3** (`versionCode` 4).

## How it works

```
Controller (phone_ctl.py) ──HTTPS──> Relay ──long-poll──> Phone app
   POST /agent/cmd                     queue              RelayService
   GET  /agent/result/<id>            (token auth)        + AccessibilityService
```

- **Android app** (`android/`): a slim executor. `RelayService` runs as a
  foreground service, long-polls the relay for commands and uploads results.
  `PhoneAccessibilityService` performs the actual screen reading, taps,
  swipes, typing and screenshots via Android's Accessibility APIs.
- **Relay**: two interchangeable implementations sharing `relay/core.cjs`.
  - **Cloudflare Workers** (`workers/`): Worker + Durable Object with
    SQLite storage, so the command queue survives restarts.
  - **Node.js** (`relay/server.js`): single-instance server, in-memory
    queue. Requires `RELAY_TOKEN`; listens on `PORT` (default `3000`).
    A reverse proxy in front of it must allow requests to wait 60+ seconds.
- **Controller** (`client/phone_ctl.py`): submits commands and waits for
  results. Configuration comes from `--server` / `--token` or the
  `PHONE_RELAY_SERVER` / `PHONE_RELAY_TOKEN` environment variables.

Every request carries `X-Auth-Token`. The phone, the relay and the
controller share one random token; holding it grants access to all
endpoints, so keep it secret and always use HTTPS in public deployments.

## Relay API

| Request | Behaviour |
| --- | --- |
| `POST /agent/cmd` | Enqueue `{"cmd": {"action": "tap", "params": {"x": 120, "y": 400}}}`; returns `{"id": "…"}` |
| `GET /phone/poll` | Take one command; waits up to 25 s, empty queue returns `204` |
| `POST /phone/result` | Store `{"id": "…", "ok": true, "data": {…}}`; first upload per id wins |
| `GET /agent/result/<id>` | Wait up to 60 s for the result; timeout returns `{"pending": true}` |
| `GET /health` | Returns `{"ok": true}` |

Commands and results keep the most recent 100 entries each. A command
not picked up within 60 seconds expires. Tap/swipe coordinates are device
screen pixels. `ui_tree` returns at most 30 levels / 2000 nodes.
Screenshots are returned as Base64 JPEG (max width 1080, quality 60)
together with their encoded size — scale tap coordinates using
`screen_size` vs. the screenshot size.

## Commands

```
python3 client/phone_ctl.py ping                  # liveness check
python3 client/phone_ctl.py size                  # screen size in pixels
python3 client/phone_ctl.py tree                  # accessibility UI tree (JSON)
python3 client/phone_ctl.py shot [out.jpg]        # screenshot
python3 client/phone_ctl.py tap X Y
python3 client/phone_ctl.py swipe X1 Y1 X2 Y2 [MS]
python3 client/phone_ctl.py input TEXT
python3 client/phone_ctl.py key NAME             # e.g. back, home, recents
python3 client/phone_ctl.py open PACKAGE         # launch an app by package name
```

v1.2+ also supports batching several steps into a single command, so a
whole flow (open search box → type → search) costs one network round trip
instead of one per step.

## Setup

### 1. Deploy the relay

**Cloudflare Workers (recommended):**

```bash
cd workers
# set the two relay tokens as secrets, then
npx wrangler deploy
```

Your relay URL will be `https://phone-relay.<your-subdomain>.workers.dev`.

**Or Node.js:**

```bash
RELAY_TOKEN='<generate a long random token>' PORT=3000 node relay/server.js
```

Put it behind HTTPS with a proxy that allows 60+ second waits, and run
exactly one instance (the queue lives in process memory).

### 2. Install the app

Build the APK (see below) or use a signed release build. On the phone:

1. Install the APK.
2. In system Settings, enable the accessibility service for
   **Muse Phone Relay** (only the phone owner can do this step).
3. Open the app, enter the relay URL and the token, then start the
   service. The token is stored in the app's private preferences;
   app backup is disabled.

### 3. Test from the controller

```bash
export PHONE_RELAY_SERVER='https://phone-relay.<your-subdomain>.workers.dev'
export PHONE_RELAY_TOKEN='<the same token>'
python3 client/phone_ctl.py ping
python3 client/phone_ctl.py shot
```

### Phone-side tips (Xiaomi / MIUI)

- Set the app's battery saver policy to **Unrestricted** and lock it in
  the recents list — background freezing is the most common cause of
  the phone going quiet.
- MIUI blocks background apps from launching other apps; if a launch
  fails, bring the target app to the foreground via recents first.

## What it can and cannot do

**Can:** UI tree, tap, swipe, text input, four system keys, launching
apps that have a launcher entry, screenshots, screen size, ping.
`START_STICKY` resumes the service when the system reclaims it.

**Cannot (v1 scope):** device pairing, multiple devices, cross-process
persistence (Node relay), command cancellation, automatic replay,
real-time video, boot auto-start, unlocking the phone, or bypassing
system permissions. Android decides which nodes are readable, which
apps can be launched, and whether screenshots are available. Text
input falls back to the system clipboard and may overwrite its content.

Irreversible actions (sending messages, payments, deletions, submissions)
must be confirmed with the phone owner before the command is issued —
the phone executes instructions; it does not judge what a button means.

## Known limitations

- One phone per relay.
- A command not fetched within 60 s expires; a result not collected in
  time may still mean the action already happened — always verify state
  via the UI tree or a screenshot before re-issuing.
- The Node relay loses its queue on restart (the Workers version
  persists it in Durable Object storage).
- On some Xiaomi devices the accessibility screenshot callback can stall;
  v1.2+ caps a screenshot at a 10 s hard timeout and retries with a
  fallback method instead of blocking the service.
- Every step costs a network round trip, so remote operation is
  noticeably slower than tapping the phone by hand.

## Building the APK

The project uses a manual build pipeline (no Gradle): aapt2 → kotlinc →
standalone R8 (d8) → zipalign → apksigner. You need JDK 17, Android SDK
Platform 34, Build Tools 34.0.0, and a signing keystore.

```bash
set -eu
pr_tools="${ANDROID_HOME:?set Android SDK path}/build-tools/34.0.0"
pr_jar="$ANDROID_HOME/platforms/android-34/android.jar"
pr_kotlinc="$(readlink -f "$(command -v kotlinc)")"
pr_kotlin_lib="$(dirname "$(dirname "$pr_kotlinc")")/lib"
pr_build="$(mktemp -d)"

mkdir -p "$pr_build/compiled" "$pr_build/dex"
"$pr_tools/aapt2" compile android/res/xml/accessibility_config.xml -o "$pr_build/compiled"
"$pr_tools/aapt2" link -I "$pr_jar" --manifest android/AndroidManifest.xml \
  -o "$pr_build/unsigned.apk" "$pr_build"/compiled/*.flat
"$pr_kotlinc" android/src -classpath "$pr_jar" -jvm-target 1.8 -d "$pr_build/app.jar"
"$pr_tools/d8" --lib "$pr_jar" --min-api 30 --output "$pr_build/dex" \
  "$pr_build/app.jar" "$pr_kotlin_lib/kotlin-stdlib.jar"
zip -j "$pr_build/unsigned.apk" "$pr_build"/dex/classes*.dex
"$pr_tools/zipalign" -f 4 "$pr_build/unsigned.apk" "$pr_build/aligned.apk"
"$pr_tools/apksigner" sign --ks "${PHONE_RELAY_KEYSTORE:?set signing keystore}" \
  --out "$pr_build/phone-relay.apk" "$pr_build/aligned.apk"
"$pr_tools/apksigner" verify "$pr_build/phone-relay.apk"
printf '%s\n' "$pr_build/phone-relay.apk"
```

Kotlin code uses only public SDK APIs and the Kotlin standard library;
the APK contains no native libraries and runs on arm64 (minSdk 30,
targetSdk 34).

## Repository layout

| Path | Purpose |
| --- | --- |
| `DESIGN.md` | Architecture, protocol, security boundaries, v1 scope |
| `BUILD-NOTES.md` | Build handover notes |
| `android/` | App source: manifest, resources, three Kotlin files |
| `assets/icon-512.png` | Launcher icon |
| `relay/` | Shared relay core (`core.cjs`) + Node.js server |
| `workers/` | Cloudflare Workers relay (Durable Object) |
| `client/phone_ctl.py` | Controller CLI |
| `deploy/` | **Not in this repo** — live deployment files, tokens, keystore passwords |
| `keystore/` | **Not in this repo** — signing keystore |

## Security — read before publishing or deploying

- **Never commit `deploy/` or `keystore/`**: they hold live relay
  tokens, the Cloudflare API token and the signing keystore. They are
  covered by `.gitignore`; check `git status` before every push.
- The relay URL and token are entered in the app at runtime (or via
  environment variables for the controller). No credential is hard-coded
  in the source.
- The app sends no data anywhere except to the relay URL you configure.

## License

MIT — see [LICENSE](LICENSE).
