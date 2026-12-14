# 部署指南：自己搭一套 Phone Relay

这份文档手把手带你把整套系统部署成你自己的：一个跑在 Cloudflare Workers 上的中继、一台装了执行器 App 的安卓手机、一台跑控制端脚本的电脑。三者之间只靠两个 token 鉴权，没有账号体系。

全文的地址和 token 都是占位符（`<...>`），照做时换成你自己的。**不要把真实 token 写进任何会提交到 git 的文件。**

## 架构一分钟

```
控制端 (client/phone_ctl.py) ──HTTPS──> 中继 (Workers + Durable Object)
                                            │  手机长轮询取命令
                                            v
                                    手机 App (RelayService + 无障碍服务)
```

- 手机只主动往外连中继，不开任何端口，所以不需要内网穿透、不需要手机有公网 IP。
- 中继分两个角色：**agent**（控制端，提交命令、取结果）和 **phone**（手机端，取命令、回结果），各用一个 token，互不通用。
- 所有请求都带请求头 `X-Auth-Token: <对应角色的 token>`。

## 前置条件

| 需要 | 说明 |
| --- | --- |
| Cloudflare 账号 | 免费版即可；部署 Worker 时会让你选一个 `*.workers.dev` 子域 |
| Node.js 18+ 和 npm | 用来跑 wrangler（Cloudflare 官方 CLI）；只在部署时用一次 |
| 一台安卓手机 | Android 11（API 30）或更高 |
| Python 3 | 跑控制端 `client/phone_ctl.py`，无第三方依赖 |
| （可选）JDK 17 + Android SDK | 只有想从源码自己打 APK 时才需要，见第 3 步方式 B |

## 第 1 步：生成两个 token

token 就是这套系统的全部钥匙，当密码保管。用任意密码学安全的随机源生成两个不同的：

```bash
openssl rand -hex 32   # 记为 AGENT_TOKEN，控制端用
openssl rand -hex 32   # 记为 PHONE_TOKEN，手机用
```

把两个值存进你的密码管理器。后文用 `<你的 AGENT_TOKEN>` 和 `<你的 PHONE_TOKEN>` 指代。

> 偷懒选项：中继也支持只设一个共享 token（环境变量 `RELAY_TOKEN`），agent 和 phone 都用它。能跑通，但两端任意一端泄露就全泄露，只建议本机调试时用。

## 第 2 步：部署中继 Worker

```bash
git clone <本仓库地址>
cd phone-relay/workers
npx wrangler login      # 浏览器里授权你的 Cloudflare 账号
npx wrangler deploy
```

`workers/wrangler.toml` 里已经写好了关键配置，部署前值得看一眼：

- `name = "phone-relay"`：Worker 名字，你的中继地址会是 `https://phone-relay.<你的子域>.workers.dev`。想换名字改这里，地址随之变。
- `[[durable_objects.bindings]]`：把 Durable Object 类 `RelayDO` 绑到变量名 `RELAY`，命令队列和结果都存在它里面。
- `[[migrations]] tag = "v1"` + `new_sqlite_classes = ["RelayDO"]`：这是 Durable Object 的迁移声明，告诉 Cloudflare 首次部署时新建一个带 SQLite 存储的 DO 类。**保持原样不要删**，删了或改名会导致部署失败或队列数据对不上。以后升级本项目代码时，这个迁移块同样不要动。

部署成功后 wrangler 会打印出你的中继地址，记下来。

### 注入 token（Worker secret）

token 不写进代码、也不写进 `wrangler.toml`，而是作为加密 secret 注入：

```bash
cd phone-relay/workers
npx wrangler secret put RELAY_AGENT_TOKEN   # 粘贴 <你的 AGENT_TOKEN> 回车
npx wrangler secret put RELAY_PHONE_TOKEN   # 粘贴 <你的 PHONE_TOKEN> 回车
```

（可选）设备绑定：再注入一个 secret `RELAY_DEVICE_ID`，值填手机 App 主界面底部显示的「本机设备 ID」。设了之后，中继只接受这一台手机的 phone 端请求，别的设备拿 PHONE_TOKEN 也连不上。不设则不校验设备。

### 验证中继活着

```bash
curl -H "X-Auth-Token: <你的 AGENT_TOKEN>" https://phone-relay.<你的子域>.workers.dev/health
# 期望返回 {"ok":true}；不带 token 或 token 错会返回 401
```

### 备选：不用 Cloudflare，用 Node 自托管

`relay/server.js` 是同一套核心的 Node 版（队列在内存里，重启即丢，只适合自托管小规模使用）：

```bash
cd phone-relay
RELAY_AGENT_TOKEN='<你的 AGENT_TOKEN>' RELAY_PHONE_TOKEN='<你的 PHONE_TOKEN>' \
  HOST=127.0.0.1 PORT=8787 node relay/server.js
```

默认监听 `127.0.0.1:8787`。要给外网手机用，必须再套一层支持长连接（请求最长会等 60 秒以上）的 HTTPS 反向代理，并且**只跑一个实例**（多实例之间队列不共享）。

## 第 3 步：安装手机 App

### 方式 A：直接用 Release 里的 APK（推荐先试这个）

前提和须知：

- App 的中继地址和 token 都是**运行时在 App 界面里填**的，源码里没有任何写死的服务器地址，所以官方 APK 不用改、不用重打包，装上填你自己的中继就能用。
- Release APK 用的是项目方的签名密钥。你之后若改用自己从源码打的包（自己的密钥），签名不同，**不能覆盖升级**，要先卸载旧版再装。
- 只从你信任的来源下载 APK，并核对 Release 页给出的 SHA-256。

装好后跳到下面的「开无障碍 + 填配置」。

### 方式 B：从源码自己构建 APK

本项目不用 Gradle，用手工流水线：aapt2 → kotlinc → 独立 R8 做 d8 → zipalign → apksigner。需要 JDK 17、Android SDK Platform 34、Build Tools 34.0.0、Kotlin 编译器（kotlinc）、独立版 R8（`r8.jar`，8.7.18 或兼容版本；Build Tools 自带的 d8 处理 Kotlin 元数据有已知问题，故用独立 R8）。

先生成你自己的签名密钥（只需一次，妥善保管，丢了就没法给已装用户升级）：

```bash
keytool -genkeypair -v -keystore my.jks -alias phonerelay \
  -keyalg RSA -keysize 2048 -validity 10000
```

构建（在仓库根目录执行；版本号通过 aapt2 link 的 `--version-code` / `--version-name` 旗标设置，不在 AndroidManifest.xml 里）：

```bash
set -eu
BT="$ANDROID_HOME/build-tools/34.0.0"            # Build Tools 目录
ANDROID_JAR="$ANDROID_HOME/platforms/android-34/android.jar"
KOTLINC=/path/to/kotlinc/bin/kotlinc             # 换成你的 kotlinc 路径
STDLIB=/path/to/kotlinc/lib/kotlin-stdlib.jar
R8_JAR=/path/to/r8.jar
WORK="$(mktemp -d)"; mkdir -p "$WORK/gen" "$WORK/classes" "$WORK/dex"

# 1) 资源编译 + 链接（同时生成 R.java）
"$BT/aapt2" compile --dir android/res -o "$WORK/res.zip"
"$BT/aapt2" link -I "$ANDROID_JAR" --manifest android/AndroidManifest.xml \
  --min-sdk-version 30 --target-sdk-version 34 \
  --version-code 7 --version-name 1.6 \
  --java "$WORK/gen" -o "$WORK/base.apk" "$WORK/res.zip"

# 2) 编译 Kotlin 源码 + 生成的 R.java
"$KOTLINC" -cp "$ANDROID_JAR" -d "$WORK/classes" \
  android/src/com/zhangkai/phonerelay/*.kt \
  "$WORK/gen/com/zhangkai/phonerelay/R.java"
javac -cp "$ANDROID_JAR" -d "$WORK/classes" \
  "$WORK/gen/com/zhangkai/phonerelay/R.java"

# 3) 打 jar 并转 dex
(cd "$WORK/classes" && jar cf "$WORK/classes.jar" .)
java -cp "$R8_JAR" com.android.tools.r8.D8 --lib "$ANDROID_JAR" \
  --min-api 30 --output "$WORK/dex" "$WORK/classes.jar" "$STDLIB"

# 4) 组装、对齐、签名
cp "$WORK/base.apk" "$WORK/app-unsigned.apk"
cp "$WORK/dex/classes.dex" "$WORK/classes.dex"
(cd "$WORK" && zip -q app-unsigned.apk classes.dex)
"$BT/zipalign" -f -p 4 "$WORK/app-unsigned.apk" "$WORK/app-aligned.apk"
"$BT/apksigner" sign --ks my.jks --ks-key-alias phonerelay \
  --out "$WORK/phone-relay.apk" "$WORK/app-aligned.apk"

# 5) 验签
"$BT/apksigner" verify --print-certs "$WORK/phone-relay.apk"
```

把 `$WORK/phone-relay.apk` 传到手机安装即可。

### 开无障碍 + 填配置（两种方式都要做）

1. **开无障碍服务**：打开 App → 点「打开无障碍设置」直达系统无障碍页 → 找到「已安装的服务 / 已下载的应用」→ **Muse Phone Relay** → 打开开关并确认授权弹窗。不同品牌路径略有差异（小米一般在：设置 → 更多设置 → 无障碍 → 已安装的服务）。无障碍没开时，App 主界面状态卡会显示「无障碍未连接」，读屏/点击/截图都做不了。
2. **填配置**：在 App 主界面填两项后点「启动服务」：
   - 「中继服务器地址」：`https://phone-relay.<你的子域>.workers.dev`（必须是 HTTPS；只有中继跑在本机回环地址时才允许 HTTP，这是 App 的硬校验）。
   - 「手机端令牌」：`<你的 PHONE_TOKEN>`（别和 AGENT_TOKEN 填反，两端 token 不通用）。
   配置存在 App 私有存储里。启动后看状态卡确认连接情况。通知的「停止」可关闭中继。
   可选：点「悬浮窗权限」，在系统列表中允许 Muse Phone Relay 显示在其他应用上层，返回后点「显示悬浮球」。HyperOS 还可在应用详情检查悬浮窗权限。拒绝授权不影响主界面启停。
3. **防后台冻结（小米/MIUI 尤其重要）**：给本 App 开「自启动」、省电策略设为「无限制」，并在最近任务里把它锁定。后台被冻结是手机「失联」最常见的原因。

## 第 4 步：控制端发命令

在你的电脑上（仓库根目录）：

```bash
export PHONE_RELAY_SERVER='https://phone-relay.<你的子域>.workers.dev'
export PHONE_RELAY_TOKEN='<你的 AGENT_TOKEN>'
python3 client/phone_ctl.py ping        # 返回 {"pong": true} 即全链路通
python3 client/phone_ctl.py size        # 屏幕尺寸（像素）
python3 client/phone_ctl.py tree        # 当前界面树 JSON
python3 client/phone_ctl.py shot        # 截图存到 shot.jpg
python3 client/phone_ctl.py tap 540 1200
python3 client/phone_ctl.py swipe 540 1600 540 600 300
python3 client/phone_ctl.py input '要输入的文字'
python3 client/phone_ctl.py key home    # back / home / recents / notifications
python3 client/phone_ctl.py open com.example.app   # 按包名打开应用
```

多步操作可以用 `batch` 打包成一次往返，步骤写在一个 JSON 文件里：

```json
{"stepDelayMs": 600, "steps": [
  {"command": "open", "package": "com.example.app"},
  {"command": "tap", "x": 540, "y": 300},
  {"command": "input", "text": "搜索关键词"},
  {"command": "key", "name": "back"}
]}
```

```bash
python3 client/phone_ctl.py batch steps.json
```

也可以不用环境变量，改用 `--server` / `--token` 参数。坐标是屏幕物理像素，先用 `size` 和 `shot` 对齐再点。

## 常见问题

**`ping` 超时 / 一直 pending**
手机端没在轮询。依次查：App 里服务是否已启动（前台通知在不在）、手机网络是否正常、无障碍是否还开着、后台是否被系统冻结（见第 3 步的防冻结设置）。

**返回 401**
token 不对：控制端要用 AGENT_TOKEN、手机里要填 PHONE_TOKEN；或者 Worker secret 没注入成功（用 `npx wrangler secret list` 在 `workers/` 目录里查）。

**`open` 打开应用没反应**
部分厂商（小米/MIUI 为代表）会拦截「后台应用拉起其他应用」，App 在后台待久了之后 `open_app` 可能静默失败。 workaround：先让目标应用出现在最近任务里、或手动点开一次目标应用，之后再用命令操作它。

**截图失败或截到黑屏**
带 `FLAG_SECURE` 的页面（银行类、视频 DRM、密码输入页）系统禁止截图，这是安卓的硬限制，绕不过。普通页面偶发截图回调卡死时，App 内部有 10 秒超时并换方式重试，不会把服务堵死；持续失败先确认无障碍服务还活着。

**某些应用里命令被拒绝**
App 内置了敏感应用黑名单（支付、银行、密码管理器、系统安装器等类别）：在这些应用界面上会拒绝执行点击/滑动/输入。这是故意的安全设计，不是故障。

**输入文字后内容不对**
输入优先走无障碍 `setText`；目标控件不支持时回退到剪贴板粘贴，App 会在粘贴前后备份并恢复原剪贴板内容，但个别应用仍可能表现异常，重要输入后用 `tree` 或 `shot` 核对一眼。

**命令发出去了但手机像是没动**
命令在中继里只保留 60 秒，手机离线时命令会过期丢弃；结果没取到也不等于动作没发生。重发命令前，先用 `tree`/`shot` 看一眼手机当前状态，避免重复执行。

## 安全清单

- 两个 token 分开生成、分开保管；控制端只接触 AGENT_TOKEN，手机只填 PHONE_TOKEN。
- 中继只走 HTTPS；不要把 secret 写进 `wrangler.toml`、源码或任何会进 git 的文件。
- 自己打的签名密钥（keystore）不要提交到仓库——本仓库的 `.gitignore` 已排除 `keystore/` 和 `deploy/`，fork 后请保留这两条。
- 这个执行器权限很大（能看屏幕、能点能输入）。只在你自己的手机、你自己的中继上用；token 泄露等于把手机操作权交出去，怀疑泄露就立刻重新生成并换掉两端 secret 与配置。
