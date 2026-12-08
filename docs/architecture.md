# 整体架构与代码入口

本仓库提供 Android 远控服务，包括设备状态与能力查询、截图与控件观察、
输入操作、部署工具和 Web 控制页面。外部客户端选择操作步骤，
HTTP 服务将请求交由对应控制后端执行。

## 两种运行方式

```mermaid
flowchart TB
    Client["浏览器 / 外部 AI 客户端"] --> HTTP["ControlHttpServer"]
    Activity["MainActivity：授权引导"] --> Service["RemoteControlService"]
    Service --> HTTP
    Service --> Router["PhoneCaptureRouter"]
    Router --> AccessShot["AccessibilityScreenshotController：按需截图"]
    Router --> Projection["ScreenCaptureController：MediaProjection"]
    ADB["已授权 ADB：tools/tv_shell.py"] --> Agent["ShellAgent：app_process"]
    Agent --> HTTP
    Agent --> Automation["UiAutomation"]
    HTTP --> Interface["ControlBackend"]
    Interface --> Accessibility["AccessibilityBridge"]
    Interface --> Shell["ShellControlBackend"]
    Accessibility --> A11yService["ControlAccessibilityService"]
    Shell --> Automation
    AccessShot --> Frames["FrameStore"]
    Projection --> Frames
    Automation --> Frames
    Frames --> HTTP
```

图中普通 App 和 ShellAgent 是两种可选运行路径，各自创建 HTTP 服务；
它们通常使用同一端口，部署脚本会停止可选的普通 App 以释放端口。

### 普通 App

`MainActivity` 检测手机 / TV 类型、展示授权引导，并启动前台 `RemoteControlService`。
服务建立 HTTP 接口。手机模式在 Android 11+ 无障碍连接后可通过 `AccessibilityScreenshotController`
按请求截图；用户确认系统弹窗后才创建 `ScreenCaptureController`，作为 MediaProjection 路径。
`PhoneCaptureRouter` 在 MediaProjection 有效时优先使用它，锁屏使其失效后
自动回退无障碍截图。普通 TV App 不使用这个手机回退路由，截图需要 MediaProjection 授权。
无障碍控制由 `ControlAccessibilityService` 连接 `AccessibilityBridge` 提供。
HTTP 服务、无障碍连接和 MediaProjection 授权是独立状态。无障碍按需截图不等于系统录屏，
但在 Android 11+ 可作为其安全回退。

打开 App 会启动服务，通知栏“停止”会结束服务及捕获。手机重启后仍需打开 App，
无障碍按需截图随服务连接恢复；MediaProjection 会话需重新确认系统授权。
电池优化豁免用于解除 Android 标准省电限制，厂商后台权限需另行设置。

手机可选 `DeviceCertificates` 在服务存活期间通过受保护 HTTPS info/sync 接入 camera-hub，
从系统稳定 IPv6 信息确定 IID，本机生成并保存 EC 私钥和 CSR，只领取证书链。
已有有效链先恢复，网络/配置变化触发同步，后台低频检查续期。配置失败不阻止 HTTP。
`ControlHttpsServer` 监听 9443 并委托同一个 HTTP 路由对象，动作缓存、instanceId、
控制后端和 FrameStore 都不重复创建；新接受连接使用当前 SSLContext。
服务停止同时结束 HTTPS 监听，TV/独立 Shell 不挂接该客户端。

HTTPS Web 的动作使用独立 `/api/v1/control` WSS；视频仍在 `/api/v1/screen/video`。
两者共用证书和监听，控制连接不依赖录屏。HTTP 与 WSS 复用动作解析、校验和结果缓存，
WSS 在入队时预留 requestId，防止跨通道重试让尚未执行的动作提前执行。
`ControlCommandQueue` 限制待处理消息为 64，替代的普通移动仍保留回执；
触点变化、明确边界和其他动作保持顺序。独立 worker 等待 Android 完成并写回执，
读消息线程不等待手势。断线中断 worker，取消待执行请求，释放本连接成功按下的拖动。
配置入口位于原生首页可选增强，公共状态仅有 `https.enabled/active/port/state`。
证书 Token 只鉴权到 Hub，不改变控制接口的无鉴权状态。

### 安卓电视 ShellAgent

此路径适用于 Android 5.1 / API 22+ 的电视或电视盒子，需要开启并授权 ADB。
`tools/tv_shell.py` 将 APK 暂存到 `/data/local/tmp/phone-control-shell.apk`，
通过 `CLASSPATH` 与 `app_process` 启动 `shell.ShellAgent`。
它使用系统 Context、UiAutomation、`ShellControlBackend` 与独立截图线程。
代码、网页和文档从暂存 APK 加载，默认无需安装普通远控 App。

ShellAgent 在电视上独立运行，电脑可在启动完成后断开；重启会结束此进程。
电视重启后需要由已授权的 ADB 设备再次启动 ShellAgent。
此路径依赖 Android 内部接口，厂商固件差异需要实机验证。

## 手机端 ADB 拉起

0.1.40 在同一 APK 的手机端增加了可选电视管理模块，0.1.41 增加用户主动启用的后台守护。
用户从首页进入
“配置并拉起安卓电视”，填写电视地址和 ADB 连接端口后，可以测试连接，
或传输当前手机安装的 APK 并启动电视 ShellAgent。该功能不需要手机 Root，
也不依赖手机自身的无障碍或录屏授权。

```mermaid
flowchart LR
    UI["手机 TvSetupActivity"] --> Manager["TvSetupManager"]
    Manager -->|"传统 TCP ADB + RSA"| ADB["电视 adbd"]
    ADB -->|"传输 APK + app_process"| TV["安卓电视 ShellAgent"]
    Manager -->|"HTTP 状态检查"| TV
    Guardian["可选后台守护"] --> Manager
    Client["浏览器 / AI 客户端"] -->|"HTTP 观察与控制"| TV
```

`tv/AdbIdentity.kt` 生成 RSA-2048 ADB 身份；私钥只保存在手机
`noBackupFilesDir`，已有电脑授权不能代替该手机授权，清除数据或卸载后需要重新确认。
`tv/AdbClient.kt` 实现有界的 ADB 握手、Shell 与 SYNC push/pull。
`tv/TvShellDeployer.kt` 复用 `tools/tv_shell.py` 的保护顺序：检查 `/data` 可写、比对 APK、
临时传输并校验、等待旧的本项目进程退出、原子替换、以 `app_process` 启动，
最后确认 `controlBackend:"adb_shell"` 和 `controlConnected:true`。
APK 相同且服务健康时不重启；完成、失败或取消后释放 ADB 连接，
兼容只允许单客户端的旧电视。
任务总时限为 3 分钟，界面旋转不终止任务；停止手机前台控制服务会取消进行中的部署。
取消只能阻止后续步骤，已经发送到电视的单个命令可能已经生效。

ADB 连接、APK 部署和后台检测应作为独立模块，普通控制后端仍只负责设备本机的操作。
管理入口只在手机本地界面提供固定测试和部署操作，不通过未鉴权 HTTP 接口开放任意 ADB Shell。
当前只覆盖传统 TCP ADB；配对码式无线调试所需的配对和 TLS 尚未实现。

后台守护默认关闭，并复用手机 `RemoteControlService` 前台服务生命周期。
健康时每 60 秒查询 `/api/v1/status`；首次失败 30 秒后复核，连续两次失败才进入恢复，
ADB 失败按 30/60/120/240 秒退避。手动部署与守护恢复共用串行执行器和取消通道，
不会并发修改电视。守护只检查 `adb_shell` 控制后端连接，不根据截图暂不可用、
停止更新或 DRM 黑屏重启。完成恢复后释放 ADB，兼容旧电视单客户端限制。

手机控制服务停止时取消调度及正在执行的自动恢复；重新打开 App 后按保存的开关恢复。
当前未配置手机开机广播，手机重启后仍需打开 App，并依赖厂商允许前台服务后台运行。
电视重启后仍需开放网络 ADB；守护不能给断电电视上电。

## 阅读代码的顺序

| 入口 | 主要职责 |
| --- | --- |
| `DeviceProfile.kt` | 根据系统 TV 模式及设备特征识别手机 / 电视 |
| `DeviceAddresses.kt` | 枚举网络接口、筛选局域网 IPv4 / 全局 IPv6，并生成控制 URL |
| `MainActivity.kt`、`RemoteControlService.kt` | 授权引导、前台服务、捕获生命周期 |
| `shell/ShellAgent.kt` | ADB shell 入口、UiAutomation、独立截图与退出清理 |
| `tv/AdbIdentity.kt`、`AdbClient.kt` | 手机端 ADB RSA 身份、协议、Shell 与文件传输 |
| `tv/TvShellDeployer.kt`、`TvSetupManager.kt` | 受保护的电视部署、守护调度、状态、取消和超时 |
| `tv/TvGuardianPolicy.kt` | 连续失败确认、健康检查间隔和恢复退避策略 |
| `TvSetupActivity.kt` | 手机端电视地址、连接测试、手动拉起及守护开关 |
| `server/ControlHttpServer.kt` | 路由、JSON 契约、实时能力、帧引用、动作去重与等待 |
| `control/ControlBackend.kt` | 普通 App 与 Shell 后端共享的控制接口 |
| `control/AccessibilityBridge.kt`、`AccessibilityScreenshotApi30.kt` | 无障碍连接、动作排队与 Android 11+ 系统截图调用 |
| `control/ShellControlBackend.kt` | Shell 后端动作和原生输入 |
| `control/UiObservationController.kt`、`UiModels.kt` | 控件快照、条件匹配与页面等待 |
| `control/CoordinateMapper.kt`、`DragController.kt` | 截图坐标映射、持续按住及释放 |
| `control/UnlockController.kt` | 手机唤醒、解除无密码锁屏、确认桌面 |
| `capture/FrameStore.kt` | JPEG 缓存、帧引用、画面变化与采集健康状态 |
| `capture/AccessibilityScreenshotController.kt`、`PhoneCaptureRouter.kt` | 无障碍按需截图、并发合并和手机截图后端回退 |
| `capture/PhoneCaptureDemand.kt`、`ShellCaptureScheduler.kt` | 手机与电视的请求驱动采集、并发请求合并 |
| `app/src/main/assets/web/` | Web 控制页面、实例切换及操作上下文管理 |

上表 Kotlin 路径相对于 `app/src/main/java/site/gwghome/aicontrol/`。

## 一次操作如何完成

1. 客户端读取 `/api/v1/guide` 和 `/api/v1/status`，确认设备及当前可用能力。
2. 通过控件或截图观察页面；坐标动作使用截图提供的 `frameId` 与坐标空间。
3. HTTP 层校验请求，并按 `requestId` 在当前服务实例内去重。
4. 对应 `ControlBackend` 在设备上排队执行，HTTP 层等待结果或返回已提交状态。
5. 客户端重新观察页面、焦点或截图，确认操作效果。

`202` 不证明页面发生预期变化。服务端等待超时会取消尚未开始的动作，
已经开始的动作可能留下效果；客户端网络超时或断连本身不代表服务端取消。
重试前应先观察，并根据结果决定是否使用同一 `requestId`。
重启后 `instanceId` 改变，客户端须丢弃旧帧与拖动上下文。

## 截图与节能

两种后端均把 JPEG 画面及元数据发布到 `FrameStore`，HTTP 层提供最新画面与帧引用。
旋转、尺寸变化、结束捕获会使旧坐标上下文失效。
最新截图请求触发一帧采集；并发请求合并，配置间隔内复用刚生成的帧。
健康检查、状态、控件查询和普通动作不激活截图。

手机 MediaProjection 无截图请求且无视频订阅时解绑虚拟屏幕输出并保留授权；无障碍截图只按请求执行；
电视 Shell 截图线程无请求时阻塞等待，不再产生空闲心跳帧。
最新截图请求最多等待 3 秒新帧。验证采集健康时应主动请求并检查新画面是否产生，
不能仅凭 `projectionActive:true` 判定截图仍在更新。

手机 Web 的视频模式使用 H.264 + WSS + WebCodecs。一个 MediaProjection 会话只创建一次
VirtualDisplay，JPEG 模式连接 ImageReader，视频模式连接 EGL SurfaceTexture；
旋转通过 resize/setSurface 复用虚拟屏幕。视频期间 AI 截图从同一纹理按需读回，
不申请第二个 VirtualDisplay。最后一个订阅退出停止编码而保留录屏授权。
视频按每轮开始时间加 33 ms 调度，采集、绘制和按需 JPEG 的处理时间计入帧间隔。
MediaCodec 使用同一采集 Looper 的异步回调，编码完成后直接发布，不等下一轮绘制出队；
关闭编码器后忽略迟到回调，输出处理失败先释放当前 buffer，再走原有断开与截图恢复流程。
编码目标码率为 700 kbps。每连接保留最多 3 帧未确认数据，客户端绘制或丢弃后累计确认；
发送额度覆盖 TCP 缓冲和客户端解码，等待不占用采集线程。超过 250 ms 的待发帧清队列并等 IDR，
3 秒未确认（含写阻塞）断开；浏览器在解码和绘制前，以会话最佳到达偏移检查
额外传送 / 解码延迟的 250 ms 预算，不将其解释为绝对端到端延迟。
无新画面 1 秒后暂停坐标操作并释放触点；连接失败或无画面 4 秒时最多恢复 3 次，
间隔为 0.5 / 1 / 2 秒，稳定出画 5 秒后重置预算。连续失败才回退截图；
授权停止或解码不支持直接回退。手动截图、隐藏 / 离开和实例变化取消旧重连，
恢复不重放原有按下或移动。
视频版本与屏幕 epoch 分开：编码重启改变 generation，原始几何变化改变 screenEpoch。
视频不占用 JPEG 的帧引用缓存，坐标引用用已显示画面的 screenEpoch 与 instanceId；
服务器使用已保存的源尺寸映射，旧 epoch 被拒绝。原有 frameId 调用兼容。

精确字段与约束见 [OpenAPI](openapi.yaml)；
线程、缓存和电视恢复细节见 [电视服务详细架构](tv-service-architecture.md)。
