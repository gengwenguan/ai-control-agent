# 手机远控域名与 HTTPS 的可选增强设计

更新日期：2026-12-08。状态：已部署 MI6 并通过同机接入与真实 HTTPS 验证。适用 ai-control-agent 手机模式，以及同一家庭公网 `/64` 内的其他设备接入。证书管理使用独立专用 Token，不复用 HTTP 代理或 QQ 凭据。

## 用户只填写三项

在首页“可选增强”增加“域名与 HTTPS”，提供状态和配置入口。未配置时不影响既有控制、截图和局域网 HTTP 9080；不把证书配置作为首次启动或无障碍就绪的前提。

| 填写项 | 文档示例 | 说明 |
| --- | --- | --- |
| 证书管理服务地址 | `https://hub.example.com:8443` | Hub 的 HTTPS 地址，包含端口；不是远控自己的 9080 地址 |
| 证书管理 Token | `<从 Hub DDNS 页面复制的专用 Token>` | 只用于信息读取和证书同步，不使用管理员密码或代理/QQ Token |
| 子域名标签 | `phone-02` | 用户只填主域前的一段；主域后缀由 Hub 返回，例如 `.example.com` |

子域名标签使用 1–63 个 ASCII 字母、数字或连字符，不能以连字符开头/结尾，不输入点或完整 URL。主域是 Hub 配置的管理域，不固化在 APK，也不从 Hub URL 按字符串截取。

配置页显示只读预览：`phone-02.example.com`、检测到的稳定 IPv6、HTTPS 9443 地址和证书状态。取得 Hub 信息之前，后缀显示“连接 Hub 后自动获取”，无需用户另填主域。

操作收敛为“保存并启用”，已配置后可“停用”。停用只停止本机证书同步及 9443，保留本地私钥/证书和原 HTTP 控制；Hub 登记和 DNS 清理由 Hub 管理页处理。

## 程序内部获取和保存的数据

| 内部项 | 来源与用途 |
| --- | --- |
| `base_domain` | 从受 HTTPS/Token 保护的 Hub 信息接口读取 |
| 完整 `domain` | `子域名标签 + "." + base_domain`，用于 CSR SAN 和同步请求 |
| `device_id` | 首次生成并持久保存；同机接入满足下述条件时复用 Hub 设备 ID |
| `service_id` | 应用固定为 `ai-control` |
| 当前 IPv6 与 `/64` 前缀 | Android 系统网络信息；用户不手工填写 |
| `ipv6_iid` | 已选稳定 IPv6 的后 64 位，自动提交 |
| TLS 私钥、CSR | 本地生成并保存在 App 私有存储，私钥不上传 |
| 证书链、安装版本、修订号 | 同步响应及本地实际安装结果，供恢复和幂等处理 |

用户配置中的子域名是标签，网络协议仍提交完整 `domain`。不能用仅包含 `phone-02` 的 CSR 申请 `phone-02.example.com`。

## 自动读取 Hub 信息

为支持只填子域名，在原同步接口之外增加一个只读信息接口：

```http
GET /api/v1/device-services/info
Authorization: Bearer <证书管理 Token>
```

```json
{
  "protocol_version": 1,
  "base_domain": "example.com",
  "hub_device_id": "hub-phone",
  "hub_ipv6": "2001:db8:1234:5678::101",
  "ipv6_prefix": "2001:db8:1234:5678::/64"
}
```

IPv6 使用文档地址。Hub 暂无可用地址时，两个 IPv6 字段可为 null，主域信息仍可返回；客户端显示等待网络，不向 DNS 写入拼凑地址。

接口仅返回域名与网络元数据，不返回 Token、私钥、DNSPod 凭据或管理员信息。与 `POST /api/v1/device-services/sync` 一起使用 HTTPS + 专用 Bearer；管理员概览、Token 重置、停用/删除继续使用管理员会话。

这一只读查询让程序取得生成 CSR 所需的完整域名，避免硬编码管理主域，也不向同步接口塞入“无 CSR 的预登记”分支。用户无需手动执行查询。

流程为：保存配置 → 读取 Hub 信息 → 拼接完整域名并检测地址 → 本地生成 CSR → 调用原 sync → 安装证书并报告结果。登记、领取和安装报告仍由同一个同步接口完成。

## IPv6 自动发现与变化处理

Android 通过 `ConnectivityManager`、`LinkProperties`、`LinkAddress` 获取接口、地址、前缀和地址标记；使用正常系统 API，不要求 root 或执行 shell 命令。当前远控已有 `NetworkInterface` 公网地址枚举，但它只判断全局单播类型，不能直接把其中第一个地址视为稳定 DDNS 地址。

实现时增加正常权限 `ACCESS_NETWORK_STATE`，不产生运行时授权弹窗。按支持的 API 级别选择网络回调，读取地址标记并验证 minSdk 22；不调用隐藏 API。

自动选择策略：

1. 在启用网络上寻找 `/64` 全局单播 IPv6，排除回环、链路本地、ULA、组播、临时、过期和未完成 DAD 的地址。
2. 优先保留仍可用的原选地址；有多个候选时优先使用与 Hub 前缀相同的 Wi-Fi/以太网地址。
3. 校验所选前缀与 Hub 的家庭 `/64` 一致，再取后 64 位 IID。没有匹配候选时显示“等待可用公网 IPv6 / 当前网络不匹配”，保持基础控制。
4. 地址和网络变化通过事件触发重新检查和同步，按现有修订号更新 IID，不因 IP 变化重新签发。

网络信息获取不会让 IPv6 永久固定。程序选择稳定地址、监测其变化并更新 Hub，不能把临时隐私地址长期当作固定 IID。

Hub 仍按“自身当前前缀 + 设备 IID”维护 AAAA。首版不覆盖移动网络或异地网络中不同 `/64` 的设备；那些设备后续需要完整 IPv6 上报与独立地址维护路径。

## 同机与其他机器使用同一配置方式

其他手机也只填写三项，使用自己的子域名标签，例如 `phone-02`、`phone-03`；设备 ID、地址、IID、私钥和 CSR 自动生成或读取。

同机 ai-control-agent 可以填写 Hub 已有子域标签，例如 `hub`。程序读取 Hub 信息后，若确认 `hub_ipv6` 属于本机已分配且可用的稳定地址，就复用 `hub_device_id` 和该地址 IID，以固定的 `service_id = ai-control` 接入。此识别只用于设备归属和 DNS 引用，不代替专用 Token 鉴权。

这样同机也无需用户复制设备 ID 或手填 IID。Hub 自用服务与远控共享域名和 AAAA，分别监听 8443、9443，私钥和证书分别管理。其他机器请求已被 Hub 或另一设备占用的域名时，应报告冲突，不能覆盖现有解析。

## 可选增强中的状态

状态应覆盖“未配置”“等待 Hub”“等待公网 IPv6”“申请中”“HTTPS 已生效”“凭据失效”“同步失败但现有证书可用”。

绿色状态表示有效证书已经加载且本地 HTTPS 监听正常，不把“请求已提交”表示为 HTTPS 已生效，也不承诺外部网络可达。主状态卡继续只汇总原控制服务和必需无障碍能力。

保存配置后自动完成信息读取、登记、领取和续期同步，不增加“生成 CSR”“手动注册”“手动安装”“手动续期”等按钮。启动先加载本地有效证书；Hub 离线时保留业务，401 等待用户更新 Token，网络错误按退避重试。

## Hub DDNS 页面对应说明

DDNS 页同时提供“App 填写用的 Hub HTTPS 地址”和完整同步 API URL，明确两者用途。接入说明使用上述三字段，主域来源于 info；设备无需填写完整域名或 IPv6。

信息路由与同步路由分别独立注册，不能按整个路径前缀跳过鉴权。兼容元数据缓存，Hub 不可达时仍可显示此前确认的域名预览；更换 Hub 地址后重新获取主域，不猜测或沿用另一 Hub 的主域。

## 验证与依据

实施时验证：三字段完成首次接入、主域自动读取、CSR 完整 SAN、同机设备 ID 归属、域名冲突、IPv6 地址筛选和变化、不同 `/64` 明确拒绝、Token 隔离，以及配置失败不影响基础控制。原证书匹配、去重、续期、安装及热更新验证仍适用。

源码依据：[可选增强构建](../../app/src/main/java/site/gwghome/aicontrol/MainActivity.kt)、[现有地址枚举](../../app/src/main/java/site/gwghome/aicontrol/DeviceAddresses.kt)、[Hub Android 网络桥](https://github.com/gengwenguan/camera-hub/blob/unified-device-certificates/android/app/src/main/java/site/gwghome/camerahub/HardwareBridge.kt)、[Hub 稳定地址筛选](https://github.com/gengwenguan/camera-hub/blob/unified-device-certificates/src/ddns.rs)。

Android 官方 [LinkAddress](https://developer.android.com/reference/android/net/LinkAddress) 定义地址、前缀长度、地址标记与 scope，并提供相应读取方法。

页面、ACCESS_NETWORK_STATE、客户端和 HTTPS 9443 已接入，状态接口增加只读 `https` 对象，
不返回配置、Token、CSR 或私钥。新连接使用当前 SSLContext，共用原控制后端和去重缓存。
本机 `files/device-certificates/state.json`、`key.json` 为私有状态；停用保留密钥与证书缓存，
Hub 登记由管理员清理。旧 Android 系统缺少公开 CA 根时同步或安装会失败，不能关闭证书校验。

本地 assembleDebug/lintDebug 和 65 项 JUnit 通过。
MI6 Android 9 已部署 0.1.44：实际可选增强表单完成三字段配置，自动识别同机 Hub 地址与设备 ID，
DNS-01 签发、完整链安装、受信任 9443 握手和 Hub 安装回执通过。
TLS 叶证书公钥匹配本机私钥，与 Hub 8443 公钥不同；HTTP/HTTPS 的 instanceId 和同 requestId
动作响应一致，基础 HTTP 与无障碍控制保留。

实机发现 Android 9 批量 PEM 解析只返回叶证书，现已改为逐个 CERTIFICATE 块解析；
仍验证全部证书的有效期、链摘要、公钥、域名和系统 CA 信任，没有放宽校验。
手机异机接入、地址前缀实际变化、断电恢复和到期续期仍待后续验收。
完整背景见 [统一接入契约](unified-certificate-service.md)。
