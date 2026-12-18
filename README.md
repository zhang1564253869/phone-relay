# Muse Phone Relay

[English](README.en.md) | **中文**

在聊天会话里远程操作一台安卓手机：读屏、点击、滑动、输入、打开应用、截图——靠的是手机上一个小巧的无障碍服务应用，加一个中间中继。

![应用图标](assets/icon-512.png)

手机只主动向中继发起 HTTPS 连接，从不暴露任何端口。控制端（比如 Linux 主机上的 AI 助手）把命令提交给中继，再等待结果返回。

当前版本：**v1.6**（`versionCode` 7）。

## 工作原理

```
控制端 (phone_ctl.py) ──HTTPS──> 中继 ──长轮询──> 手机应用
   POST /agent/cmd                  命令队列          RelayService
   GET  /agent/result/<id>         (token 鉴权)       + 无障碍服务
```

- **安卓应用**（`android/`）：一个瘦执行器。`RelayService` 以前台服务运行，向中继长轮询取命令并回传结果；`PhoneAccessibilityService` 通过安卓无障碍 API 真正执行读屏、点击、滑动、输入和截图。
- **中继**：两套可互换的实现，共用 `relay/core.cjs`。
  - **Cloudflare Workers**（`workers/`）：Worker + Durable Object，带 SQLite 存储，命令队列在重启后不丢失。
  - **Node.js**（`relay/server.js`）：单实例服务器，队列在内存里。需要设置 `RELAY_TOKEN`；监听 `PORT`（默认 `3000`）。前面的反向代理必须允许请求等待 60 秒以上。
- **控制端**（`client/phone_ctl.py`）：提交命令并等待结果。配置来自 `--server` / `--token` 参数，或 `PHONE_RELAY_SERVER` / `PHONE_RELAY_TOKEN` 环境变量。

每个请求都带 `X-Auth-Token`。手机、中继、控制端共用一个随机 token；拿到它就能访问全部接口，所以务必保密，公网部署时始终用 HTTPS。

## 中继接口

| 请求 | 行为 |
| --- | --- |
| `POST /agent/cmd` | 入队 `{"cmd": {"action": "tap", "params": {"x": 120, "y": 400}}}`；返回 `{"id": "…"}` |
| `GET /phone/poll` | 取一条命令；最多等 25 秒，队列为空返回 `204` |
| `POST /phone/result` | 存入 `{"id": "…", "ok": true, "data": {…}}`；同一 id 以第一次上传为准 |
| `GET /agent/result/<id>` | 最多等 60 秒取结果；超时返回 `{"pending": true}` |
| `GET /health` | 返回 `{"ok": true}` |

命令和结果各保留最近 100 条。命令 60 秒内没被取走就过期。点击/滑动坐标是设备屏幕像素。`ui_tree` 最多返回 30 层 / 2000 个节点。截图以 Base64 JPEG 返回（最大宽度 1080，质量 60），并附带编码后大小——用 `screen_size` 与截图尺寸的比例换算点击坐标。

## 命令一览

```
python3 client/phone_ctl.py ping                  # 存活检查
python3 client/phone_ctl.py size                  # 屏幕尺寸（像素）
python3 client/phone_ctl.py tree                  # 无障碍界面树（JSON）
python3 client/phone_ctl.py shot [out.jpg]        # 截图
python3 client/phone_ctl.py tap X Y
python3 client/phone_ctl.py swipe X1 Y1 X2 Y2 [MS]
python3 client/phone_ctl.py input TEXT
python3 client/phone_ctl.py key NAME             # 如 back、home、recents
python3 client/phone_ctl.py open PACKAGE         # 按包名打开应用
```

v1.2 起还支持把多步打包成一条命令，一整套流程（打开搜索框 → 输入 → 搜索）只花一次网络往返，不用每步一趟。

## 部署步骤

> **想自己完整搭一套？** 看 [DEPLOY.md](DEPLOY.md)：从生成 token、部署 Worker、注入 secret，到装 App、开无障碍、控制端发命令和常见问题，一步不落。下面是速览版。

### 1. 部署中继

**Cloudflare Workers（推荐）：**

```bash
cd workers
# 先把两个中继 token 设为 secret，然后
npx wrangler deploy
```

你的中继地址会是 `https://phone-relay.<你的子域名>.workers.dev`。

**或者 Node.js：**

```bash
RELAY_TOKEN='<生成一个足够长的随机 token>' PORT=3000 node relay/server.js
```

把它放在支持 60 秒以上等待的 HTTPS 代理后面，并且只跑一个实例（队列在进程内存里）。

### 2. 安装应用

自己打 APK（见下文）或使用已签名的发布构建。在手机上：

1. 安装 APK。
2. 在系统设置里为 **Muse Phone Relay** 开启无障碍服务（这一步只能手机主人自己做）。
3. 打开应用，填入中继地址和 token，启动服务。token 存在应用的私有偏好设置里；应用备份已禁用。
4. 可选：点「悬浮窗权限」，在系统设置中找到 Muse Phone Relay 并允许显示在其他应用上层。返回后点「显示悬浮球」。拒绝授权仍可用主界面启停。HyperOS 若未显示，请再检查应用详情中的悬浮窗权限。

#### 悬浮球

- 单击切换中继，绿色「开」表示服务运行中，灰色「关」表示已停止。「…」表示正在请求权限或启动。连接情况看主界面。球使用上次保存的配置。
- 拖动并松手记住相对位置。长按可打开主界面或隐藏球。隐藏不停止中继。进程重新创建时按显示偏好和当前权限恢复球。
- 执行期间保留 44dp 球。点球停止后不再执行后续步骤，已提交的动作无法撤回，队列不会清空。系统可能隐藏覆盖层或取消触摸，通知「停止」可兜底。
- 截图可能带球，界面树只读目标窗口。球成为活动窗口、打开菜单、窗口归属不明时拒绝读取或操作。点击和滑动的外接矩形须避开球及 6dp 边距，位置变化或系统放大仍可能导致误触，请拖到空白处。

### 3. 从控制端测试

```bash
export PHONE_RELAY_SERVER='https://phone-relay.<你的子域名>.workers.dev'
export PHONE_RELAY_TOKEN='<同一个 token>'
python3 client/phone_ctl.py ping
python3 client/phone_ctl.py shot
```

### 手机端小贴士（小米 / MIUI）

- 把应用的省电策略设为**无限制**，并在最近任务里锁定它——后台冻结是手机“失联”最常见的原因。
- MIUI 会拦截后台应用拉起其他应用；如果打开应用失败，先从最近任务把目标应用切到前台。

## 能做什么、不能做什么

**能做：** 界面树、点击、滑动、文本输入、四个系统按键、打开有启动入口的应用、截图、屏幕尺寸、ping。系统回收服务时 `START_STICKY` 会把它拉回来。

**不能做（v1 范围）：** 设备配对、多设备、跨进程持久化（Node 版中继）、命令取消、自动重发、实时视频、开机自启、解锁手机、绕过系统权限。哪些节点可读、哪些应用能打开、截图是否可用，都由安卓系统决定。文本输入会回退到系统剪贴板，可能覆盖剪贴板原有内容。

不可逆操作（发消息、付款、删除、提交）在下发命令前必须先得到手机主人确认——手机只负责执行指令，不判断某个按钮意味着什么。

## 已知限制

- 一个中继只连一台手机。
- 命令 60 秒内没被取走就过期；结果没及时取走不代表动作没发生——重发命令前务必先用界面树或截图核对当前状态。
- Node 版中继重启会丢队列（Workers 版存在 Durable Object 里，不丢）。
- 部分小米机型上无障碍截图回调可能卡住；v1.2 起截图有 10 秒硬超时，并会换一种方式重试，不会把整个服务堵死。
- 每一步都要一次网络往返，远程操作明显比手点慢。

## 打包 APK

本项目用手工流水线构建（不用 Gradle）：aapt2 → kotlinc → 独立 R8（d8）→ zipalign → apksigner。需要 JDK 17、Android SDK Platform 34、Build Tools 34.0.0 和一个签名密钥库。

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

Kotlin 代码只用公开 SDK API 和 Kotlin 标准库；APK 不含原生库，可在 arm64 上运行（minSdk 30，targetSdk 34）。

## 仓库结构

| 路径 | 用途 |
| --- | --- |
| `android/` | 应用源码：清单、资源、Kotlin 源码 |
| `assets/icon-512.png` | 启动图标 |
| `relay/` | 中继共享核心（`core.cjs`）+ Node.js 服务器 |
| `workers/` | Cloudflare Workers 中继（Durable Object） |
| `client/phone_ctl.py` | 控制端命令行工具 |
| `DEPLOY.md` | 完整的自托管部署指南 |
| `deploy/` | **不在本仓库**——线上部署文件、token、密钥库密码 |
| `keystore/` | **不在本仓库**——签名密钥库 |

## 安全须知——发布或部署前必读

- **绝不要提交 `deploy/` 或 `keystore/`**：里面是线上中继 token、Cloudflare API token 和签名密钥库。它们已被 `.gitignore` 覆盖；每次推送前先看一眼 `git status`。
- 中继地址和 token 在应用运行时填入（控制端走环境变量）。源码里没有硬编码任何凭据。
- 应用不向你配置的中继地址之外的任何地方发送数据。

## 开源协议

MIT——见 [LICENSE](LICENSE)。
