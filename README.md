# AI Control Agent

让 AI 客户端和浏览器通过 HTTP / HTTPS 观察、操作 Android 手机与安卓电视。

项目提供截图、控件读取、应用启动、文字输入、点击、滑动、持续拖动和电视方向键，
并在设备上提供 Web 控制页面及带实时能力信息的 AI 操作指南。
当前 APK 版本为 **0.1.44**；版本配置见 [app/build.gradle.kts](app/build.gradle.kts)。
手机可在“可选增强 → 域名与 HTTPS”填写 Hub HTTPS 地址、专用证书管理 Token、
子域名标签，自动注册和续期，并提供 HTTPS 9443。接入方式见
[手机首次部署](docs/phone-setup.md#域名与-https)。
统一证书功能已在 MI6 与摄像头部署，HTTPS、安装回执及视频/音频通道通过验证；
验证范围见[三端部署记录](docs/research/certificate-fixes-deployment-20261208.md)。下方历史截图不包含新增配置。

## 界面预览

以下图片于 2026-11-05 从 NX888J 手机（Android 16、App 0.1.42）截取。
滚动页面拼接为长截图，已裁去系统状态栏和导航栏；主页 IPv4、IPv6 设备地址均替换为示例地址。
电视管理页保留本次实际的未连接、守护未启用状态。

| 手机主页 | 安卓电视管理 |
| --- | --- |
| <img src="docs/images/phone-home.png" width="340" alt="新手机上的手机远控主页，包含控制状态、无障碍、连接地址与可选增强"> | <img src="docs/images/tv-adb-setup.png" width="340" alt="新手机上的安卓电视管理页，包含连接配置、后台守护与部署建议"> |

## 项目定位

AI Control Agent 是运行在 Android 手机和安卓电视上的 HTTP 远控服务。
它向客户端提供设备状态、截图、控件信息和输入操作接口，
支持浏览器交互控制及通过 API 执行自动化操作。

同一 APK 提供普通 App 无障碍模式，以及通过已授权 ADB 启动的独立 ShellAgent 模式。
本仓库包含 Android 服务、Web 控制页面、API 契约、部署工具和验证脚本。
外部客户端负责选择操作步骤，本项目负责能力查询、画面与控件观察以及动作执行。

```mermaid
flowchart LR
    Client["外部 AI 客户端 / 浏览器"] --> HTTP["设备 HTTP 服务 :9080"]
    Client --> HTTPS["手机可选 HTTPS :9443"]
    HTTPS --> HTTP
    HTTP --> Phone["普通 App：无障碍按需截图 + 可选 MediaProjection"]
    HTTP --> Shell["安卓电视 ShellAgent：UiAutomation"]
    Phone --> PhoneApps["手机界面与应用"]
    Shell --> TVApps["电视界面与应用"]
```

## 能力与支持范围

同一 APK 根据设备类型识别手机或电视。下面是平台能力条件；
具体设备以 `GET /api/v1/status` 返回的 `capabilities` 为准。
这里的电视指运行 **Android 系统的电视或电视盒子**，最低为 Android 5.1 / API 22；
非 Android 系统的电视不在支持范围内。

| 能力 | 普通 App 无障碍模式 | 电视独立 Shell 模式 |
| --- | --- | --- |
| 运行要求 | Android 5.1 / API 22+，安装 APK | 安卓电视 / 盒子 API 22+，开启并授权 ADB 后启动 |
| Root | 不需要 | 不需要；使用 ADB shell 权限 |
| 截图 | API 30+ 可通过无障碍按需截图；也可授权 MediaProjection 按请求采集 | 使用 UiAutomation 按请求截图，不需要 App 录屏授权 |
| 控件读取、控件动作、文字输入 | 需要无障碍连接及目标 App 暴露控件 | 需要 UiAutomation 连接及目标 App 暴露控件 |
| 截图坐标点击、滑动 | API 30+ 可用无障碍按需截图；更低版本需要录屏授权；手势要求 API 24+ | API 22+；目标 App 是否接受触摸取决于实现 |
| 持续拖动 | API 26+，需要截图和手势能力 | API 22+，需要有效截图上下文 |
| 电视焦点导航 | 根据可访问控件移动焦点 | 注入原生 DPAD 按键 |
| 唤醒并解除无密码锁屏 | API 24+ 手机；安全锁需本人验证 | 不支持 |
| 重启后恢复 | 无障碍按需截图随服务恢复；MediaProjection 需重新授权 | 由已授权 ADB 设备重新启动 ShellAgent |

已有实机验证覆盖小米 MI6 普通 App 和海尔 Android 5.1 / API 22 电视 Shell 模式。
最低 API 条件不代表所有厂商固件均已验证，欢迎补充设备兼容性反馈。

**网络访问边界：当前接口没有 Token 鉴权，状态返回 `authenticationRequired:false`。**
能够连接服务的客户端可以读取画面、控件并执行操作。请在受控局域网或经认证的访问通道中使用，
避免将 9080 端口直接开放到公网，并对设备 HTTP 端口本身设置网络访问控制。
详见 [安全与隐私说明](SECURITY.md)。

## 快速开始

### 1. 构建 APK

准备 **JDK 17**、**Android SDK Platform 35** 和 SDK Build Tools。
通过 `ANDROID_HOME` 或本地 `local.properties` 指定 SDK 目录，然后执行：

```sh
./gradlew :app:assembleDebug
```

输出为 `app/build/outputs/apk/debug/app-debug.apk`。Windows 使用 `gradlew.bat`。
首次构建需要下载 Gradle 和 Maven 依赖；无需单独安装全局 Gradle。
环境配置、测试命令和依赖版本见 [开发指南](docs/development.md)。

### 2. 选择部署方式

**手机：**安装 APK 并打开“手机远控”。已连接且仅有一台 ADB 设备时可执行：

```sh
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

打开 App 后控制服务自动启动。**无障碍控制是唯一必需项**；后台持续连接、通知与厂商后台、
MediaProjection 兼容截图和安卓电视管理统一位于“可选增强”折叠栏。
首页依次展示控制状态、必需权限和局域网连接入口，可分别复制控制地址与 AI 指南。
设备具有公网类型 IPv6 地址时，还会显示“公网 IPv6”区域，可复制对应控制地址和 AI 指南；
多个 IPv6 地址时可选择，URL 自动保留 IPv6 所需的方括号。也支持检测移动网络上的 IPv6 地址。
Android 11+ 开启无障碍后即可按请求截图。
详细步骤和 MIUI 注意事项见 [手机首次部署](docs/phone-setup.md)。

**安卓电视 Shell：**以下示例通过局域网部署，电视需要开启开发者选项及网络 ADB 调试，
并在电视上确认启动设备的授权。仅开启 USB 调试不一定会开放网络 ADB。
准备 SDK Platform Tools 中的 `adb` 和 Python 3；以下为传统 TCP ADB 的局域网示例，
请替换电视地址及实际调试端口：

```sh
TV_SERIAL="192.168.1.7:5555"
adb connect "$TV_SERIAL"
adb devices -l
adb -s "$TV_SERIAL" shell id
python3 tools/tv_shell.py start --device "$TV_SERIAL" --quality 25 --interval 300
```

先确认目标在 `adb devices` 中显示为 `device`，并能执行 `shell id`；
出现 `unauthorized` 时需要在电视上确认授权。配对码式无线调试按电视界面完成配对，
使用实际连接端口，不要将配对端口或 HTTP 的 9080 端口当作 ADB 连接端口。

默认只暂存 APK 并通过 `CLASSPATH` + `app_process` 启动，不需要在电视安装普通 App。
需要安装普通 App 时加 `--install`。出现 `SHELL_AGENT_READY` 后电脑可以断开；
电视重启后需要重新启动 ShellAgent。若后续由其他设备守护，可执行
`adb disconnect "$TV_SERIAL"` 释放电脑的网络 ADB 会话，避免部分旧电视限制单客户端连接。
详见 [电视 Shell 部署](docs/tv-shell-guide.md)。

**也可以直接从手机 App 拉起电视：**打开手机 App 首页“可选增强”中的
“配置并拉起安卓电视”，填写电视地址和 ADB 连接端口，先测试连接，再传输当前 APK 并启动。
首次连接需在电视确认该手机生成的 RSA 授权。密钥保存在手机 App 的不可备份私有目录；
清除数据或卸载后需要重新授权。内置客户端当前仅支持已开放的传统 TCP ADB，
不支持配对码式 TLS 无线调试。

手机一键拉起的完整前提和最短流程：

1. 电视必须是 Android 电视或 Android 电视盒子；在电视设置中手动开启开发者选项和
   **网络 ADB / 网络调试**。只开启 USB 调试不代表手机能够通过局域网连接。
2. 手机和电视连接到同一局域网，手机能够访问电视 IP 和实际 ADB 端口；
   传统 TCP ADB 常见端口是 5555，但以电视设置显示或实测结果为准。
3. 在手机安装并打开本项目 APK，进入“配置并拉起安卓电视”，填写电视 IP 和 ADB 端口。
4. 先点击“测试 ADB 连接”，首次连接时在电视确认该手机的 RSA 授权；
   再点击“启动电视控制服务”，等待控制后端检查通过。
5. 在同一局域网打开 `http://<电视IP>:9080/`。需要电视重启后自动恢复时，
   在配置页主动开启“电视后台守护”；不开启时仍由用户手动拉起。

### 电视重启后的恢复

ShellAgent 自身不会随电视开机启动。0.1.41+ 手机 App 可由用户主动开启后台守护，
在手机控制前台服务运行期间完成以下恢复流程；未开启守护时仍需再次执行
手机 App 的“启动电视控制服务”或 `tools/tv_shell.py start`：

1. 检查电视 HTTP 服务与控制后端是否正常。
2. 连续确认服务不可用后，尝试连接已授权的电视 ADB。
3. ADB 可用时复用或传输 APK，通过 `app_process` 启动 ShellAgent，再验证控制状态。
4. 电视离线、ADB 未授权或尚未启动完成时等待重试，服务正常时不重复拉起。

这要求电视重启后仍能开放网络 ADB，且守护设备的授权仍有效。
电脑首次部署的授权不会自动授予另一台手机；新的守护设备需要单独授权或配对。
检测网络上线与服务恢复不能代替给断电电视上电。

**当前手机 App 已内置手动拉起和可选后台守护。**守护默认关闭；
正常时每 60 秒检查一次，首次失败 30 秒后复核，连续两次失败才尝试 ADB 恢复，
恢复失败按 30/60/120/240 秒退避。它只检查控制后端，不因截图不可用或黑屏重启服务。
手动和自动操作都会复用相同 APK、校验升级文件并在完成后释放 ADB 连接。
手机控制服务停止时守护暂停；手机重启后仍需打开 App，并满足厂商后台运行要求。
实现边界见 [整体架构](docs/architecture.md)。
普通 App 无障碍模式的安装与授权流程见手机 / TV 对应指南，上述恢复要求针对独立 Shell 模式。

### 3. 打开控制页面并验证

在同一受控网络中打开 `http://<设备IP>:9080/`，即可使用 Web 控制页面。
开发时也可经已授权 ADB 转发访问；连接多台设备时给 `adb` 增加 `-s` 指定目标：

```sh
adb forward tcp:19080 tcp:9080
curl --fail --max-time 5 http://127.0.0.1:19080/api/v1/health
curl --fail --max-time 5 http://127.0.0.1:19080/api/v1/status
curl --fail --max-time 5 http://127.0.0.1:19080/api/v1/guide
```

确认 `controlConnected:true`；普通 App 模式还应有 `accessibilityConnected:true`，
Shell 模式则应有 `controlBackend:"adb_shell"`。
需要截图时确认网页能展示当前画面，并在设备画面改变后检查截图是否更新。
检查 `capture.available`、`capture.source` 和实际新帧；仅有健康检查通过或
兼容字段 `projectionActive:true`，不能证明控制与截图链路均正常。

## 接入 AI 客户端

让客户端先读取设备的 **`/api/v1/guide`**。该指南包含当前设备、运行版本、
能力、操作示例和结果验证规则。精确字段契约见 **`/api/v1/openapi.yaml`**。
从请求指南的地址确定 API 基地址；使用 ADB 转发时，基地址就是 `http://127.0.0.1:19080`。

| 入口 | 用途 |
| --- | --- |
| `GET /api/v1/status` | 检查控制连接、权限、采集状态及能力 |
| `GET /api/v1/apps` | 查找可启动应用 |
| `GET /api/v1/ui`、`POST /api/v1/ui/wait` | 观察控件、等待页面条件 |
| `GET /api/v1/screen/latest`、`GET /api/v1/screen/latest.jpg` | 获取截图元数据和画面 |
| `POST /api/v1/actions/*` | 启动应用、输入、手势、控件和导航操作 |

动作使用 `requestId` 去重，截图坐标操作关联 `frameId`。
服务重启后应依据 `instanceId` 丢弃旧操作上下文。收到 `202` 表示操作已提交，
还需观察页面或控件变化确认操作效果。具体超时、重试及坐标规则以在线指南为准。

## 常见限制与排查

| 现象 | 先检查什么 |
| --- | --- |
| 服务有通知，但外部连接超时 | 网络可达性、电池优化豁免、厂商后台限制；用 ADB 转发对比 |
| 手机截图来源为 `accessibility` | Android 11+ 无障碍按需截图；请求最新画面时才采集 |
| 手机截图状态显示“按需采集” | 正常状态；只有最新画面请求会触发截图和 JPEG 编码 |
| 电视空闲时帧龄增加 | 无最新画面请求时不采图；主动请求最新截图并检查新帧，控制动作不触发采集 |
| TV 按键接口返回成功，但页面没变 | 观察实际焦点和页面；部分 App 仅接受 DPAD，提交输入不代表业务完成 |
| 播放画面黑屏 | DRM / 安全窗口可能阻止捕获；结合播放控件和进度判断 |
| 手机无法解除锁屏 | 仅支持无密码锁屏；核对无障碍、锁屏显示和后台弹出权限 |
| 手机锁屏后 MediaProjection 失效 | Android 11+ 自动回退无障碍按需截图；需要该路径时重新确认授权 |
| 重启或停止服务后截图失效 | 先确认无障碍连接；MediaProjection 需重新授权；电视重新通过 ADB 启动 |

所有截图后端均由 `GET /api/v1/screen/latest*` 拉取触发；状态、健康检查和普通控制动作不采图。
并发请求合并，配置间隔内可复用刚生成的帧。Web 页面按配置间隔轮询，因此打开页面时
默认最高约 5 FPS，关闭或切到后台后不再采集。MediaProjection 空闲时解绑输出 Surface，
电视 Shell 截图线程阻塞等待请求。无障碍截图还受 Android 系统最短调用间隔限制。
截图空闲策略不会关闭 HTTP 服务。解锁请求的客户端读超时建议至少 15 秒。

## 工程导航

| 目录 / 文件 | 内容 |
| --- | --- |
| `app/src/main/java/site/gwghome/aicontrol/` | App 入口、服务、控制后端、截图与 HTTP API |
| `app/src/main/assets/web/` | 随 APK 发布的 Web 控制页面 |
| `app/src/test/` | Kotlin / JVM 单元测试 |
| `tools/` | 电视部署、实机验证及本地文档链接检查脚本 |
| `tests/integration/` | 使用本地替身的部署与 Web 集成检查 |
| `docs/` | 部署、架构、操作指南与 OpenAPI；APK 仅打包三份运行指南与 OpenAPI |

- [整体架构与代码入口](docs/architecture.md)
- [开发、构建与验证](docs/development.md)
- [贡献指南](CONTRIBUTING.md)
- [源码仓库](https://github.com/gengwenguan/ai-control-agent)、
  [问题反馈](https://github.com/gengwenguan/ai-control-agent/issues)
- [手机 AI 指南](docs/ai-guide.md)、[电视 AI 指南](docs/tv-guide.md)
- [API 契约](docs/openapi.yaml)、[持续拖动](docs/drag-guide.md)
- [电视服务详细架构与恢复](docs/tv-service-architecture.md)
- [统一设备证书管理设计](docs/design/unified-certificate-service.md)
- [开源发布准备清单](OPEN_SOURCE_CHECKLIST.md)

开发阶段的原始实机报告、日志和截图已移到仓库外的私有归档。
新的运行证据也应保存在仓库外；文档中的图片仅保留经过检查的部署示例。

## 授权状态

源码已托管到 GitHub，**目前尚未添加 `LICENSE`**。许可证与第三方许可仍待维护者核对；
公开访问源码不表示已经采用 MIT 或 Apache-2.0。
