# SMSPost

把 Android 手机收到的短信，以 JSON 形式 POST 到**你自己的** HTTP 接口。

没有云服务、没有第三方账号、没有推送通道中转 —— 手机直连你的服务器。

> Watch your SMS, anywhere you like.

📦 下载：[Releases](https://github.com/Ntoskrnl2333/SMSPost/releases)

适用场景：备用机收验证码、把快递/银行/登录通知汇总到自己的服务、没有 root 又想拿到短信内容的环境。
只处理传统 SMS（不处理 RCS / 彩信），服务端由你自己实现。

- 最低支持 Android 11（API 30），当前 `targetSdk 36`
- 界面中英双语，跟随系统语言
- 许可证：GPL-3.0

---

## 它做什么，不做什么

**做**：监听 `SMS_RECEIVED` → 落库排队 → 前台服务把 JSON POST 给你的接口 → 失败会自动重试 → 首页可视化投递日志。

**不做**：不是短信客户端（不替代默认短信应用），不读你已有的历史短信，不转发 RCS/彩信，不提供端到端加密 —— 数据安全取决于你自己的接口（建议 HTTPS）。

---

## 工作原理

```
SMS_RECEIVED（系统广播）
      │
      ▼
 SmsReceiver ── 解析 / 去重 / 入队（毫秒级） ──┐
      │                                        │
      │ 拉起服务 + 立即触发补发                  ▼
      │                               SQLite: sms_logs（queued=1）
      ▼                                        │
 ForwardingService（前台服务，持有 WakeLock）    │
      │  ① onStartCommand 时补发                 │
      │  ② 60 s 心跳里补发                       │
      └──────────────► SmsFlusher ──────────────┘
                            │
                            ├─ POST JSON ──► 你的接口（2xx 即出队）
                            └─ 失败：网络问题保留队列并退避重试
```

补发有三条触发路径，任意一条都能把队列排空：**短信入队时**、**服务 60 s 心跳**、**系统唤醒入口**（3 分钟心跳闹钟 / 15 分钟 JobScheduler / 30 分钟桌面小部件 / 开机 / 应用更新）。

> 2.2.1 的教训：补发曾经只挂在 `onStartCommand()` 上，而 `ensureServiceRunning()` 在服务存活时不会重启服务 —— 于是服务活着的时候新短信永远发不出去。改动队列逻辑时，**任何"入队"之后都必须显式触发一次投递**。

---

## 功能

- **短信转发**：JSON POST，可选 HTTP Basic Auth
- **可靠队列**：先落库再投递；断网/超时不会丢；服务端明确拒绝才计次放弃
- **投递日志**：首页展示最近 500 条，短信到达与投递完成后**自动刷新**，失败原因直接可见
- **保活组合**：CPU WakeLock + WiFiLock、原生 double-fork 守护进程、3 分钟心跳闹钟、15 分钟 JobScheduler 看门狗、30 分钟桌面小部件唤醒
- **保活自检卡片**：心跳时间、累计重启次数、电池优化、精确闹钟、机型，并提供跳转到厂商自启动管理页
- **通知栏**：常驻状态通知，可一键停止转发

---

## 快速开始

### 环境

| 项 | 版本 |
| --- | --- |
| JDK | 17+ |
| Android SDK | compileSdk 36 |
| Gradle | 9.2.1（用 wrapper，无需手动装） |
| AGP | 9.0.1 |
| NDK / CMake | CMake 3.22.1（`libkeep_alive.so` 需要 NDK） |

`local.properties` 由 Android Studio 自动生成，不要提交。

### 构建与安装

```bash
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Release（签名见下方「为什么 Release 用 debug 签名」）：

```bash
./gradlew :app:assembleRelease
adb install -r app/build/outputs/apk/release/app-release.apk
```

### 首次配置

1. 启动后授予 **短信** 与 **通知** 权限（必需）
2. 填写接口 URL，需要认证就打开 Basic 认证
3. 点「保存并重启服务」
4. 强烈建议：在保活卡片里打开 **电池优化豁免**、**精确闹钟**，并在系统设置里允许 **自启动**（国产 ROM 必做）
5. 想要更强的保活：把「SMSPost 状态」小部件加到桌面（系统每 30 分钟会唤醒进程）

「所有文件访问」是**可选**的：有权限时日志库写在 `/storage/emulated/0/smspost_log.db`，没有时自动回退到应用内部存储，转发功能不受影响。

---

## 接口约定

```
POST <你配置的 URL>
Content-Type: application/json; charset=utf-8
Authorization: Basic base64(user:pass)      # 仅当填写了用户名
```

```json
{
  "sender": "10690000",
  "content": "【示例】您的验证码是 123456",
  "timestamp": 1796054665132
}
```

`timestamp` 是短信自身的时间戳（毫秒，epoch），不是投递时间。

### 响应与重试语义

| 服务端响应 | 客户端行为 |
| --- | --- |
| `2xx` | 成功，出队 |
| `4xx`（除 408/429） | 失败，`attempts + 1`，累计 5 次后放弃 |
| `5xx` / `408` / `429` | 保留队列，退避后重试 |
| DNS / 连接失败 / 超时 | 保留队列，退避后重试（**不计次**，断网再久也不会被丢） |

网络类失败的退避是 30 s → 1 min → 2 min → … → 最多 16 min；恢复联网后下一次心跳就会继续发。

### 最小服务端示例

```python
from http.server import BaseHTTPRequestHandler, HTTPServer
import json

class Handler(BaseHTTPRequestHandler):
    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        print(body["timestamp"], body["sender"], body["content"])
        self.send_response(204)
        self.end_headers()

HTTPServer(("0.0.0.0", 8080), Handler).serve_forever()
```

手机里填 `http://<你电脑的局域网 IP>:8080/sms` 即可联调（同 Wi-Fi 下）。

---

## 代码地图

`app/src/main/java/cn/ntoskrnl2333/smspost/`

| 文件 | 职责 |
| --- | --- |
| `MainActivity` | 主界面（RecyclerView + header）、权限申请、配置读写、服务启停 |
| `MainAdapter` | 日志卡片渲染与状态配色（成功/失败/待发送） |
| `SmsReceiver` | 唯一入口：解析 PDU、去重、**入队**、拉起服务并触发投递 |
| `SmsFlusher` | 队列投递：批量排空、Basic Auth、失败分类、退避、通知界面刷新 |
| `ForwardingService` | 前台服务：通知、WakeLock/WiFiLock、60 s 心跳、原生守护初始化 |
| `KeepAliveManager` | 保活调度中心：心跳判定、闹钟、Job 排期、统一拉起入口 |
| `KeepAliveJobService` | JobScheduler（15 分钟看门狗 + 有网补发） |
| `BootReceiver` | 所有系统入口的统一收口（开机/解锁/改时间/应用更新/心跳闹钟） |
| `StatusWidgetProvider` | 桌面小部件：状态展示 + 30 分钟周期唤醒 |
| `LogDatabaseHelper` | SQLite：投递日志**与待发送队列同表**（`queued` / `attempts` 两列） |
| `ConfigManager` | SharedPreferences：接口 URL 与凭据 |
| `BatteryOptimizationHelper` | 电池优化白名单、精确闹钟页、各 ROM 自启动页跳转 |
| `cpp/keep_alive.cpp` | native 守护：`flock` 阻塞监听 + double-fork，主进程被杀后尝试拉起服务 |

资源：`res/layout/header_main.xml`（首页头部）、`res/xml/widget_status_info.xml`（小部件周期）。

---

## 关键设计

**为什么队列和日志同一张表？**
少一次跨表事务，`queued=1` 的就是待发，投递结果直接回写同一行，界面天然能看到"待发送 → 成功/失败"的状态迁移。上限 `MAX_ATTEMPTS = 5` 只对服务端明确拒绝生效。

**为什么 Release 用 debug 签名？**
`app/build.gradle.kts` 里 `release { signingConfig = signingConfigs.getByName("debug") }` 是为了让 GitHub Releases 的产物能用 `adb install -r` **覆盖安装**、保留数据。代价是任何人都能伪造升级包 —— 本项目面向侧载自用，不做应用商店分发。

⚠️ 你在自己机器上构建的 debug/release 包使用的是**你本机的** debug keystore，与官方 Release 签名不同，无法覆盖安装（需要先卸载，日志库在外部存储时会保留）。

**保活是"尽力而为"**
Android 各厂商的清理策略无法被应用绕过。本项目提供的是若干合法手段的组合（前台服务、闹钟、Job、小部件），最终仍取决于用户是否允许自启动/关闭电池优化。相关引导入口都在首页保活卡片里。

---

## 调试手册

### 日志

```bash
adb logcat -s SmsReceiver SmsPostFlusher SmsPostKeepAlive SmsPostJob SmsPostDb
```

### 国产 ROM 看不到 logcat？

HONOR / EMUI 的部分正式版固件会关闭 logd（`getprop persist.logd.final_release` 为 `1`），`adb logcat` 全空。此时用下面几个信号代替：

```bash
# 系统最近一次把 SMS_RECEIVED 投递给本应用是什么时候（能定位"广播没送达"）
adb shell appops get cn.ntoskrnl2333.smspost RECEIVE_SMS

# 与系统短信收件箱对比，确认手机到底收到没有
adb shell content query --uri content://sms --projection _id:address:date --sort "date DESC" | head -3
```

### 数据库在哪

```bash
# 有"所有文件访问"时
adb pull /storage/emulated/0/smspost_log.db
# 否则（需要 debug 包）
adb shell run-as cn.ntoskrnl2333.smspost ls databases
```

用本地 `sqlite3` 看队列状态：

```sql
SELECT _id, datetime(timestamp/1000,'unixepoch','localtime'), sender, status, queued, attempts
FROM sms_logs ORDER BY _id DESC LIMIT 10;
```

### 复现"队列卡住"

`SMS_RECEIVED` 是系统保护广播，**adb 无法伪造**：

```
SecurityException: Permission Denial: not allowed to send broadcast android.provider.Telephony.SMS_RECEIVED
```

只能用真短信测试（例如再触发一次登录验证码）。想单测投递链路，可以往库里插一行 `queued=1`，然后观察 60 s 内心跳是否把它发出去：

```bash
# 拉库 → 插一行 queued=1 → 推回去
adb pull /storage/emulated/0/smspost_log.db
sqlite3 smspost_log.db "INSERT INTO sms_logs(timestamp,sender,content,status,queued,attempts) \
  VALUES(strftime('%s','now')*1000,'TEST','probe','pending',1,0);"
adb push smspost_log.db /storage/emulated/0/smspost_log.db
```

然后**不要动 App**，等 60 s 心跳：行会从 `queued=1` 变成 `queued=0` 且状态为成功。

⚠️ App 运行时替换库文件，它已打开的句柄仍指向旧文件（界面可能显示旧数据）。插完数据后重启 App，或只靠心跳路径验证。

### 常见坑

- **日志"消失"**：外部库与内部库是两套数据。权限被系统收回后 App 会切到内部库，看起来像历史记录没了。检查 `Environment.isExternalStorageManager()`。
- **短信收不到**：先看上面的 `appops` 时间戳。若长期不更新，是系统没投递（自启动/后台管理被限制），不是 App 逻辑问题。
- **改完队列代码没生效**：确认三条触发路径（入队、心跳、系统唤醒）至少一条被改到。

---

## 发布流程

1. 改 `app/build.gradle.kts`：`versionCode` **单调递增**，`versionName` 按 `MAJOR.MINOR.PATCH`
2. 在 `CHANGELOG.md` 顶部加一条（格式参考已有条目）
3. 校验：`./gradlew :app:assembleRelease`，真机安装后按上面的「复现队列」走一遍
4. 提交并打 tag：

```bash
git tag -a v2.2.1 -m "SMSPost 2.2.1"
git push origin master --tags
```

5. 发 GitHub Release（附 `app-release.apk`）：

```bash
gh release create v2.2.1 app/build/outputs/apk/release/app-release.apk \
  --title "SMSPost v2.2.1" --notes-file release-notes.md
```

---

## 已知限制与待办

- 非默认短信应用在部分 ROM 上仍会被限制（如小米对非默认短信应用的额外管控），无法从代码层绕过
- 保活强依赖厂商白名单，做不到 100%
- 日志表只限制查询条数（500），没有定期清理，长期使用会缓慢增长 —— 可考虑按条数裁剪
- `READ_SMS` 权限已声明并申请，但当前代码并未读取系统收件箱；属于历史遗留，可评估移除
- `LogDatabaseHelper.addLog()` 已无调用方（队列接管后），可删除

---

## 贡献

- 提交信息用 Conventional Commits（`fix(...)` / `feat(...)`），正文用中文说明**现象 → 根因 → 改动**
- 新增界面文案要同时改 `res/values/strings.xml` 与 `res/values-zh-rCN/strings.xml`
- 动到队列/保活相关代码时，请在真机上验证「短信自动投递」与「进程被杀后自动恢复」两条路径
- 提交 PR 前先跑 `./gradlew :app:assembleDebug`
- 不要提交 `local.properties`、`build/`、`.gradle/`

Issue 请附上：机型 / ROM 版本 / App 版本 / 复现步骤；如果涉及投递失败，附上日志卡片里的失败文案。

---

## 许可证

[GPL-3.0](LICENSE)
