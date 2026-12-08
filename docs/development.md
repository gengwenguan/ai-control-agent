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

新增 `certificates/CertificateProtocolTest.kt` 覆盖配置、地址归属、CSR 签名/SAN、
CA 信任、域名/公钥/版本与过期证书。当前按移动端默认流程只生成，未编译或运行；
APK assemble/lint 通过不代表单测或真实签发链路已经验收。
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
```

Windows 对应使用 `.venv\Scripts\python.exe`。
这些检查启动本地 HTTP 替身并验证真实 Web 资源的重启、拖动竞争和按需截图状态，
不会操作真实设备。Linux 上 Chromium 还可能需要系统依赖，按 Playwright 的安装提示配置。

`web_multitouch.py` 通过 Chromium 多点触摸事件验证三指/五指增减、十指上限、
短暂第二指点击、移动合并、取消、退出释放、旧单指协议兼容，
以及累计按下限额、服务端拒绝时保留已有触点和无限额后端的反复换指。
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
| `tools/validate_phone_unlock.py` | 唤醒解锁及可选 MIUI 权限检查 |
| `tools/validate_phone_setup.py` | 首次部署 UI 与系统授权流程 |
| `tools/validate_service_instance.py` | 服务实例与重启上下文检查 |
| `tools/validate_tv_adaptive.py` | 电视按需截图、空闲零采集及并发合并 |

部分脚本会导航页面、启动 / 停止服务、触发系统授权或唤醒设备，适合专用测试设备。
本地集成检查通过不能代替这些实机行为验证。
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
