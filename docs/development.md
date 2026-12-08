# 开发、构建与验证

## 环境与版本

| 工具 / 依赖 | 当前工程配置 | 用途 |
| --- | --- | --- |
| JDK | 17 | 编译 Kotlin / Java，运行 Gradle |
| Android SDK | Platform 35 | `compileSdk` / `targetSdk` 35 |
| Android Gradle Plugin | 8.9.2 | Android 构建 |
| Kotlin | 2.1.20 | Android 源码与标准库 |
| Gradle Wrapper | 8.11.1 | 仓库内 `gradlew`，附发行包 SHA-256 |
| NanoHTTPD | 2.3.1 | 设备内 HTTP 服务 |
| NanoHTTPD WebSocket | 2.3.1 | 同源 WSS Upgrade、WebSocket 帧与关闭处理 |
| Bouncy Castle bcpkix / bcprov / bcutil | 1.79 | 手机本地 EC 私钥、PKCS#10 CSR；显式 Provider，不替换 Android 全局 Provider |
| JUnit | 4.13.2 | JVM 单元测试 |
| Python 3 | 按脚本使用；部署脚本仅需标准库 | 部署与集成验证 |
| Playwright Python + Chromium | 仅 Web 集成测试需要 | 本地浏览器验证 |

配置来源为根目录及 `app/` 下的 Gradle 文件、`gradle/wrapper/gradle-wrapper.properties`。
修改依赖时同步更新本表。调试构建使用本机 Android debug keystore；
对外分发的正式 APK 需要维护者自己的签名，签名文件与密码不要加入仓库。

## 配置 SDK 与 JDK

安装 SDK Platform 35、SDK Build Tools 和用于设备部署的 Platform Tools。
可在 Android Studio 的 SDK Manager 中配置。通过 `ANDROID_HOME` 指定 SDK，
或在项目根目录创建被 Git 忽略的 `local.properties`：

```properties
sdk.dir=/absolute/path/to/Android/sdk
```

macOS 上若 Homebrew 安装的 JDK 未被系统 `java` 自动发现，可按实际安装位置设置：

```sh
export JAVA_HOME="$(brew --prefix openjdk@17)/libexec/openjdk.jdk/Contents/Home"
export PATH="$JAVA_HOME/bin:$PATH"
export ANDROID_HOME="$HOME/Library/Android/sdk"
java -version
./gradlew --version
```

这些命令假定已经安装 `openjdk@17`；其他系统将 `JAVA_HOME` 指向自己的 JDK 17。
Windows 使用 `gradlew.bat`，并通过系统环境变量配置 JDK 和 SDK。

## 构建与本地检查

```sh
./gradlew :app:assembleDebug
./gradlew :app:testDebugUnitTest :app:lintDebug
python3 tools/check_docs.py
python3 tests/integration/tv_deploy.py
```

APK：`app/build/outputs/apk/debug/app-debug.apk`。
单元测试报告：`app/build/reports/tests/testDebugUnitTest/index.html`。
Lint 报告：`app/build/reports/lint-results-debug.html`。

`tv_deploy.py` 使用临时 fake adb 验证 APK 复用、校验、只读保护和部署顺序，
不会连接设备。它是已有部署 CLI 的集成检查，不需要真实 Android 环境。
`app/src/test/.../tv/` 还通过本地假 adbd 验证手机内置客户端的 RSA 授权、
Shell、SYNC push/pull、超时、取消和受保护的部署顺序。

`tools/check_docs.py` 仅使用 Python 标准库，检查根目录和 `docs/` 内 Markdown
正文的本地文件、HTML 图片和章节链接；在线 API 入口保留，不连接设备或检查外部网站。

初次 Gradle 构建需要下载依赖。`syncRuntimeGuides` 在构建前将 `docs/` 中的
`ai-guide.md`、`tv-guide.md`、`drag-guide.md` 和 `openapi.yaml` 同步到
`app/build/generated/assets/guides/`，再以原文件名打包到 APK assets。
架构、部署、开发文档和 README 截图只供仓库阅读。修改运行指南后需要重新构建并部署，
才能让设备在线指南更新；生成目录无需手工编辑。

首页网络地址发现与 URL 生成集中在 `DeviceAddresses.kt`，不依赖 Android UI；
已有 `LanAddressTest` 覆盖 IPv4 范围、IPv6 类型、URL 括号和接口 scope 处理。

证书增强在 `certificates/DeviceCertificates.kt`、`CertificateProtocol.kt`，
原生 UI 仅提供 Hub HTTPS origin、专用 Token 和子域名标签。ACCESS_NETWORK_STATE
是正常权限；稳定 IPv6 来自公开 LinkAddress 标记。9443 的 `ControlHttpsServer`
将请求交给现有 ControlHttpServer，证书更新只切换新连接的 SSLContext。
配置与私钥位于 App 私有 `files/device-certificates/`，不从公共 API 暴露。
Bouncy Castle 的重复 OSGi manifest 由 Gradle packaging 排除。

视频入口为 `GET /api/v1/screen/video` 的 WSS Upgrade。NanoWSD 的响应在连接关闭前
持续读帧，两个监听的连接处理器共用 `executeConnection`，不能在 101 后另起响应并关闭 socket。
`ScreenVideoEncoder` 在采集线程通过 EGL 复用同一 SurfaceTexture，输出 AVC 和按需 JPEG。
每轮以开始时间加 33 ms 安排下轮，避免处理耗时再叠加固定等待。
编码输出改用 configure 前注册的 `MediaCodec.Callback`；API 23+ 指定采集 Handler，
API 22 使用构造编码器时的采集 Looper。格式、输出和错误回调与 EGL 操作串行，
输出先在 finally 中释放 buffer，错误再交回采集控制器；不混用同步 dequeue。
接口与线程约定见 [Android MediaCodec](https://developer.android.com/reference/android/media/MediaCodec#setCallback(android.media.MediaCodec.Callback,%20android.os.Handler))。
播放声音入口为 `/api/v1/screen/audio`，Android 10+ 的 `PlaybackAudioEncoder`
在独立线程读取 AudioPlaybackCapture 的 PCM16，编码为 48 kHz 双声道 Opus。
音频独立于 VirtualDisplay 与 AVC；与视频共用已有录屏会话，不另建虚拟屏幕。
`AudioStream` 每订阅保留 3 包，`AudioWebSocket` 复用序号发送窗口限制未确认数据。
网页 `AudioDecoder` 解码后用 Web Audio 排程，累计 ACK 在播放排程或丢弃后发送。
解码输出按顺序关联输入序号，避免浏览器微秒时间戳取整导致 ACK 丢失。
音频错误关闭音频订阅，视频和控制保持各自生命周期。视频模式默认开启声音，
浏览器允许播放后才订阅采集；自动播放受限时点击“开启声音”。
最后一个订阅结束后释放 AudioRecord 和编码器。实机验证应使用允许系统捕获的外部播放应用，
确认真实 PCM 非静音、Opus 解码、静音/页面隐藏释放和慢客户端隔离；
仅收到包或连接成功不足以证明听到声音。
`VideoStream` 为每个订阅保留最多 3 个压缩帧；丢帧后等 IDR，网络写阻塞不进入采集线程。
Web 的 `VideoDecoder` 检测实际 SPS 配置，Canvas 只保留最新已解码帧。
TLS 输出合并 WebSocket 帧头写入，每帧显式刷新；视频连接启用 TCP_NODELAY，目标码率 700 kbps。
`VideoSendWindow` 限制每连接最多 3 帧未确认，客户端绘制或丢弃后发送累计 `ack:<sequence>`。
发送前用媒体时间戳丢弃超过 250 ms 的帧并等 IDR；3 秒未确认（含写阻塞）断开连接。
浏览器以 250 ms 解码等待时间和 30 个待解码块限制积压，允许正常突发到帧，
超过预算后重置并请求 IDR，绘制前同样检查等待时间；这不是网络或端到端延迟上限。
视频能力只说明录屏会话存在，首帧接入才验证编码/解码；设备验收仍需真实 HTTPS/WSS。

0.1.51 的 Web 在手机录屏、HTTPS 和浏览器解码可用时默认进入视频，
HTTP、TV 和不支持解码的浏览器继续用截图。模式偏好与当前模式分别保存：
手动选择记入浏览器，自动回退不覆盖偏好；本页自动接入仅尝试一次，
服务重启后按偏好重新判断，已有触点或布局操作期间暂不自动切换。
常态提示底色不透明度为 65%，异常为 80%，“松开全部”为 85%；
文字保持不透明，提示层保留触摸穿透。
MI6、可信 HTTPS、Chromium 的 6 秒默认视频检查测得约 29.9 FPS，
从页面导航开始到首帧可见约 1,135 ms，包含网页加载、状态查询与视频接入；
这是一轮环境测量，不与此前从手动切换开始计时的首帧值直接比较。
实机检查覆盖点击和拖动、模式刷新记忆、隐藏恢复、三轮模式切换、双观看者、
延迟确认恢复、过期绘制恢复、缺失确认断开及回退后不重复自动接入。
HTTP、缺失解码能力和浏览器存储不可用也通过浏览器检查；
本轮未重跑旋转专项或 Android 仪器用例。原始图片与记录保存在仓库外。

0.1.52 去掉常态提示底框，竖屏将拖动状态与“松开”移到顶部工具栏区域，
横屏放在右侧工具区，专注模式只在右下角保留无底框文字控件。
成功提示 2.5 秒后收起，视频回退提示 6 秒后收起，设置中仍保留回退原因；
断连、授权缺失和松开失败保持可见。异常底色降为 30%，文字使用阴影保持可读。
MI6、可信 HTTPS/WSS 与 Chromium 实测五种视口（390×844、320×568、360×800、
844×390、1440×900）的普通拖动控件均位于手机画面之外，点击区域至少 44 px，
实际按住与“松开”通过；专注模式释放、成功提示消失和回退原因保留也通过。
HTTP 11 项、WSS 13 项多指回归、11 项布局回归及手机 / TV 重启检查通过。
这次仅调整 Web 提示呈现，没有重新运行 Android 仪器用例或全量实机视频矩阵。

0.1.53 为可点击的“松开”和“显示控制”补回细描边、32% 底色与轻阴影，
悬停 / 聚焦时底色为 55%，按下时为 65%。状态文字保持无底框，
控件位置与至少 44 px 的点击区域沿用 0.1.52，不增加常驻提示卡片。
构建 / Lint、11 项布局回归通过；MI6 实测 390×844、320×568 和 844×390
的“松开”仍在画面外且可点击，专注模式的“显示控制”恢复正常，
其悬停和按下反馈也通过。原始截图与按钮样式记录保存在仓库外。

0.1.54 增加 `ScreenVideo` 断开原因与发送窗口诊断日志，未调整超时或恢复策略。
MI6 / Android 9、可信 HTTPS 与 Chromium 的自然观看复现约 123 秒后，
首个断开原因为 `ack_timeout`：已发送 3302、已确认 3299、待确认 3 帧，
最旧帧等待 1089 ms。浏览器末次收到 3300，并在约 12.5 ms 后调用确认发送；
服务端关闭时该确认尚未推进窗口。随后的 `socket is closed` 是主动关闭的结果。
当时手机亮屏、录屏授权有效、服务实例未变化，未记录采集或编码错误。
额外对照中，600 ms 浏览器停顿可恢复，1400 ms 停顿触发确认超时并回退截图。
这些证据确定了本次关闭路径，尚未把自然观看的确认延迟细分到网络与设备调度。
此前回归包含“确认缺失时按预期断开”，不能据此保证长期使用没有误断连。
原始客户端时序与设备日志保存在仓库外。

0.1.55 将确认宽限调整为 3 秒，保留 3 帧窗口与发送前 250 ms 过期丢弃。
Web 以会话最佳到达偏移对齐媒体和浏览器单调时钟，限制额外传送 / 解码等待；
迟到帧先确认丢弃，再请求新关键帧，恢复时不绘制积压数据。这不是绝对网络延迟测量。
无新画面 1 秒后废弃坐标引用并释放触点；无画面 4 秒或连接失败时，
按 0.5 / 1 / 2 秒间隔最多恢复 3 次，稳定出画 5 秒后重置预算。
手动截图、隐藏 / 离开和服务实例变化会取消旧重连；最终失败才退回截图。
录屏授权停止、协议或解码不支持直接回退。所有恢复复用独立控制通道的释放路径，
不会重放触点按下；手机 / TV 的其他动作契约保持原有约定。

0.1.55 已部署到 MI6 / Android 9，使用可信 HTTPS/WSS 与 Mac Chromium 实测。
6 秒视频检查约 29.9 FPS，从页面导航到首帧可见为 1,171 ms；
连续观看 5 分钟约 29.47 FPS，仅建立一条视频连接，零断连、零截图回退。
期间两次解码恢复未导致重连或回退，录屏、服务实例与亮屏状态保持不变。

| 浏览器主线程停顿 | 新建视频连接数 | 主线程恢复运行到首个新画面 |
| --- | --- | --- |
| 1,400 ms | 0 | 60.8 ms |
| 2,200 ms | 0 | 83.7 ms |
| 4,200 ms | 1 | 873.9 ms |

4,200 ms 停顿时，原生发送窗口在最旧未确认帧等待 3,067 ms 后关闭连接，
网页自动恢复视频，原有持触已释放，发送记录中没有重放 START。
两次较短停顿仍用原连接恢复，丢弃积压帧；手动截图成功取消待执行重连。
全程已绘制帧相对会话最佳到达偏移的额外延迟中位数 10.2 ms、P95 87.7 ms、
最大 240.4 ms；这些数值不包含该基准本身的固定采集 / 编码 / 网络延迟。

构建、Lint、全部 102 条 JVM 用例、8 项网页恢复、HTTP / WSS 多指、
11 项布局和手机 / TV 重启检查通过。实机视频矩阵覆盖点击、拖动、并行 JPEG、
双观看者、650 ms 迟确认、500 ms 迟绘制、持续缺失确认时重连 3 次后停止、
三轮模式切换、刷新偏好、模拟隐藏事件和主动断线恢复；9 项独立控制检查也通过。
安装包哈希、打包指南与网页资源、实际提供的 JS/CSS 均与本地版本一致；
结束时无测试视频订阅或残留触点，录屏与无障碍保持可用。
本轮未重跑 Android 仪器用例或视频旋转入口，未覆盖 Safari 与访问端手机浏览器；
5 分钟观察不代表任意网络或更长时间都不会断线。原始数据与日志保存在仓库外。

0.1.56 在手机息屏或锁屏时允许直接点按画面，复用现有 `actions/unlock`
唤醒并确认进入默认桌面，不依赖截图或视频首帧。判断依据为设备上报的
`interactive` / `keyguardLocked`，不分析画面颜色；亮屏解锁后的黑色画面保留正常触控。
该次按下不建立普通点击或拖动，抬手不重放；唤醒过程中阻止重复提交。
锁屏会废弃旧坐标引用并释放持触，安全锁仍需在手机上验证。

0.1.56 已部署到 MI6 / Android 9。可信 HTTPS/WSS 与 Chromium 实测通过
390×844 首次息屏进入视频、同页再次息屏、320×568 无截图及
844×390 HTTP 截图四种点按唤醒路径，均确认进入默认桌面且只发送一次 unlock，
没有 tap / drag；首次按住至解锁后再抬手也无误触。
视频两轮从点按到新画面恢复分别为 2,170 ms / 3,866 ms，
HTTP 截图为 3,475 ms；无截图用例在继续阻断画面时完成唤醒，恢复请求后截图正常。
APK 升级后 MIUI 重置了“锁屏显示”权限，已恢复并核对无障碍与录屏授权。

构建 / Lint、15 项布局与点按唤醒夹具、8 项视频恢复检查通过。
实机视频矩阵及 9 项独立控制回归通过，6 秒视频约 29.9 FPS，
从导航到首帧可见为 1,083 ms；安装包哈希、打包指南和网页资源与本地一致，
结束时无测试订阅或残留触点。安全锁、亮屏黑色画面、未知状态、能力缺失与 TV
使用浏览器夹具验证，本轮未实测安全密码锁或 Safari / 访问端手机浏览器，
未重跑 JVM / Android 仪器用例、旋转专项或 5 分钟长测。原始截图与报告保存在仓库外。

0.1.57 增加画面左上角的半透明实时指标，专注模式保留，点击穿透到画面。
近 3 秒统计本应用采样 / 开始处理画面到浏览器绘制的延时中位数、
实际绘制 FPS 与接收媒体码率，每 500 ms 更新。码率包含收到后丢弃的帧，
排除协议头、控制消息及 TLS 开销；断连、切换、隐藏和重启会清除旧统计。
JPEG 无新帧 3 秒、视频无新帧 1 秒后不继续显示旧延时。

`GET /api/v1/status` 增加可选 `clock.receiveTimeUs` / `sendTimeUs`，
用 `System.nanoTime()/1000` 包住状态构造。浏览器复用原有 2 秒状态轮询，
扣除服务处理时间，以近 30 秒内最多 16 个样本中的最小往返误差校准。
JPEG 增加可选 `sampledAtMonotonicUs`，视频沿用同源 `timestampUs`；
原有视频丢旧帧的最佳到达偏移独立使用，恢复和触点逻辑保持原契约。
未知时间戳或未校准时端到端显示“—”，校准误差与局部耗时在状态面板可见。
采样起点是本应用图像处理 / 纹理采样，或无障碍截图请求之前；
不包含源屏幕合成前的等待、输入动作等待或物理显示扫描，网络不对称会限制精度。
独立 TV Shell 不提供这些时钟字段，网页兼容并显示未知延时。

`tests/integration/web_live_metrics.py` 的 7 项浏览器夹具检查覆盖
120 ms 服务处理扣除、固定媒体延迟增加 100 ms、JPEG 采样与请求耗时差异、
媒体字节计量、丢弃帧不计 FPS、304 / 断连 / 隐藏 / 重启清零、
时钟和采样字段缺失，以及窄屏、横屏、专注模式与指标区域触摸穿透。
运行入口为 `python3 tests/integration/web_live_metrics.py`，仅连接本地夹具；
实机截图、测量原始数据和辅助脚本保存在仓库外。

0.1.57 最终包已部署到 MI6 / Android 9，可信 HTTPS/WSS 与 Mac Chromium 实测。
视频指标采样约 40–46 ms、29.6 FPS、235–297 kbps，时钟校准误差约 ±14–17 ms。
注入 100 ms 媒体交付延迟后显示约 194–196 ms；累计 ACK 同时延迟，
发送窗口等待和恢复会增加额外排队，增量不必恰好等于注入值。
与独立记录的采样时间戳、绘制时刻和状态时钟校准对照，各次采样差异小于 5 ms。
撤掉延迟后约 42 ms；JPEG 延时采样约 142–159 ms。
390×844、320×568、844×390 和专注模式的浮层均完整可见；
点击浮层可以发送正常 tap，息屏时点击同一区域仅执行一次 unlock，
没有误发普通触控，唤醒后截图与视频指标恢复。

构建 / Lint、7 项指标、15 项布局与唤醒、8 项视频恢复、HTTP / WSS 多指及
手机 / TV 重启夹具通过。最终包实机视频矩阵与 9 项独立控制检查通过，
6 秒连续绘制约 29.9 FPS，导航到首帧可见 1,049 ms。
安装包哈希、打包指南与网页资源、实际提供的 JS/CSS 与本地一致；
结束时无测试视频订阅或残留触点，录屏和无障碍保持可用。
本轮没有重跑 JVM / Android 仪器用例、旋转专项和 5 分钟长测，
没有实测 Android 11+ 无障碍截图、Safari 或访问端手机浏览器。

0.1.58 将校时优先切换到已有控制 WSS。`ready.clockSync:true` 宣告能力，
客户端串行发送 4 次 `clock:<id>`，随后复用 2 秒心跳，最多一个校时请求在途；
有动作待回执或发送缓冲时跳过。单个控制工作线程回复 `type:clock`、
`id`、`instanceId` 及微秒单调时钟 `receiveTimeUs` / `sendTimeUs`，
服务端接收到发送之间的处理与排队时间从往返耗时中扣除。
校时不进入动作校验、缓存或拖动归属，但复用原有 64 项队列并形成移动合并边界。
浏览器在 WSS 样本有效时优先使用，每种来源各保留近 30 秒内最多 16 次样本，
取最小往返误差。旧服务、明文 HTTP 或控制断开时回退状态校时；
HTTP 缺少字段不清除有效 WSS 校准。超时取消当前探测，迟回执忽略，
隐藏 / 断开取消校时计时器；校准区间明显跳变时清除旧校准与延时。
“更多 → 状态”显示 WSS / HTTP 来源和约 ± 误差。

ImageReader 截图在取得图像后立即记录 `sampledAtMonotonicUs`，
与待编码图像一起替换 / 释放，包含等待编码的时间。视频及视频快照时间点沿用原实现。
Android 11+ 无障碍截图在回调最早处把 `ScreenshotResult.timestamp`
的 `uptimeMillis` 转为同源微秒单调时钟；范围必须位于请求到回调之间，
异常时回退控制器原有请求前时间。未使用时钟域依赖来源的 `Image.timestamp`。
本指标仍不覆盖输入到反馈或物理屏幕显示；校时精度受传输不对称限制。

`tests/integration/web_live_metrics.py` 增加 6 项 WSS 校时浏览器检查，
覆盖串行短采样、处理时间扣除、心跳续采、HTTP 字段缺失、时钟跳变、
隐藏 / 迟回执 / 断开回退与忙碌拖动。模拟时钟与模拟媒体使用同一已知时钟域，
动作仍经真实 TLS 夹具；这些夹具不替代 Android 控制队列和截图路径实测。

0.1.58 已部署到 MI6 / Android 9，在同一可信 HTTPS 入口和 Mac Chromium 下，
用浏览器只隐藏 `ready.clockSync` 的方式对比 HTTP 与 WSS 校时：
最小往返校准误差由约 ±18.0 ms 收窄至 ±2.14 ms，
WSS 样本误差中位数约 ±3.03 ms，首次校准在页面启动后约 355 ms 得到。
两组视频读数中位数为 48 / 38 ms、28.6 / 28.9 FPS。
读数改变包括偏移校准修正与运行波动，不能解释为传输路径加速 10 ms。
在真实 Android 拖动后插入校时，往返 506 ms 中的服务排队 / 处理为 500.051 ms，
扣除后剩余误差约 ±2.97 ms，且动作回执先于校时回执，拖动正常结束。

新包 JPEG 延时中位数约 159 ms；状态帧龄与单调时钟对照，
采样到发布约 66–97 ms，包含图像取得后的等待及编码，属于软件时序估计。
视频交付增加 100 ms 后显示约 197 ms，撤掉延迟后恢复；
与独立绘制时刻 / 媒体时间戳 / 校准记录对照，采样最大差异约 4.7 ms。
这证明软件统计相符，不代表物理端到端测量误差小于 5 ms。
息屏后点按指标区域只执行一次唤醒，校时、截图和视频均恢复。
13 项指标 / 校时、15 项布局与唤醒、8 项视频恢复、HTTP 11 项 / WSS 13 项多指、
手机 / TV 重启夹具，以及构建 / Lint 和文档链接 / OpenAPI YAML 检查通过。
本轮未运行 JVM / Android 仪器用例，Android 11+ 无障碍截图时间转换
仅完成构建与静态核对，该路径未实机验证；
未执行全仓 E2E、Safari、访问端手机浏览器、旋转专项或 5 分钟长测。
原始截图、APK、量化记录与本轮相对改前快照的 diff 均保存在仓库外。

最终包的实机视频矩阵和 9 项独立控制检查全部通过，
6 秒连续绘制约 30.0 FPS，导航到首帧可见 1,101 ms。
安装版本为 0.1.58 / code 59，设备 APK 哈希与本地一致，
打包运行指南和网页资源、实际提供的 JS / CSS 均与源码一致；
结束时无测试视频订阅或残留触点，录屏、无障碍和 MIUI 权限保持可用。

`ControlWebSocket` 为 HTTPS Web 提供独立动作通道，使用同一监听与证书，不依赖视频。
`ControlCommandQueue` 合并相邻、未执行、同一几何与触点集合的普通移动，并保留每个请求的回执；
按下、松开、触点变化和 `boundary:true` 不合并。HTTP/WSS 共用参数解析和 256 个结果缓存。
入队时预留 requestId，队列上限 64 包含被替代请求。控制 worker 单独等待手势和写回执，
断线取消排队动作并清理本连接触点；Web 普通移动使用 32 ms，触点变化等待确认。
手机无障碍后端的最终 END 段为 20 ms，START 和中途先移除后新增触点用 16 ms；
END 不移动坐标，网页仍保留抬起前的最终 MOVE，正在执行的段不提前打断。
Android 8–9 的普通 swipe 使用 16 ms 续接段，按实际已耗时推进到请求终点，
避免系统固定 100 ms 采样清空速度历史；其他系统仍使用整段手势。
同系统上不增减触点的 32–64 ms MOVE 分成两段，中间点按各段时长比例计算并取整。
末段固定 28 ms，避开系统 20 ms 以内的位置外推，并保留 40 ms 以内的速度历史；
中间点等于起点或终点时不拆分。
对应源码为 Android 9 的 [AccessibilityService 手势采样](https://android.googlesource.com/platform/frameworks/base/+/android-9.0.0_r1/core/java/android/accessibilityservice/AccessibilityService.java)、
[InputTransport 位置外推](https://android.googlesource.com/platform/frameworks/native/+/android-9.0.0_r1/libs/input/InputTransport.cpp)
和 [VelocityTracker 速度历史](https://android.googlesource.com/platform/frameworks/native/+/android-9.0.0_r1/libs/input/VelocityTracker.cpp)。

0.1.50 在 MI6、Android 9 / MIUI 11、可信 HTTPS/WSS 与移动视口 Chromium 上验证。
普通滑动和持续拖动分别测试左右方向、15% / 25% / 40% / 55% 屏宽，
每种组合重复两次，32 次应用翻页全部成功，16 次 ADB 对照也全部成功。
修改前同机向左滑动 25% / 40% 屏宽时，两种模式均为 0/2，55% 屏宽均为 2/2。
临时 Activity 使用真实 MotionEvent 与系统 VelocityTracker 测得：

| 指标 | 修改前 | 0.1.50 |
| --- | --- | --- |
| 普通滑动 270 px / 200 ms 的 MOVE 间隔中位数 | 100 ms | 18.5 ms |
| 同次普通滑动的抬起速度绝对值 | 0 px/s | 1,280 px/s |
| 同次普通滑动的实际手势时长 | 200 ms | 202 ms |
| 持续拖动各次 MOVE 间隔中位数范围 | 72–75 ms | 24–31 ms |

同轮 ADB 的 270 px / 200 ms 对照抬起速度为约 1,350 px/s。
HTTP/WSS 的双指、五指还验证了终点误差不超过 1 个物理像素、保持按住无额外事件、
换指与重排保留触点身份、二维移动及最终释放。MIUI 已启用的三指截图手势会拦截三指操作，
本轮未修改该系统设置，也不将浏览器三指替身用例算作三指实机通过。
这些结果验证本机的翻页与坐标行为；重复次数有限，不代表其他设备或输入到画面的延迟保证。
临时 Activity、APK 和原始记录均保存在仓库外，验收后卸载测试 Activity。

`ControlCommandQueueTest.kt` 的 8 个新增 JVM 用例覆盖移动合并、触点边界、执行中目标保护、
积压限额和关闭唤醒；已在 0.1.50 验证中随现有 102 条 JVM 用例全部运行通过。
实机控制专项已验证可信 WSS、无录屏建连、逐请求回执、最终目标、多指累计限额、
HTTP/WSS 去重、连接间触点隔离，以及断线和积压关闭后的清理。
取消回执可能先于 Android 触点释放完成，验收需等待状态稳定。
0.1.47 在同一测试手机的设置页面、视频模式、60 ms 移动时长下，三组各 40 次连续移动：
HTTP 目标发送间隔中位数为 118–132 ms，WSS 为约 33 ms；
执行完成回执间隔中位数分别为 118–126 ms 和 69–75 ms。
WSS 松开回执为 142–182 ms，HTTP 为 100–133 ms：松开仍按序等待最终移动。
这些是本次测试环境的控制测量，不代表输入到画面显示的端到端延迟或其他设备的性能保证。

`ScreenVideoEncoderInstrumentedTest.kt` 新增单次 render 后异步出队及回调 Looper 验证，
`DragGestureInstrumentedTest.kt` 调整 END 用例验证 20 ms 段的真实 StrokeDescription 合约。
这 2 条 Android 仪器用例按移动端默认规则仅生成 / 调整并保留，未编译、未运行；
本轮行为与性能证据来自单独的真实设备集成验证。

0.1.48 的输入到画面反馈对照在 MI6、可信 HTTPS/WSS、桌面 Chromium 上完成。
临时测试 Activity 把真实 MotionEvent 的按住状态和触摸位置绘成颜色块，
浏览器记录指针事件到对应视频 Canvas 绘制的间隔；两端无需时钟同步。
前后版本各运行两组、每组 15 次按下 / 松开，包含 6 次连续移动；合并统计如下：

| 指标 | 0.1.47 | 0.1.48 |
| --- | --- | --- |
| 按下到画面反馈中位数 | 126.2 ms | 98.9 ms |
| 移动到画面反馈中位数 | 198.1 ms | 180.6 ms |
| 松开到画面反馈中位数 | 196.5 ms | 121.5 ms |
| END 发出到回执中位数 | 78.3 ms | 39.8 ms |
| 连续移动期间实际绘制 FPS | 22.8 | 29.9 |

移动坐标匹配允许屏幕高度 ±1% 的量化误差，被合并的中间目标不计入匹配样本。
统计不包含浏览器屏幕扫描显示时间；简单测试画面也不能代表所有应用与网络。
只调整视频调度 / 异步出队时，绘制约 29.7 FPS、松开反馈中位数 173.5 ms；
再缩短 END 后松开响应继续改善，因此保留这三处优化。原始 APK、截图和记录保存在仓库外。
0.1.48 已完成 9 项实机控制检查、HTTP 11 项 / WSS 13 项浏览器多指用例与手机 / TV 重启回归。
原生触摸测试画面上的视频检查覆盖点击、拖动、旋转与旧 epoch 拒绝、并行 JPEG、
多观看者、延迟确认与过期绘制恢复、模式切换、断线回退和最后订阅退出；
按需截图的空闲零新增 JPEG、四并发合并及授权保持也通过。实机 APK 哈希与本地构建一致。

`VideoStreamTest.kt`、`AvcAccessUnitTest.kt`、`VideoFrameReferenceTest.kt`、`VideoSendWindowTest.kt`
的 21 个新增 JVM 用例覆盖订阅隔离、丢帧恢复、编码数据转换、视频坐标引用、
累计确认、发送窗口、超时与关闭唤醒。
已随 0.1.50 的 JVM 单测全部运行通过。

新增 `certificates/CertificateProtocolTest.kt` 覆盖配置、地址归属、CSR 签名/SAN、
CA 信任、域名/公钥/版本与过期证书。12 个用例已随 0.1.50 的 JVM 单测全部运行通过；
这些用例不代表真实签发链路已经验收。
设备验收流程见 [手机域名接入](phone-setup.md#域名与-https)，完整三端契约见
[统一证书管理](design/unified-certificate-service.md)。

### Web 集成检查

在项目根目录创建本地虚拟环境，安装 Playwright 及 Chromium：

```sh
python3 -m venv .venv
.venv/bin/python -m pip install playwright
.venv/bin/python -m playwright install chromium
.venv/bin/python tests/integration/web_restart.py
.venv/bin/python tests/integration/web_restart.py --phone
.venv/bin/python tests/integration/web_multitouch.py
.venv/bin/python tests/integration/web_multitouch.py --wss
.venv/bin/python tests/integration/web_layout.py
.venv/bin/python tests/integration/web_video_recovery.py
.venv/bin/python tests/integration/web_audio.py
.venv/bin/python tests/integration/web_landscape_video.py
```

Windows 对应使用 `.venv\Scripts\python.exe`。
这些检查启动本地 HTTP 替身并验证真实 Web 资源的重启、拖动竞争和按需截图状态，
不会操作真实设备。Linux 上 Chromium 还可能需要系统依赖，按 Playwright 的安装提示配置。

`web_multitouch.py` 通过 Chromium 多点触摸事件验证三指/五指增减、十指上限、
短暂第二指点击、移动合并、取消、退出释放、旧单指协议兼容，
以及累计按下限额、服务端拒绝时保留已有触点和无限额后端的反复换指。
`--wss` 用临时自签名证书启用本地 TLS 替身，复用全部触摸用例，
并验证移动不等待回执、superseded 处理和丢失 START 回执不重放。只在该替身内忽略证书错误；
真实设备验证仍校验可信证书。替身不证明 Android WSS 队列或注入链路已通过。
`web_layout.py` 使用正式 HTML/CSS/JS 验证五种视口完整适配、专注恢复、
面板焦点与输入隔离、确认释放后切换、释放失败保留布局、旋转废弃旧触点、
边缘坐标映射、浏览器全屏与不支持时的恢复入口、画面失败释放，
息屏无画面点按唤醒且不重放、安全锁键盘唤醒、亮屏黑色画面正常触控，
以及未知状态 / 能力缺失 / TV 不触发唤醒、TV 无画面 / 控件树时的方向导航。
夹具不提供真实视频解码；
视频出画与触点仍通过实机工具验证。
`web_video_recovery.py` 使用正式网页和模拟传输 / 解码器验证 8 项恢复行为：
断线重连、有限重试、稳定出画后重置预算、手动截图取消重试、隐藏后返回、
迟到媒体丢弃、恢复时释放且不重放按下、解码不支持直接回退。
这些检查验证网页状态和恢复时序，不替代真实 H.264 解码或设备长时间观看。
`ControlCommandQueueTest.kt` 的 8 个新增 JVM 用例覆盖合并、边界、执行中段、
跨拖动/几何/触点顺序、积压上限、关闭唤醒与连接隔离；已随 0.1.50 的 JVM 单测全部通过。
`DragGestureTest.kt` 和 `DragGestureInstrumentedTest.kt` 覆盖续接段构造与触点替换规则；
前者的 8 个用例随 JVM 单测运行。后者的 4 个设备用例需要 API 26+，
使用真实 Android Path/StrokeDescription，已在 Android 9（API 28）设备上全部通过；
浏览器替身通过不等于手机注入链路已验收。

## 实机验证

先查看脚本的 `--help` 和开头说明，显式传入自己的设备地址；
连接设备时确认无障碍、录屏或 ADB 已按对应部署文档授权。

| 工具 | 主要范围 |
| --- | --- |
| `tools/tv_shell.py` | 暂存 APK、启动 / 停止 / 查看 ShellAgent |
| `tools/validate_tv_shell.py` | TV 状态、指南、资源、控件及截图；额外输入回归需显式启用 |
| `tools/validate_ui_api.py` | 打开手机系统设置、验证控件读取 / 等待 / 输入 |
| `tools/validate_phone_capture.py` | 手机按需截图、并发合并及授权保持 |
| `tools/validate_phone_video.py` | 可信 HTTPS/WSS/WebCodecs 出画、实际绘制 FPS、并行 JPEG、多观看者、延迟确认 / 绘制恢复、缺失确认时有限重连后回退、模式切换、主动断线恢复和模拟隐藏事件；可选输入与旋转 |
| `tools/validate_phone_control.py` | 可信控制 WSS、Origin/明文拒绝、移动合并与回执、多指累计限额、HTTP/WSS 去重、触点归属、断线与积压清理 |
| `tools/validate_phone_unlock.py` | 唤醒解锁及可选 MIUI 权限检查 |
| `tools/validate_phone_setup.py` | 首次部署 UI 与系统授权流程 |
| `tools/validate_service_instance.py` | 服务实例与重启上下文检查 |
| `tools/validate_tv_adaptive.py` | 电视按需截图、空闲零采集及并发合并 |

部分脚本会导航页面、启动 / 停止服务、触发系统授权或唤醒设备，适合专用测试设备。
本地集成检查通过不能代替这些实机行为验证。
视频脚本需要 Playwright 和 Chromium，默认校验 HTTPS 证书；`--input` 会点击和滚动
当前手机页面，`--rotate --adb-serial <serial>` 会临时改变方向并在退出时恢复原配置。
示例：`python3 tools/validate_phone_video.py --base-url https://phone-02.example.com:9443 --output /private/video-check`。
控制专项示例：`python3 tools/validate_phone_control.py --base-url https://phone-02.example.com:9443 --http-url http://127.0.0.1:19080 --output /private/control-check`，
其中 HTTP 地址应已通过 ADB 转发到测试手机的 9080 端口。
控制专项会实际按下、移动和松开，要求手机保持唤醒且已授权录屏；
`--grant-capture --adb-serial <serial>` 可在测试设备上批准系统录屏对话框，
并验证授权前的控制通道不依赖视频。
原始结果写入仓库外自己指定的私有目录；`reports/` 和临时截图目录已被忽略，
不作为源码或 APK 发布内容。共享日志和截图前检查设备地址、账号与业务内容。

## 维护者的 Git 提交流程

源码仓库为 [gengwenguan/ai-control-agent](https://github.com/gengwenguan/ai-control-agent)。
维护者使用 MI6 LinuxDeploy 的 `/home/android/work/ai-control-agent` 作为提交工作区：
本地编辑、构建和验证，核对文件清单后同步到 MI6，在 MI6 提交并推送，再让本地拉取。
SSH 使用已有授权；真实主机地址、密码和密钥保留在本机配置中。
其他贡献者可继续在自己的克隆中开发并提交合并请求。

提交沿用 MI6 维护者身份。仓库未配置作者时，可从 MI6 的既有项目或提交读取身份，
在提交命令环境中设置 `GIT_AUTHOR_NAME`、`GIT_AUTHOR_EMAIL`、
`GIT_COMMITTER_NAME` 和 `GIT_COMMITTER_EMAIL`，不修改全局 Git 配置。

1. 本地检查改动及验证结果，确认 MI6 分支与 `origin` 同步、没有待处理的修改。
2. 按明确清单传输新增和修改文件；删除文件逐项核对。
   不传输 `.git`、SDK 配置、缓存、签名、上传文件或原始运行资料。
3. 在 MI6 核对 diff、暂存指定文件、创建新提交，并推送对应分支。
4. 本地尚有同一批修改时，先将这些文件备份到仓库外，并确认其内容与 MI6 提交完全一致。
   仅在核对完成后恢复这些指定文件，再执行 `git pull --ff-only`；
   其他本地修改保留，不用整体 reset 或 clean。

本地没有 GitHub SSH 凭据时，可通过 MI6 已有凭据克隆或拉取。
以下示例在本机设置开发连接；`<mi6-host>` 替换为自己已配置的主机，
不需要复制 MI6 的私钥或修改全局 Git 配置：

```sh
export MI6_SSH_TARGET="android@<mi6-host>"
export GIT_SSH_COMMAND="ssh -6 -o BatchMode=yes -o ConnectTimeout=8 $MI6_SSH_TARGET ssh -o BatchMode=yes -o ConnectTimeout=15"
export GIT_SSH_VARIANT=ssh
git clone git@github.com:gengwenguan/ai-control-agent.git
```

已有克隆使用同一连接环境运行 `git pull --ff-only`。
`origin` 始终指向 GitHub；这里的 MI6 只转发 Git SSH 命令，提交和认证在 MI6 执行。
首次迁移只导入当前源码的一次初始提交；旧仓库和运行资料保留在私有归档中。
后续提交沿用正常历史，不重新初始化仓库。

## 维护约定

- 改动 API 字段、能力或错误行为时，同步 `docs/openapi.yaml` 和对应 AI 指南。
- 手机与 TV 差异由设备能力和控制后端表达，新增平台限制应在状态与文档中一致体现。
- 验证输入动作时观察真实页面或焦点变化；验证截图恢复时观察新帧，不能仅看提交状态。
- 更改采集策略时检查有请求、无请求及并发路径，避免把正常等待请求视为服务故障。
- 原始运行报告在仓库外私有归档，用户入口以 README、部署指南和当前设备在线指南为准。

贡献流程见 [CONTRIBUTING.md](../CONTRIBUTING.md)，代码导航见 [整体架构](architecture.md)。
