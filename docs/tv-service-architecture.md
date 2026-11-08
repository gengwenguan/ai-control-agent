# 电视控制服务：部署、运行架构与恢复

本文依据仓库 0.1.42 源码描述 Android 电视 ShellAgent，以及手机端的可选 ADB 部署与守护。
最低条件为 Android 5.1 / API 22；厂商内部接口和目标应用行为仍需实机验证。
首次部署见 [电视 Shell 部署](tv-shell-guide.md)，字段契约见 [OpenAPI](openapi.yaml)。
历史实机报告和运行采样已移到仓库外的私有归档，本文不依赖其他项目的代码或服务。

## 部署与调用关系

```mermaid
flowchart LR
    PC["电脑 tools/tv_shell.py"] -->|"已授权 ADB"| ADB["电视 adbd"]
    Phone["手机 TvSetupManager：手动部署 / 可选守护"] -->|"传统 TCP ADB + RSA"| ADB
    ADB -->|"暂存 APK + app_process"| Agent["电视 ShellAgent：shell UID 2000"]
    Phone -->|"HTTP 控制状态检查"| HTTP["ControlHttpServer :9080"]
    Client["浏览器 / AI 客户端"] -->|"直接观察与操作"| HTTP
    Agent --> HTTP
    HTTP --> Backend["ShellControlBackend"]
    HTTP --> Demand["ShellCaptureScheduler"]
    Backend --> System["UiAutomation / input / am"]
    Demand --> Capture["按请求截图与 JPEG 编码"]
    Capture --> Frames["FrameStore"]
    Frames --> HTTP
```

图中电视模块均在同一个 ShellAgent 进程中。手机只负责部署和故障恢复，日常截图与动作
直接访问电视 HTTP 服务；它不代理画面或执行 AI 推理。服务启动后电脑可以断开。

| 对象 | 身份或位置 | 作用 |
| --- | --- | --- |
| 暂存 APK | `/data/local/tmp/phone-control-shell.apk` | DEX 代码、Web 页面、指南和 OpenAPI 资源 |
| ShellAgent | `app_process`，通常为 UID 2000 | HTTP、截图、控件读取、输入和应用启动 |
| 可选普通 TV App | `site.gwghome.aicontrol`，应用 UID | 另一种无障碍控制与 MediaProjection 模式；ShellAgent 不依赖其安装记录 |
| `adbd` | 电视系统服务 | 允许已授权客户端部署、启动、停止及检查 ShellAgent |
| 临时 `input` / `am` 子进程 | Android 系统命令 | 发送按键或启动目标 Activity |

复制 APK 不会新增 PackageManager 安装记录，ShellAgent 也不是 Manifest 中声明的 Android
Service。其能力来自 ADB 启动时继承的 shell 身份及系统 UiAutomation；普通 App 无法通过
调用相同入口自行获得 shell 权限。当前默认 HTTP 监听地址为 `::`、端口 9080，
没有内置鉴权；访问边界见 [安全说明](../SECURITY.md)。

## 受保护的部署顺序

电脑脚本和手机部署器都先准备可用 APK，再停止旧进程：

1. 确认目标 ADB 可达、已授权，且 `/data` 可写。传统 TCP ADB 的常见端口为 5555，
   实际端口以设备为准；仅开启 USB 调试不代表局域网可连接。
2. 比对本地与电视 APK 的 SHA-256，相同则复用。不同则传输到同目录 `.apk.upload`，
   校验完成后才继续；旧系统没有 `sha256sum` 时拉回文件校验。
3. 依据 PID 文件及 `/proc/<pid>/cmdline` 确认旧进程属于本项目，停止并等待退出。
   不停止已复用该 PID 的其他进程；退出超时不替换旧 APK。
4. 在旧进程退出后原子替换已校验的新 APK，尝试停止可选普通 App 以释放 9080。
5. 忽略 HUP，断开标准输入，将输出写入日志，在后台执行入口并保存 PID：

   ```sh
   CLASSPATH=/data/local/tmp/phone-control-shell.apk \
     app_process /system/bin site.gwghome.aicontrol.shell.ShellAgent 60 200
   ```

6. 等待 `SHELL_AGENT_READY`。手机部署器还要求 HTTP 200 和可解析的项目状态：
   `service:"phone-control"`、`deviceType:"tv"`、`controlBackend:"adb_shell"`
   与 `controlConnected:true`。

只读、传输或校验失败不会提前停止旧服务。电脑脚本只在显式传入 `--install` 时安装
普通 App；重复 `start` 会重启本项目的旧进程。手机部署器在 APK 相同且控制健康时直接复用。
手机使用自身当前安装的 APK，任务总时限为 3 分钟；取消阻止后续步骤，但不能撤销
已经发送到电视的单个命令。手动部署与守护恢复串行执行，完成、失败或取消后释放 ADB。

| 电视文件 | 用途 |
| --- | --- |
| `phone-control-shell.apk` | 当前代码与资源 |
| `phone-control-shell.apk.upload` | 待校验和原子替换的临时文件 |
| `phone-control-shell.pid` | 定位及确认进程 |
| `phone-control-shell.log` | 启动及截图异常日志 |

以上文件均位于 `/data/local/tmp/`。APK 相同可减少重复写入，但 PID、日志、HTTP 临时
文件及系统缓存仍可能落盘；部署保护不能修复底层文件系统或闪存。

## 初始化与线程边界

`ShellAgent.main()` 检查 UID，准备 Main Looper，通过 `ActivityThread.systemMain()`
取得系统 Context。随后创建 `shell-ui-events` HandlerThread，连接 UiAutomation，
启用 view ID 和交互窗口读取，建立 FrameStore、ShellControlBackend 和 HTTP 服务。
静态资源由 `ZipFile` 从 `CLASSPATH` APK 的 `assets/` 加载，不查询普通 App 安装目录。
最后启动截图线程，打印就绪日志并进入主线程循环。

| 执行域 | 工作与等待关系 |
| --- | --- |
| NanoHTTPD 客户端线程 | 路由、校验、输出响应；等待动作 Future、UI 结果或请求的新帧 |
| 主线程 / Main Looper | 动作 FIFO、触摸插值、控件动作、文字确认、UI 观察、条件等待和拖动监测 |
| `shell-screen-capture` | 无请求时阻塞；被唤醒后截图、缩放、JPEG 编码并发布帧 |
| `shell-ui-events` | 接收 UiAutomation 事件，将 UI 变化通知投递到主线程 |
| 临时 `input` / `am` 子进程 | 主线程同步等待系统命令结果 |
| ART / Binder 运行时线程 | 系统回调与内存管理，不是额外部署的项目服务 |

动作队列使用 `ArrayDeque<Pending>` 与 `current`，一项完成后才推进下一项。
UI 读取和条件等待不进入动作 FIFO，但与动作共用 Main Looper，可以在手势的分步
回调之间读取页面。较长控件遍历或阻塞的系统子进程仍会延迟其他主线程工作。
截图线程独立，因此拖动或动作未完成时仍可响应截图请求。

退出钩子尝试关闭调度器、HTTP、APK 和控制后端，断开 UiAutomation 并退出事件线程。
强制杀进程或断电不保证钩子执行；进程退出后内存中的帧、动作去重结果和拖动状态均丢失。

## 完全按请求截图

```mermaid
sequenceDiagram
    participant Client as 浏览器 / AI
    participant HTTP as ControlHttpServer
    participant Demand as ShellCaptureScheduler
    participant Capture as 截图线程
    participant Store as FrameStore
    Note over Capture: 无请求时阻塞等待
    Client->>HTTP: GET /api/v1/screen/latest 或 latest.jpg
    HTTP->>Demand: requestFrame()
    alt 当前帧仍在配置复用间隔内
        Demand->>Store: 读取缓存
    else 需要新帧
        Demand->>Capture: 唤醒一次采集，并发请求共用等待
        Capture->>Store: 截图、缩放、JPEG 编码与发布
        Capture->>Demand: 通知采集完成
    end
    Demand-->>HTTP: 帧或无可用帧，最多等待 3 秒
    HTTP-->>Client: 元数据 / JPEG / 错误
    Note over Capture: 返回后继续等待下一次请求
```

两个最新画面端点均会请求帧。状态、健康检查、指南、控件读取、历史帧读取及普通
控制动作不会触发截图。`capture.mode:"on_demand"`、`effectiveFrameIntervalMs:0`
表示没有周期采集任务；空闲时不产生心跳帧。配置间隔内可以复用刚生成的帧，
并发请求合并等待一次采集，最多等待 3 秒；系统调用与网络耗时影响实际响应。

默认 JPEG 质量为 60，帧复用间隔为 200ms。质量允许 20–90，间隔可选
200/300/500/800/1000/1500/2000ms，通过 `/api/v1/config/capture` 查询或修改。
配置仅保存在当前进程，重启后重新使用启动参数。该间隔用于新帧复用和 Web 轮询，
不承诺固定帧率。浏览器打开时持续请求画面，关闭或切到后台后停止轮询。

截图链路为 `UiAutomation.takeScreenshot()` → Bitmap 等比缩放至宽度最多 720 →
JPEG → FrameStore → HTTP。原屏 1920×1080 时输出为 720×405；系统仍先取得
完整原屏 Bitmap，小 JPEG 不代表原始图形路径只处理小画面。
此链路不包含 H.264、WebRTC 或音频传输，Shell 模式不使用 MediaProjection。

手机截图也按请求执行：MediaProjection 会话有效时优先使用它，空闲时解绑输出
Surface 并保留授权；Android 11+ 手机可回退到无障碍截图。普通 TV App 不使用
手机回退路由，需要 MediaProjection 授权，详见 [整体架构](architecture.md)。

### 帧缓存与坐标上下文

- FrameStore 保留最近 6 张 JPEG，以及最近 128 条 `frameId` 坐标参考，按数量淘汰。
- 坐标参考包含原屏尺寸与 `screenEpoch`。尺寸、旋转、密度变化或捕获恢复会开始新的
  epoch 并清除旧帧和引用；同尺寸页面切换不一定改变 epoch。
- `latest.jpg` 返回 `ETag`、`X-Frame-Id`、`X-Screen-Epoch`、`X-Frame-Metadata`。
  客户端可带 `If-None-Match`；请求采集后若返回帧未改变则可收到 304。
- 每次服务启动生成新 `instanceId`，响应头含 `X-Control-Instance-Id`，
  ETag 和帧元数据也含实例标识，避免重启后相同编号误命中旧上下文。
- `/api/v1/frames/{frameId}.jpg` 只读取仍在 6 帧缓存中的图像，不触发新截图。
  图片被淘汰后坐标参考仍可能存在；这不保证原页面的按钮仍在原位置。

坐标使用原屏尺寸：`pixelX = normalizedX × (sourceWidth − 1)`，
Y 同理。浏览器将 JPEG 中的鼠标位置转换为 0～1 后映射到原屏，不能直接把
缩小图像的像素坐标传给原屏动作。

### 截图健康的含义

`capture.available` 表示是否可响应截图请求；兼容字段 `projectionActive` 在 Shell
模式不代表 MediaProjection。`frameAgeMs` 是最近帧发布后的单调时间，
没有请求时持续增加是正常现象。验证更新必须主动请求最新帧，并观察新画面或
`frameId/capturedAt`，不能只依据状态标志或空闲帧龄。

`lastSuccessAt` 保留最后成功时间；`lastError/lastErrorAt` 记录截图错误，下一帧成功后
清空当前错误。截图失败会清除当前帧和坐标引用，但控制后端仍可能提供 DPAD、
控件及 UI 读取。DRM 或安全窗口的黑屏与服务失联是不同状态，需结合标题、播放控件
和进度判断。连续截图异常的日志最多每 30 秒一条。

## 动作、页面观察与结果确认

统一执行链路是 HTTP 校验与 `requestId` 去重 → ShellControlBackend 入队 →
主线程执行 → 系统或目标应用 → Future 完成 → 客户端重新观察效果。

| 能力 | 执行方式 | 依赖 |
| --- | --- | --- |
| 点按、滑动、持续拖动 | UiAutomation 注入 MotionEvent；滑动按约 16ms 插值 | 目标应用处理触摸，有效截图坐标参考 |
| 方向与确认 | `input keyevent` 注入原生 DPAD | 目标应用处理遥控器焦点导航 |
| HOME / BACK / RECENTS | `input keyevent` | 固件与当前应用的系统导航行为 |
| 控件点击、聚焦、滚动 | NodeActionController 操作 UiAutomation 节点 | 目标应用暴露唯一且可操作的节点 |
| 文字输入 | 对聚焦的可编辑节点执行 `ACTION_SET_TEXT`，回读确认 | 输入框暴露节点并接受直接写入 |
| 应用启动 | AppCatalog 查入口，`am start -n` | 目标包有可启动 Activity |

系统输入被接受可返回 `202 submitted`，它不证明焦点、页面或播放状态已经变化。
文字写入会回读确认，但业务结果仍需后续观察。`controlConnected:true` 也不等价于
每次输入都成功分发或所有窗口都可读。

动作 `requestId` 在当前进程内去重，缓存最近 256 个结果；同编号跨动作接口共用缓存。
服务端等待超时会取消尚未开始的动作，并缓存超时结果，同编号不能在队列恢复后再次执行。
已开始的输入可能留下效果；客户端断连本身不表示服务端取消。同步系统命令若卡住，
HTTP 等待超时也不保证该子进程立即结束。

持续拖动使用 `dragId` 标识 DOWN → MOVE → UP 会话，每一阶段使用新的 `requestId`。
start/move 的坐标参考必须属于同一 epoch 和原屏尺寸，end 无需有效帧。
按住期间拒绝其他动作，截图、UI 和状态查询仍可用。30 秒空闲或 epoch 失效自动松开，
主线程每 500ms 检查；主线程被阻塞时监测也会延迟。详情见 [持续拖动](drag-guide.md)。

UI 观察按前台窗口读取节点，节点数量和深度受限，不能将截断树中的“未找到”视为
不存在。`/api/v1/ui/wait` 由无障碍事件和 200ms 补查触发，最多同时 16 个 waiter，
同次检查共用快照；等待命中只证明那个时刻条件成立。完整条件与错误见
[电视 AI 指南](tv-guide.md)。

## 电视重启与手机守护

电视端没有开机启动项或 watchdog。忽略 HUP 和后台运行解决电脑断开后的存活，
电视重启仍会结束 ShellAgent；暂存 APK 或 PID 文件存在不能证明服务已经恢复。
恢复入口为电脑脚本、手机手动部署，以及用户主动开启的手机后台守护。

| 状态 | 手机守护行为 |
| --- | --- |
| HTTP 200、项目 TV 状态、`adb_shell` 且 `controlConnected:true` | 60 秒后再次检查，不保持 ADB 连接 |
| 首次控制检查失败 | 30 秒后复核 |
| 连续两次控制检查失败 | 尝试已授权 ADB 部署及启动，验证控制状态 |
| 恢复失败 | 按 30/60/120/240 秒退避重试 |
| 截图不可用、空闲帧龄增加或 DRM 黑屏，控制仍健康 | 保留服务，不触发恢复 |
| 手机前台控制服务停止 | 取消守护调度与正在执行的部署 |

守护默认关闭，依附于手机 `RemoteControlService`，手动任务和自动恢复共用串行执行器。
恢复后释放 ADB，避免占用旧电视的单客户端连接。任务与网络耗时会增加实际间距，
上述时间不是开机完成或恢复速度的保证。

手机端 ADB 身份为 RSA-2048，私钥仅在 `noBackupFilesDir` 保存，不写入电视 APK。
清除手机数据或卸载后需重新授权；电脑的授权不能代替手机授权。内置客户端仅支持
传统 TCP ADB，不支持配对码式 TLS 无线调试。电视重启后须继续开放网络 ADB、
保留授权，手机也须保持联网并允许后台运行；手机重启后仍需打开 App。
守护不能给断电电视上电。普通 APK 的开机广播也无法自行取得 shell UID。

## 排查与验证

```sh
python3 tools/tv_shell.py status --device 192.168.1.7:5555
python3 tools/validate_tv_shell.py --base-url http://192.168.1.7:9080
```

地址是局域网示例，使用前替换为已授权测试设备。默认验证不切换当前页面，
但会主动请求截图；输入回归选项及其操作影响见 [电视 Shell 部署](tv-shell-guide.md#实机验证)。

| 现象 | 核对方式 |
| --- | --- |
| `/health` 正常但无法控制 | 读取 `controlBackend/controlConnected` 和具体能力，观察实际动作效果 |
| `accessibilityConnected:false` | Shell 模式是预期值，检查自己的 UiAutomation 控制连接 |
| 空闲时没有新 frameId | 请求最新截图；普通状态检查和动作不会激活截图 |
| 最新截图仍失败但控制在线 | 检查 `lastError`、日志与目标窗口，必要时手动拉起；不按空闲帧龄自动重启 |
| 方向键返回 202，焦点没变 | 观察控件焦点和画面，核对目标应用是否处理 DPAD |
| HOME 后服务响应但截图疑似停止 | 改变画面后主动拉取新帧，不能仅凭 `projectionActive:true` |
| ADB 连接失败 | 调试开关、实际端口、授权、电视是否启动完成及旧客户端是否占用 |
| `/data` 只读 | 停止部署，检查文件系统；反复安装或输入动作不能修复只读挂载 |
| 收到 `service_restarted` | 丢弃旧帧、节点和拖动上下文，重新读取状态与页面 |

已有实机覆盖海尔 API 22 电视的无安装 Shell 启动、控件与应用目录、原生 DPAD、
触摸与拖动、HOME 后服务存活及主动截图。最低 API 条件和 `textInput:true`
不代表所有固件或输入框都已通过验证；当前整理不构成手机到真实电视的守护恢复回归。

## 源码入口

Kotlin 路径相对于 `app/src/main/java/site/gwghome/aicontrol/`：

| 文件 | 责任 |
| --- | --- |
| [`tools/tv_shell.py`](../tools/tv_shell.py) | 电脑部署、停止、文件校验及就绪检查 |
| `shell/ShellAgent.kt` | 系统 Context、UiAutomation、HTTP、截图与退出清理 |
| `capture/ShellCaptureScheduler.kt`、`FrameStore.kt` | 请求唤醒、并发等待、帧缓存与坐标参考 |
| `control/ShellControlBackend.kt` | 动作 FIFO、原生输入与拖动 |
| `control/UiObservationController.kt` | UI 快照和条件等待 |
| `control/NodeActionController.kt`、`TextInputController.kt` | 控件动作与文字写入确认 |
| `server/ControlHttpServer.kt` | API、能力、去重、超时、实例和帧校验 |
| `tv/TvShellDeployer.kt`、`TvSetupManager.kt` | 手机部署、串行执行、生命周期与守护 |
| `tv/TvGuardianPolicy.kt` | 连续失败确认和退避 |
| `tv/AdbIdentity.kt`、`AdbClient.kt` | 手机 RSA 身份与传统 TCP ADB 协议 |
| [`web/app.js`](../app/src/main/assets/web/app.js) | 画面轮询、操作上下文与拖动事件合并 |
