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

## 0.1.94 Hub 弱网评测

Hub 0.6.13 新增独立评测端口；手机沿用现有房间接入设置。房间 Catalog 的
`control.actions` 增加 `evaluationRepair` 表示支持回执。评测开始前，Hub 通过设备可靠命令轨设置
第一跳视频补发，手机在同一结果轨返回生效状态及累计补发分片数；结束时只读计数。
开关仅作用于该 Hub 会话的媒体源，不影响直连接口或实时采集。协议比较时应固定片源并填入目标 FPS。

## 0.1.93 直连 Datagram 默认开启视频补发

与 Hub 中继对齐：支持补发的手机直连网页默认勾选视频补发，只有选择 Datagram 时才生效。
仍可手动关闭用于对照；刷新页面恢复默认。可靠流和 Datagram 的热切换保持原会话。
已覆盖安装到 MI6 与 K50（versionCode 94），两台安装包均与本地一致，原房间配置保留。
MI6 录屏已恢复，Chrome 实机确认可靠流切到 Datagram 后继续播放、补发默认勾选且没有重连。
K50 的服务和 Hub 房间已恢复，系统录屏授权待在手机上确认，尚未验证 K50 视频播放。

## 0.1.92 Hub Datagram 视频补发

配合 Hub 0.6.12，在两跳独立补发本跳丢失的视频分片；每片最多 3 次，
每跳从原数据入发送缓存起最多 200 ms，并受该连接补发字节额度限制。
新 GOP 淘汰的旧片不补；音频和可靠流保持原行为。详见 [Hub 分片转发](design/datagram-hub-relay.md)。
本地分别在两跳丢包以及两跳同时各丢一包，Chromium 均组回原始 H.264 关键帧并解码。
手机 32 项 Rust 测试、115 项 Android 单测、MoQ APK 构建与 Lint 通过。
已覆盖安装到 MI6，手机 0.1.92（93）与 Hub 0.6.12（56）的安装包均与本地一致。
房间重新上线，录屏和控制恢复；Chrome 实机 Datagram 播放 8 秒绘制 238 帧，
主动关闭媒体 WebTransport 后恢复 HTTPS。两跳注入丢包的验证见本地试验，未测公网弱网。

## 0.1.91 Hub 逐包媒体

配合 Hub 0.6.11，房间可按需发布媒体 Datagram，复用直连的分片封装与发送调度。
可靠和 Datagram 观看者共享编码、分别产生发送需求；其中一档退订不关闭另一档采集。
Hub 模式暂不启用两跳补发。手机 32 项原生回归、MoQ APK 构建和 Lint 通过；
Hub 的真实 Chromium 双跳测试确认首片不等整帧，80 KiB 帧完成组装并收到 Opus 包。
已覆盖部署到 MI6：手机 0.1.91（92）与 Hub 0.6.11（55），保留房间配置并恢复录屏。
Mac Chrome 实际 Datagram 播放 24 秒绘制 711 帧，画布零隐藏，最大帧间隔 68.1 ms；
HTTPS 与 Datagram 同时观看、松手前设置页滚动、主屏操作和截图均通过。
主动关闭媒体 WebTransport 后约 249 ms 恢复 HTTPS 绘制。MIUI 锁屏权限已恢复，
实际息屏后使用新请求解锁进入默认桌面；Hub 原有摄像头与语音服务恢复。
未完成实机弱网、跨连接出口公平或 Android 10+ 实机音频验证。

## 0.1.89 Hub 中继持续拖动

中继 `control` Catalog 声明 `drag` 动作和 `drag-moves` 轨道。配套 Hub 通过已有
`commands` 轨送达按下、最终位置、松开；普通移动复用直连的绝对坐标数据报格式，
在手机端校验可靠动作锚点和移动序号后，只把最新坐标交给现有手势队列。
手机连接失效时释放本连接的触点。旧 Hub 仍可使用原来的点击与滑动。

MI6 上配合 Hub 0.6.9（53），手机 0.1.89（90）实测 HTTPS 和 MoQ 两种视频模式：
松手前设置页已滚动；主动断开拖动连接后约 86 ms 观察到触点释放，MoQ 视频继续播放，
之后普通滑动可用。隔离 APK 构建、115 项 JVM 单测、Lint 和 Chromium 双跳回归通过。

## 0.1.88 Hub 中继视频延时

手机 MoQ APK 0.1.88（89）与 Hub 0.6.6（50）配合，可在中继视频页显示
采样到网页绘制的近 3 秒延时中位估值，状态页同时显示校时误差。
视频时间戳沿用纹理采样时的 `System.nanoTime()`；探测回复使用同源时钟，
由 Android 中继事件线程直接返回，不进执行手势的队列。
Hub 每房间最多一个探测，探测与动作的超时和回执分开；旧手机没有声明能力时不发探测。
网页只在前台且有新视频画面时每 5 秒尝试一次，切换截图或无有效样本即显示「—」。
此指标包含编码、两跳传输、缓冲及浏览器解码，不包含输入响应与物理扫屏。

已部署到 MI6：Mac Chromium 真视频浮层读数 37–40 ms（中位 38 ms），所见校时误差约
±13 ms。浏览器解码回调后注入 100 ms 等待，浮层中位升至 134 ms（增加 96 ms）。
新 Hub 兼容旧手机 0.1.87，不发探测且可正常播放、回主屏和截图；两端升级保留房间和会话，
恢复录屏，主屏操作/截图及发现契约均实测通过。构建、Lint、13 项手机 Rust 回归、
23 项 Hub 中继回归及浏览器固定延时注入测试通过。手机 APK 在隔离源码中构建，
未包含同时进行的 Datagram 改动。

## 0.1.87 Hub 中继动作

配套 Hub 0.6.5（49）增加滑动及 BACK / HOME / RECENTS；手机 Catalog 的
`control.actions` 声明 `tap`、`swipe`、`global`，原生中继仅放行这三个精确路径，
沿用原有实例校验、动作队列和执行结果回传。缺失动作能力字段的旧手机仍仅支持点击。
网页使用手势开始时的画面引用与归一化坐标，松手后发出一次滑动；方向和布局变化、
取消、多指以及回到原点的拖动均不会误发点击，结果未知不自动重放。

MI6 已覆盖更新至手机 0.1.87（88）和 Hub 0.6.5（49），保留两端房间凭据、
Hub 会话/配置及既有摄像头和语音服务，恢复手机系统录屏授权。
真实 HTTPS 中继网页验证 BACK / HOME / RECENTS、左右桌面切换、上下设置滚动；
AI 接口使用新截图的帧引用滑动并返回主屏，视频持续可见，连接实例未变化。
构建和 Lint 通过，13 项手机 Rust 用例、20 项 Hub 中继用例及桌面 / 触屏旋转 /
旧设备浏览器矩阵通过。
本轮不覆盖 K50、真实 Android 10+ 播放音频或仓库全量 E2E。
以上结果对应已部署构建。实测结束后工作区出现另一路 Datagram 发布实现与依赖补丁
的并行改动，不计入此轮验证；最后整理测试文件时，当前工作区因 Cargo.lock 与新增
依赖补丁暂不一致而未能重跑 Rust 测试，保留失败日志和此前通过的独立构建记录。

## 0.1.86 Hub 中继分享链接

Hub 配置增加独立控制端令牌，首页显示并复制
`https://hub.example.com:8443/phone-control?room=phone-01#token=<控制端令牌>`。
配套 Hub 0.6.2 自动读取链接并连接房间，专用控制页没有管理入口，也不依赖管理员会话。
设备令牌仍仅用于手机加入房间；分享地址与控制端令牌变化不触发设备重连。
旧配置缺少控制端令牌时继续有效，首页提示补填；更换房间、设备地址或 HTTPS origin
不会保留旧分享令牌。完整 URL 含控制凭据，不应写入运行日志或公开截图。

新增 5 个 `HubRoomSettingsTest` 用例覆盖链接片段、旧配置、格式校验及令牌保留边界；
本轮按移动端默认规则仅生成保留，未运行，不计作通过。实机和浏览器验证另记。

已部署 MI6：手机 0.1.86（87）与 Hub 0.6.2（46），覆盖升级保留原房间及权限配置，
重新授权录屏后正常上线。实测首页完整 URL、原生剪贴板内容一致；再次保存空令牌字段
仍保留原配置。使用这个链接打开没有管理员 cookie 的 Chromium：自动显示视频并实际
点按打开手机设置，首帧约 909 ms，连续 20 秒绘制 596 帧；刷新、主动断开重连、
页面后台释放后重连、截图切换与最后订阅释放均通过，浏览器无脚本错误。
两端构建 / Lint 无错误，Hub 9 项认证测试与本地 H.264 / Opus 解码回归通过。
验证范围为 MI6、桌面 Chromium 的手机窗口；未扩展为手机 Chrome 实机、跨网络长测
或 Android 10+ 真实音频验证。中继操作目前仍限单次点击。

## 0.1.85 手机首页调整

首页按状态、连接方式、权限与运行保障、更多工具组织；操作权限、截图和录屏授权分别表达。
HTTPS 与 Hub 配置统一进入原生独立页面，错误定位到字段，返回时提醒未保存修改。
Hub 状态 API 移入接口详情，离线仍可复制，明确它不是远控网页。
更换证书 Hub 时不沿用旧 Token；同地址留空保留原有凭据。
此轮不改变媒体传输与服务自动启动逻辑，也不实现 Hub 网页控制入口、扫码导入或持久暂停。

本地普通版与 MoQ APK 构建、110 项既有 Android 单测和 Lint 通过。
已在 MI6 / Android 9 覆盖安装 MoQ APK（0.1.85 / versionCode 86），拉回的 APK 与本地一致。
实机确认首屏可见局域网地址和复制按钮，原 HTTPS 接入保留，独立配置页能返回，
Hub 空地址与空房间 ID 分别定位到对应字段，放弃修改不会保存房间。权限和工具入口正常显示；
录屏已重新授权，可获取新截图，无障碍、HTTPS 和 MoQ 状态正常。
未写入新的 HTTPS 或房间配置；Hub 上线状态、Android 13+ 返回手势及 Android 10+ 声音授权需另测。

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

普通构建不需要 Rust 或 Node，保留原有设备支持。测试手机的 MoQ 版需要
macOS 或 Linux、NDK `28.2.13676358`、Rust `1.95.0` 和 Node.js 22+：

```sh
rustup toolchain install 1.95.0
rustup target add --toolchain 1.95.0 aarch64-linux-android
./gradlew :app:assembleDebug :app:testDebugUnitTest :app:lintDebug -Pmoq=true
```

该 APK 仅面向 ARM64，原生库按 Android API 22 链接。Gradle 按锁文件构建 Rust JNI
和网页客户端。Rust 和浏览器目前均固定 MoQ Transport draft-22。浏览器的构建补丁
补齐 `DYNAMIC_GROUPS` 和 `NEW_GROUP_REQUEST`，并保留流额度不足时的排队创建：
仅重试没有创建成功的发送流，最多 250 毫秒，失败后关闭会话，不重放对象或动作。
接收流额度为 128，连接字节窗口不变。累计视频消费确认在 16 毫秒内合并，
通过 Catalog 声明的 `video-feedback` 轨道发送 MoQ Object Datagram。
对象 0 的 Group ID 是消费时间戳（微秒），载荷为空。新时间戳替换旧值，
无新值时对最后一条确认补发两次（约 100、300 毫秒）；无有效进展不会延长超时。
旧服务未声明该轨道时，新网页继续走命令轨道；新原生端仍接受旧网页的 `videoConsumed`。
MoQ 网页持续拖动可使用 Catalog 声明的 `drag-moves` 轨道发送普通移动，
复用现有绝对坐标 JSON。该轨的 Group ID 独立递增；新版双方以最近的可靠动作
判断移动数据报是否跨越手势边界，心跳不参与。旧客户端可引用设备已收到的非动作命令，
但不得跨过之后的可靠动作。Android 最多保留一个待执行移动。
未就绪或超出 1000 字节的移动继续走可靠轨。按下、触点变化、抬起前最后位置和
抬起也始终走可靠轨。视频确认继续使用独立的 `video-feedback`。
依赖更新时须重新跑浏览器协议测试。
构建补丁还为浏览器发布的 `commands` 轨道补齐 draft-22 单组 FETCH：
复用本地轨道缓存和 SDK 编码器，回答绝对起点 object 0 的单组请求。
不支持其他补取范围，不启动上游查找；缓存缺失返回 `does_not_exist`。
请求取消或授权撤销会释放读取与发送，原生按序订阅和动作去重逻辑不变。
视频轨道仍按 500 毫秒的旧组读取预算发送；正常建立新 GOP 时不主动取消上一组，
避免结束标记到达浏览器前就被取消。浏览器仍使用默认低延迟订阅。
有控制轨道的会话将共享缓存的空闲回收期限与 `results` 的 3 秒读取预算对齐，
给浏览器检测缺组并发出 FETCH 留出时间。512 KiB 字节回收目标不变；
未触发字节回收的视频组可能在内存里多留一会儿，但不会放宽视频读取预算。
消费积压达到 350 毫秒或 16 帧时结束当前 GOP、暂停追加媒体，让已发送的数据完整排空；
确认恢复后从新 IDR 继续，避免反复重置尚未送达的大关键帧。浏览器收到
`StreamCode.Old` 时直接接续下一组，不重置解码器或
再次请求关键帧；其他流重置、丢组和对象序号缺口仍从关键帧恢复。
在仓库根目录运行（`$TMPDIR` 指向仓库外目录）：

```sh
python3 moq/prepare-deps.py
cargo +1.95.0 build --locked --manifest-path moq/native/Cargo.toml --examples
(cd moq/web && npm ci && node build.mjs "$TMPDIR/moq.js")
python3 tests/integration/moq_catalog.py moq/native/target/debug/examples/catalog "$TMPDIR/moq.js"
python3 tests/integration/moq_catalog.py --bridge moq/native/target/debug/examples/bridge "$TMPDIR/moq.js"
python3 tests/integration/moq_catalog.py --bridge --delayed-key moq/native/target/debug/examples/bridge "$TMPDIR/moq.js"
python3 tests/integration/moq_catalog.py --datagram-media moq/native/target/debug/examples/bridge "$TMPDIR/moq.js"
(cd moq/web && node --test send-stream.test.mjs)
python3 tests/integration/web_video_recovery.py
python3 tests/integration/web_diagnostics.py
```

本地协议测试用临时证书指纹。实机验证应从浏览器直连手机的可信 HTTPS 域名，
选择“视频（MoQ）”；同时核对画面、动作回执、并行截图与退出后的订阅数。
WebTransport 需要 UDP 9443 直达手机，ADB 端口转发只能用于 TCP 回退测试。
命令组和序号从 1 开始，以绝对起点和升序订阅，避免启动时跳到最新组。
接收完整命令后立即校验入队，组 FIN 检查有界并行；额外对象关闭会话，完整命令后的
reset、过期或结束检查超时不撤销命令。结束检查完成时保留下一组正在进行的消息读取，
避免取消已取出的组而产生假序号缺口。回执组仍从 0 开始。
64 条命令队列暂满时等待消费者释放容量，不把短暂回压当作非法命令。
等待不增加独立定时器，仍由会话关闭和视频消费超时取消；序号缺口校验不变。
桥接测试包含启动连续命令、八条命令流延迟 FIN 4.5 秒、三次 1 秒主线程停顿、
三次发送流创建拒绝、慢观众关闭原因与快观众隔离，以及首写延迟 1.2/2.5 秒后的
实际命令 FETCH 补取、顺序与迟到去重。另暂停一个回执组的入站流，
验证 40 条回执在原流放行前按序补齐、迟到原流不重复交付且画面继续收帧。
桥接测试同时主动丢弃一个移动数据报、让旧数据报迟于新数据报及可靠命令到达，
验证最新移动仍到达，迟到位置不再交付；还暂停一条已发布的可靠心跳，
要求后续普通移动在心跳放行前就能到达。
原生回归还覆盖上一组结束时
下一组只有头部、消息内容尚未完成的交错顺序。
网页夹具覆盖先请求关键帧、一次重连、4 秒总预算、主动取消及动作不重放；
关键帧的 2 秒等待从请求开始计算，避免在停顿 1 秒才发请求后只剩 1 秒等待；
首帧及恢复总预算仍为 4 秒。原生刷新保留当前 GOP，收到替代 IDR 时再切组，
防止编码器尚未产生替代 IDR 时主动结束仍可消费的视频。
过期旧 GOP 的 `gap` 与帧读取统一按 `StreamCode.Old` 接续，不请求重做正在发送的新组。
同时覆盖首次建联延迟 2.6 秒仍在原 4 秒预算内成功、首次建联超时回退，
以及路径延迟增加 400 毫秒后依靠恢复关键帧继续绘制而不重连。
MoQ 恢复 IDR 重新建立播放时钟基准，正常帧继续遵守 250 毫秒播放预算；
端到端指标沿用独立校时，不将新的播放基准当作端到端耗时。
原生回归覆盖消费暂缓时 GOP 完整排空、暂停期间不追加媒体，以及确认后新 IDR 恢复。
这些是本地协议/网页回归，不代表手机编码、实机网络或仓库全量 E2E 已通过。
`ScreenMoQ` 日志记录关闭分类（如 `video_consumption_timeout`、`command_gap`、
`command_timeout`）；网页提示保留对应会话关闭原因。
回执缺组无法恢复时，网页诊断 `detail` 记录预期组号、缺失范围（右端不含）和
SDK 报告的最终错误；收到意外组号时记录实际组号。SDK 的最终错误可能只说明组不可用。
建连诊断按 `attemptId` 对照模块加载、票据 HTTP 状态、WebTransport、MoQ SETUP、
Catalog 和首帧。`stageMs` 在 `webtransport_*` 事件中是单次浏览器拨号耗时，
其余事件是本次网页尝试累计耗时。失败时记录浏览器能提供的错误名、来源、消息、
流错误码；Chrome 未通过 JS 暴露的网络错误码仍需用 NetLog。无需打开 NetLog
即可先读取上述随现有诊断 API 上传的阶段记录。
ADB `logcat -s MoQHandshake:I` 另记 MI6 的 TLS SNI 匹配、QUIC、HTTP/3 CONNECT
及 SETUP 准入阶段。它只输出固定事件标签，按时间对照网页尝试，不含地址、票据、
请求头或证书内容。TLS 日志缺失只能说明没有观测到证书选择，不能单独证明 UDP 未到达。
视频确认超时附带 `controlSeq` / `controlAgeMs` 和视频消费进度 `video.consumed`。
网页汇总保存独立的 `feedbackSeq` / `feedbackTimestampUs` 及距最新值首次发布的时间，
这些字段记录本地轨道进度。SDK 的 `session.stats()` 返回缓存，不能用两次读数推断静默期收包。
固定 SDK 的显式 abort 可能被后续控制流错误覆盖，因此服务端先通过有序 `results`
发送 `closed` 原因，再正常 drain；网络已经断开时仍使用传输错误作为回退原因。

Web 自动诊断通过同源 HTTPS 的 `POST /api/v1/diagnostics/web` 独立回传，
有事件或收帧统计时每 30 秒上传，异常合并限频为每 2 秒最多一次尝试。
隐藏或退出页面尝试 Beacon；Beacon 排队不视为服务端确认，恢复前台或网络后补传，
只有返回匹配 `batchId` 的 `accepted:true` 才清除缓存。浏览器缓存最多 12 批、
128 KiB、48 小时，单批最多 16 KiB / 40 个事件。浏览器被强杀、存储不可用或长期离线
时不能保证日志完整；超过容量淘汰最旧批次。
日志只记录会话/连接尝试 ID、生命周期、错误分类与摘要、命令类型/序号、
收帧/解码/绘制/确认数量和字节统计，不记录画面、输入内容或连接票据，
字符串中的 URL 与凭据字段脱敏。设备端再次按字段白名单过滤并按批次 ID 去重。
设备私有目录最多 256 条记录 / 2 MiB / 48 小时，查询或写入时清理；
同时保留 MoQ 关闭原因、底层错误链、最后发送/消费时间戳和确认等待时间。
异常事件立即保存恢复前的帧龄、解码队列和待确认动作数量，避免播放器停止后汇总状态被清空。
“更多 → 状态”显示诊断编号和上传状态，后续分析可查询
`GET /api/v1/diagnostics/web?sessionId=<诊断编号>`，返回最近 32 批和关联 peer 的关闭记录。
不指定编号时返回设备近期记录；GET 沿用现有 API 的无调用者鉴权模型，
同源上传检查不等于调用者认证。

MoQ 模块使用 `text/javascript`，并单独启用 NanoHTTPD 的 gzip 协商；
NanoWSD 默认关闭 gzip，单改 MIME 不会产生压缩。WebSocket Upgrade 和其他响应
保留原行为。MI6 实测未压缩模块约 790 KB、下载 5.4 秒，会在取得 ticket 前耗尽
4 秒首帧预算；压缩后约 248 KB、下载 2.0 秒。恢复预算不因此延长。

0.1.64 已部署到 MI6 / Android 9，使用可信 HTTPS 和 Mac Chromium 151
（390×844、触控视口）完成 MoQ 实测。一次冷启动的模块下载为 1.25 秒，
首次 Canvas 视频绘制距导航开始为 2.08 秒；后者不包含屏幕实际呈现耗时。
连续观看 180 秒平均绘制 28.1 FPS，未重连或回退；三次 1 秒主线程停顿后
分别在 212、235、283 毫秒恢复画面，没有重连。HOME、点击、拖动的 MoQ 回执、
并行 JPEG、可见性处理（测试触发事件）、手动截图切换与订阅释放通过。
主动关闭一次真实 WebTransport 后，约 592 毫秒恢复到新 MoQ 会话；随即再次
关闭则回退 WSS，动作没有重放。该故障注入是主动关闭连接，不是网络丢包测试。
普通版和 MoQ 版构建 / 单测 / Lint、15 项网页恢复回归通过。
以上是 MI6 本轮实机矩阵，不代表 K50、手机浏览器或仓库全量 E2E 已验证。

0.1.68 修复旧 GOP 提前回收，并区分浏览器的 `StreamCode.Old`：
旧组超出低延迟订阅预算后直接接续新组，避免误请求关键帧又提前结束正在发送的 GOP。
MI6 保持亮屏解锁的对照中，原客户端 60 秒出现 45 次误恢复，每次都伴随新 GOP
在 6～10 帧提前结束；修正后的客户端连续 180 秒没有此类请求或短组。
两组对照均未重连，这个对照验证的是误恢复的消除。

该版本已安装到 MI6 / Android 9，拉回的 APK、原生库、网页模块与本地构建一致。
可信 HTTPS、UDP 9443 和 Chromium 151 的正式包矩阵全部通过：连续播放 180.4 秒，
平均绘制 29.19 FPS，零重连；三次 1 秒主线程停顿后的恢复绘制耗时分别为
14.8、10.0、8.8 毫秒。HOME、点击、拖动回执、并行 JPEG、模拟可见性事件、
手动截图切换和订阅释放通过。主动关闭一次真实 WebTransport 后约 534 毫秒恢复，
随即再次关闭则回退 WSS，动作不重放；这是连接关闭注入，不是网络丢包测试。
退出后 MoQ 订阅数为 0，录屏与控制仍可用，临时充电常亮设置已恢复。
MoQ 版构建、106 条 JVM 用例、Lint、Catalog / Bridge 协议、4 项发送流回归和
15 项网页恢复回归通过。本轮矩阵不代表 K50、手机浏览器或仓库全量 E2E 已验证；
原始日志和测试数据保存在仓库外。

0.1.69 修正横屏自动专注的识别：根据触摸能力和可用粗指针判断观看端，
避免带触摸能力但主指针为精细指针时遗漏；直接监听横竖屏媒体条件变化，
并保留窗口与可视视口的尺寸更新。“显示控制”后的同方向尺寸变化不会重新隐藏
工具栏，自动横屏专注在回到竖屏时退出，手动开启的专注仍保留。
横向画面夹具在 844×390 视口中的显示尺寸从约 776×349 增加到 844×380，
画面面积增加 18.3%；被控端仍为竖屏时继续等比完整显示，不裁切或拉伸。
5 项横屏视频回归、15 项布局回归、MoQ 版构建和 Lint 通过。
该版本已安装到 MI6 / Android 9，APK 和 HTTPS 实际提供的网页资源均与本地一致。
Chromium 151 的手机视口验证覆盖截图、WSS、MoQ 和精细主指针的触摸场景，
横竖屏切换、同方向工具栏尺寸变化、手动专注保留和订阅释放通过；这是浏览器
模拟观看端视口与输入能力，尚未在访问端手机浏览器实机复核。
MoQ 检查在测试浏览器使用 1200 字节 QUIC 包长，以适配已识别的访问路径 MTU 限制。
退出后视频和 MoQ 订阅均为 0，录屏与控制保持可用；原始记录位于仓库外。

0.1.70 补齐被控画面驱动的横屏展示：被控端已横屏、观看网页仍竖屏时，
自动进入专注，旋转画面与指标 90°，按可视区域等比放大；观看端横屏后撤销旋转。
点击、滑动、多指拖动和触点标记按旋转反算，方向切换释放旧触点；
短暂断帧保留已显示比例，“显示控制”后的同方向尺寸变化不重新隐藏工具栏，
两端恢复竖屏时退出自动专注，手动专注仍保留。
390×844 视口、1920×1080 源的对照中，显示尺寸由 390×219 增至旋转后的
390×693，面积约为原来的 3.16 倍，可视区域占比由约 26% 增至 82%。
这里的占比不包含浏览器地址栏，保留源比例，不裁切或拉伸。
9 项源旋转和触控回归、15 项布局回归、HTTP 多指 11 项、WSS 多指 13 项、
15 项视频恢复回归及手机 / TV 服务重启检查通过；MoQ 版构建、Lint 与文档检查通过。
该版本已安装到 MI6 / Android 9，拉回的 APK 与本地构建一致，可信 HTTPS 实际提供的
JS/CSS 与源码一致。Chromium 151 的 390×844 触摸视口分别使用截图、WSS、MoQ，
实际把 MI6 从 1080×1920 转至 1920×1080，验证自动旋转放大、观看端横屏撤销旋转、
点击回执与源坐标、拖动释放、手动显示控制和源竖屏恢复；退出后订阅为 0。
系统授权设置完成后重新恢复 MIUI 锁屏显示与后台弹出权限，三次息屏和一次亮屏锁屏
经可信 HTTPS 解锁均成功，并确认进入桌面；录屏与控制仍可用。
MoQ 浏览器测试继续使用 1200 字节 QUIC 包长适配访问路径 MTU。
这是 MI6 实机作为被控端、浏览器模拟手机观看端的验证，未覆盖观看端手机浏览器实机、
K50 或仓库全量 E2E；原始截图、日志与数据均保存在仓库外。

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
MoQ 模式在取票时确定是否声明 `audio` 轨；有订阅才接入共享 Opus 编码器。
每个可靠组放一个 Opus 包，复用 WSS 包格式但省去序号，采用同一微秒媒体时钟。
轨道的读取预算为 250 ms。网页从直播位置订阅，给近期组留 60 ms 追赶窗口，
优先读取已经到达的较早组，仍丢弃过期组和落后于已播放位置的组。不发音频 ACK；
静音或音轨失败只取消音频订阅。
网页可在 MoQ 设置选择音视频 Datagram 实验档，默认仍为可靠流。
两档都复用原采集、H.264 / Opus 编码和音频排程。Catalog 的 `control.mediaSwitch`
为真时，网页在同一会话中各订阅一次两种视频轨；开启声音时同样订阅两种音频轨。
切换用可靠命令 `setMediaTransport`，手机在关键帧处换路，每个观看会话只发送一档媒体。
`mediaTransport` 回执携带新路起点的时间戳，网页收到新路完整关键帧才接续播放，
等待超时则在原会话恢复旧路。控制轨和媒体订阅在切换时都不重建。
旧端继续按订阅选择媒体；WSS 播放中只保存偏好，下次进入 MoQ 时生效。
`video-datagram` 将包括 IDR 在内的 AU 按 983 字节切片，加 17 字节头，
每片一个 MoQ 对象，Group ID 由帧号与片号组成。手机直连发布端通过 QUIC 发送回调
按拥塞控制和 pacing 的发送机会生成分片，绕过 SDK 单轨 64 包 / 64 KiB 推送环。
应用只保留不可变 AU 引用，每个订阅有独立游标；每次回调最多构造一片。
视频队列上限为 16 帧 / 512 KiB，发送时丢弃进入 native 层已满 250 ms 的帧。
新 IDR 可取代尚未发完的旧 GOP；丢失或过期帧之后不再发送依赖它的 P 帧，
从保留的最新有效 IDR 恢复，没有 IDR 时置位请求标记，由 peer 循环限频请求编码器。
回调不访问会话或 JNI；帧号在清队列和模式切换后不复用。
音频队列上限为 8 包，进入 native 层满 120 ms 的 Opus 包在发送时丢弃，
静音、取消订阅或换路清空待发队列。这里的帧龄不是采集到显示的端到端上限。
Datagram 档在 WebTransport 建连时
把接收队列设为 128 包，避免 Chromium 默认只缓存 1 包而在传输层丢掉分片；
支持切换时从可靠流入场也预先设置队列。浏览器最多保留 6 个帧号，组帧和等待缺口的窗口
从收到能表明缺口的首个分片起算，普通 Datagram 为 100 ms，开启补发为 200 ms。
迟到分片不会延长窗口。缺帧时若已有完整且未过期的
新 IDR，立即跳到该帧；否则到期后保留最后画面，通过可靠 `requestVideoKey` 命令限频请求新 IDR。
声明 `moq.videoDatagramRepair` 时，内置直连网页默认在 WebTransport 建连请求加
`?videoRepair=1`，使后续切入 Datagram 时也能补发。第三方直连客户端仍需主动传此参数。
每片最多补 3 次，不含首发，且原帧入发送缓存满 200 ms 即停止。
发送侧与浏览器各自检查期限，没有 FEC 或新的视频消费回执。
音频新包 rank 90，视频新包 32、补片 52；连接每发 4 字节新视频赚取 1 字节补发额度，
初始额度和上限均为 4 个路径大小的数据报。原始字节和分片号不变。见[注册代码和验证方法](design/datagram-direct-minimal.md)。
`audio-datagram` 一个对象承载一个现有 Opus 包，丢弃超长、重复或迟到包。
回环验证覆盖大于单轨缓冲的 80 KiB IDR、乱序、缺 IDR / 普通帧分片、整帧丢失及静音。
回调接入后，本机 native 测试、Chromium Datagram/可靠流/延迟关键帧回归、
MoQ APK 构建与 Lint 通过。新增资源测试中，1,966 字节和 256 KiB AU 的入队
仅分配固定大小元数据，每次发送回调只分配 1,000 字节分片；最大 AU 重组 267 片。
以上资源测试在本地运行，不代表 MI6/K50 弱网长期稳定性。Hub 按需发布可靠媒体和
Datagram 两种轨道：只有一档需求时只发一档，混合观看者同时发两档，编码共享。
房间模式从 0.1.92 开始启用逐跳补发；实现与边界见[Hub 分片转发](design/datagram-hub-relay.md)。

原生依赖采用固定发布包加仓库补丁，维护说明见 [moq/patches/README.md](../moq/patches/README.md)。
`moq/prepare-deps.py` 优先使用 Cargo 下载缓存，校验归档 SHA-256 后应用补丁到
忽略目录 `moq/.deps/`；不修改 Cargo registry 或依赖开发工作区。
Android 构建自动执行准备步骤；直接运行 Cargo 前先手动执行一次。
锁文件保持 moq-net/moq-tokio 0.22.0、kuic 0.1.1 和原有间接依赖版本。
网页 `AudioDecoder` 解码后用 Web Audio 排程，WSS 在播放排程或丢弃后发送累计 ACK。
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
.venv/bin/python tests/integration/web_volume.py
.venv/bin/python tests/integration/web_landscape_video.py
```

Windows 对应使用 `.venv\Scripts\python.exe`。
这些检查启动本地 HTTP 替身并验证真实 Web 资源的重启、拖动竞争和按需截图状态，
不会操作真实设备。Linux 上 Chromium 还可能需要系统依赖，按 Playwright 的安装提示配置。

`web_volume.py` 使用正式网页验证 HTTP / WSS 的音量单步调整、连续点击保序、
上下限、系统未改变档位、固定音量 / 旧服务 / TV、失败清空队列，以及迟到状态不会覆盖新档位。
夹具刻意关闭无障碍控制和播放声音能力，确保媒体音量入口独立可用。
`MediaVolumeInstrumentedTest` 在 Android 真机通过临时 HTTP 服务验证 AudioManager
实际档位、上下限、重复 requestId、非法方向、过期实例及音频服务缺失；
该测试会短暂改变系统媒体音量，在每个测试结束后恢复原档位。

0.1.83 的普通 / MoQ 构建、lint、107 项 JVM 测试及 33 项网页音量 / 布局 / 声音回归通过。
MI6（Android 9）真实接口验证了 0–15 档逐步增减、上下限、请求去重及非法参数 /
旧实例拒绝，结束后恢复原来的 3/15。新增的 3 项 Android 仪器测试已编译，
独立测试 APK 被 MIUI 的首次安装限制拦截，未运行；其状态不计为通过。
同一 MI6 上，桌面 Chromium 的 390×844 触摸视口在截图、WSS 视频、MoQ 视频中
分别完成 8 次音量操作，均实测 3 → 4 → 3，连续点击按序生效；
前两组使用 WSS 控制，第三组使用 MoQ 可靠控制轨。MoQ 沿用 1200 字节 QUIC 包长
适配测试访问路径。测试后无残留订阅或拖动，录屏及控制授权正常；
本轮未覆盖 K50、观看端手机真实浏览器或仓库全量 E2E。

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
同一夹具验证 MoQ 持续拖动无成功回执时的连续多指操作、快速按下抬起、
迟到错误隔离、断线不重放以及旧服务的回执兼容性。
移动轨用例还验证多指边界与最后落点留在可靠轨，包括最后坐标恰好与上一条数据报相同。
`ControlCommandQueueTest.kt` 的 8 个新增 JVM 用例覆盖合并、边界、执行中段、
跨拖动/几何/触点顺序、积压上限、关闭唤醒与连接隔离；已随 0.1.50 的 JVM 单测全部通过。
`DragGestureTest.kt` 和 `DragGestureInstrumentedTest.kt` 覆盖续接段构造与触点替换规则；
前者的 8 个用例随 JVM 单测运行。后者的 4 个设备用例需要 API 26+，
使用真实 Android Path/StrokeDescription，已在 Android 9（API 28）设备上全部通过；
浏览器替身通过不等于手机注入链路已验收。

## 实机验证

先查看脚本的 `--help` 和开头说明，显式传入自己的设备地址；
连接设备时确认无障碍、录屏或 ADB 已按对应部署文档授权。

手机 MoQ APK 0.1.84 与 Hub 0.5.35 已在 MI6（Android 9）完成房间联调。
手机主动使用 raw QUIC 上线；录屏未授权时截图返回 `503`，房间保持在线。
授权后通过 Hub 获取并解码 JPEG，使用该帧的引用点按，手机界面与下一张截图均发生变化。
同一房间转发并解码 90 个 H.264 包，视频期间仍可截图；关闭请求后手机释放视频订阅。
在手机清除房间配置后，Hub 显示离线，直连截图仍可用。实测为同机部署的 Hub 与手机 App；
尚未覆盖跨网络部署及 Android 10+ 真机播放音频。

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
MIUI 更新 APK 后，应在完成系统授权设置后重新核对“锁屏显示”和“后台弹出界面”；
MI6 的 ADB AppOps 对应 10020 / 10021。安装前或授权设置前的允许状态不能代替最终检查。
升级验收还需实际息屏，再用新 requestId 调用 `actions/unlock`，确认解锁并进入默认桌面；
仅确认无障碍、录屏和视频可用不足以证明锁屏授权有效。权限拒绝的请求也会被去重缓存，
恢复权限后应使用新 requestId 重试，不重放原请求。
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
