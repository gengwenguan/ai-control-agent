# camera-hub 统一证书管理

更新日期：2026-12-08。状态：三仓实现及续期反馈修正已部署，手机同机 HTTPS 与摄像头 HTTPS/WSS 接入通过实机验证。本文描述当前 info/sync 契约；
旧版分离登记、领取和回执的四接口设计已被替换。
接入取舍见 [方案复核](unified-certificate-integration-options.md)，手机操作见
[三字段配置](phone-domain-https-onboarding.md)。

## 范围和职责

全部设备位于家庭同一公网 IPv6 `/64`。Hub 复用自身前缀探测与 DNSPod API，
自动维护设备稳定 IID 对应的 AAAA。不同网络设备的完整 IPv6 上报不在首版范围。

设备生成并持有自己的 TLS 私钥，提交签名有效、SAN 完整匹配目标域名的 CSR。
Hub 通过 ACME DNS-01 代为签发，只返回证书链；续期复用已持久保存的 CSR。
域名和公钥未变时，IP/IID 变化只更新 DNS，不重新签发。
浏览器直接连接设备，Hub 离线时已有有效证书继续使用。

Hub 自用证书仍走进程内 `CertificateService`，自行生成私钥、取得首张证书并启动 HTTPS；
外部 CSR 任务不替代该启动路径。设备同步复用 Hub HTTPS 监听，示例端口 8443。
普通手机远控另开 9443；camera-rust 沿用原 HTTPS/WSS 端口。

## 凭据与入口

全部设备共用一份**专用证书管理 Token**。它与 HTTP 代理、QQ 和管理员会话独立，
不增加每设备 Token、配对、签名鉴权或 mTLS。`device_id/service_id` 仅作索引；
持有共享 Token 的客户端报告不能证明设备身份或外部网络可达。

Token 首次初始化随机生成并原子保存，刷新页面、重启和功能启停不更换。
仅管理员显式重置；重置后设备更新 Token 并保存，已有证书不受影响。
鉴权比较随机值的 SHA-256 摘要，使用常数时间比较。

DDNS 页是统一入口，展示 Hub HTTPS 地址、完整同步 URL、专用 Token、复制/重置、
服务概览和启用/暂停/删除。没有新增顶级导航。

| 路由 | 权限与用途 |
| --- | --- |
| `GET /api/v1/device-services/info` | HTTPS + 专用 Bearer；只读主域、设备和网络元数据 |
| `POST /api/v1/device-services/sync` | HTTPS + 专用 Bearer；登记、领取和安装报告 |
| `GET /api/v1/device-services` | HTTPS + 管理员会话；概览与 Token，禁止缓存 |
| `POST /api/v1/device-services/token` | HTTPS + 管理员会话；显式重置 Token |
| `POST /api/v1/device-services/manage` | HTTPS + 管理员会话；`device_id/service_id/action`，action 为 enable、disable、delete |

按具体路由检查权限，不开放整个路径前缀。Cookie、代理/QQ Token 不能代替设备 Bearer，
设备凭据不能调用管理接口。日志和设备公开状态不包含 Token 或私钥。
**远控 9080/9443 仍无调用者鉴权**；这里的 Token 只认证设备到 Hub。

## 用户配置与自动身份

各客户端只填写 Hub HTTPS origin、专用 Token 和子域名标签。
标签为 1–63 个字母、数字或连字符，首尾不能是连字符。
主域只从受保护 info 获取，不从 Hub URL 截取或固化真实家庭主域。

```json
{
  "protocol_version": 1,
  "base_domain": "example.com",
  "hub_device_id": "hub-device",
  "hub_ipv6": "2001:db8:1234:5678::101",
  "ipv6_prefix": "2001:db8:1234:5678::/64"
}
```

网络字段可以为 null；这时客户端等待网络，不合成地址。
手机通过 `ConnectivityManager/LinkProperties/LinkAddress` 读取地址、前缀和标记，
新增正常权限 ACCESS_NETWORK_STATE，无需 root、隐藏接口或运行时弹窗。
camera-rust 使用 Linux 地址信息。两个新客户端均排除临时、DAD 失败、已弃用、
仍带 TENTATIVE 的地址、非 `/64` 和非全局单播地址。Hub 已有前缀探测保留原 optimistic
可用地址规则；客户端需等本机 DAD 完成后才登记，不把地址标记差异当成固定 IID。

优先保留可用原地址，候选必须匹配 Hub `/64`。若 Hub 稳定地址确实分配在本机，
优先选择该地址并复用 Hub device_id/IID，否则使用本机持久随机 ID。
服务 ID 固定：手机为 `ai-control`，camera-rust 为 `camera`。
同机可共享域名/AAAA，两个进程分别保管私钥，分别申请匹配公钥的证书。

## 同步请求与修订

```json
{
  "protocol_version": 1,
  "device_id": "phone-02",
  "service_id": "ai-control",
  "domain": "phone-02.example.com",
  "ipv6_iid": "0000:0000:0000:0102",
  "csr_pem": "<完整 PKCS#10 PEM>",
  "registration_revision": null,
  "installed_version": null,
  "last_installation": null
}
```

首次登记 revision 为 null，后续保存响应中的 registration_revision。
正常重复同步不新增服务或订单；CSR 原文可变化，缓存匹配用其 SPKI。
域名、公钥或 IID 变更必须携带当前修订；不匹配返回 409：

```json
{
  "error": "revision_conflict",
  "registration_revision": 2,
  "domain": "phone-02.example.com",
  "ipv6_iid": "0000:0000:0000:0102"
}
```

客户端保存当前修订，再重新读取本机实际地址后同步目标，不把响应中旧 IID 回写成本机地址。
一个已登记服务正确修改设备 IID 时，Hub 在同一事务更新同设备其他服务的 IID 和修订。
新服务不能无修订覆盖已有设备的不同 IID。域名/公钥变更使原目标证书和订单失效；
旧订单结果不能覆盖新登记。

CSR 签名必须有效，只有一个 DNS SAN，完整匹配主域下一个标签。
不同设备占用同域名、已有手工解析 IID 不匹配、异机引用 Hub 自用域名均拒绝，
不先改 DNS 再返回冲突。

## 响应、版本和安装报告

尚未签发返回 202、Retry-After、DNS/证书状态。
有效证书返回 200：

```json
{
  "protocol_version": 1,
  "registration_revision": 1,
  "domain": "phone-02.example.com",
  "dns": {"state": "synced", "address": "2001:db8:1234:5678::102"},
  "certificate": {
    "state": "ready",
    "version": "sha256:<链摘要>",
    "changed": true,
    "chain_pem": "<完整 PEM 链>",
    "not_after_epoch": 0,
    "renew_at_epoch": 0
  },
  "retry_after_seconds": 3600,
  "management": {
    "state": "scheduled",
    "error": null,
    "error_kind": null,
    "retry_at_epoch": 0
  }
}
```

时间字段为 Unix 秒，上例 0 仅表示字段类型。版本为 `sha256:` 加
`每张证书的四字节大端 DER 长度 + DER` 的 SHA-256，按链顺序计算；
PEM 换行不影响摘要。没有 ETag/304 或单独领取接口。
`changed` 比较设备报告的 installed_version，false 时省略 chain_pem。
`certificate.state` 只表示当前证书材料是否有效；`management` 独立报告签发或续期任务，
错误类别为 `temporary`、`configuration` 或 `rate_limited`。有效旧证书仍可返回 200/ready，
同时携带续期错误和下一次尝试时间，客户端展示异常但保留现有有效 HTTPS。
未签发时沿用 `certificate.error` 兼容旧客户端。`retry_after_seconds` 与 HTTP Retry-After
一致：首次等待通常 30 秒，签发失败后跟随真实退避（设备最长一天一次）；
持有有效证书时仍最多一小时同步一次。配置和稳定地址变化可提前唤醒设备。

设备校验 CA 信任、完整域名、有效期、公钥与版本，构建候选 TLS 上下文，
保留旧证书直到新链成功激活并保存。新连接使用新上下文，业务后端不重启。
安装后同一请求上报：

```json
{
  "installed_version": "sha256:<实际生效版本>",
  "last_installation": {
    "attempted_version": "sha256:<刚尝试版本>",
    "ok": true,
    "error_code": null
  }
}
```

实际请求仍有完整登记/CSR 字段。失败保持原生效版本，报告 ok=false，退避重试；
不连续领取、失败、立即报告形成忙循环。相同版本但本地上下文丢失时重新领取链。
启动优先恢复有效本地证书；网络错误重试，401 等待用户更新配置。
旧证书过期后不再作为有效 HTTPS 服务提供。Android 使用系统 CA，
旧系统根证书缺失时不能通过关闭验证解决。

其他状态：403 service_disabled 表示管理员暂停，409 表示域名/修订冲突，
503 表示 Hub 的 DDNS 或自动续期尚未配置。
客户端成功/安装回执不能代替真实 DNS、TLS 握手或外部可达性验收。

## 缓存、续期与 DNS 引用

缓存必须同时匹配 device_id、service_id、domain 和 CSR SPKI。
Hub 自用证书不能直接配另一进程的独立私钥。
登记、CSR、指纹、证书、订单 URL/目录、修订和安装报告原子持久保存；
外部登记文件不保存设备私钥。

外部签发与自用签发串行执行，复用 ACME 账号与 DNSPod；
恢复进行中的订单，不重复创建。后台为已保存 CSR 续期，设备离线不阻止申请。
普通失败从配置的初始间隔指数退避，加入不超过 20% 的正向抖动，最高一天；
明确凭据/权限错误至少等待一小时。CA 返回的 Retry-After 优先作为最低等待时间，
可能超过一天。连续失败计数、类别和重试时间持久保存，成功后清零。
修改配置或恢复证书管理重置退避；普通设备同步不会绕过 Hub 的退避。

AAAA 为 Hub 当前 `/64` 前缀加设备 IID，自动记录保存在 managed_records。
删除最后一个服务引用才清理自动解析，失败使用已有删除日志重试；
已有手工记录不被收养或误删。暂停保留登记和解析，阻止同步和续期。
删除前先停客户端。带旧修订号的已删除登记通常返回 409；重新配置的设备仍可能登记。
存在任何登记时禁止更换管理主域，包含只引用手工记录的情况。
登记与 DDNS 保存共用锁和一致锁顺序，避免主域与服务关系竞争。

## 客户端、迁移与本地验证

手机入口在可选增强，停用停止本机同步和 9443，保留本地密钥/证书与 HTTP；
Hub 清理由管理员操作。HTTPS 共用已有 ControlHttpServer 的后端、instanceId、动作锁、
requestId 缓存和截图状态。TV/独立 Shell 首版不提供此增强。

camera-rust 在 Web 设置提供三字段；新客户端不把 Token 放进媒体 WebSocket。
首次保存 CSR 配置后锁定本机私钥并永久停止旧 key 包接收，停止同步也不恢复旧下发。
能读取原 bundle.json 时复用本机旧 key。未迁移设备仍保留旧协议；
Hub 中进入 CSR 管理的域名停止旧 key 下发。真实握手验收后再清理外部旧私钥缓存。

当前本地检查：Hub/camera-rust host cargo check，Hub 19 个登记与 DNS 用例、
camera-rust 11 个 Rust 用例和 3 个 Web 表单用例通过；Android assembleDebug/lintDebug 通过。
Android 12 个 JUnit 用例已生成，按移动端默认流程未编译、未运行。
MI6 已部署 Hub 0.5.32 和手机远控 0.1.43；实测专用 Bearer 与管理员路由隔离、明文拒绝、
同机稳定 IPv6/设备 ID 自动识别、真实 DNS/ACME 签发、独立远控公钥、9443 受信任握手、
HTTP/HTTPS 共用后端与动作去重，以及 Hub 安装回执通过。
Android 9 的批量 PEM 解析曾仅返回叶证书，已改为逐张解析，并在实机完整链与系统 CA 校验后复验成功。
摄像头 ARM 版本已部署并保留原配置和本机私钥；新证书安装及 Hub 回执通过，
443、8444、8445 的受信任 TLS 证书均与安装链一致，WSS 实况与音频收到媒体数据。
摄像头进程重启恢复三字段配置和原有效证书，随后正常完成新 CSR 签发及热更新。
首次 CSR 被 CA 拒绝：rcgen 默认 CN 为 `rcgen self signed cert`，虽然 DNS SAN 正确，
该 CN 不是合法域名。已将 CN 设置为同一目标域名，相关 CN/SAN/公钥回归与实机签发复验通过。
本轮复用现有 AAAA；新自动记录增删、实际断电恢复、到期续期和前缀变化仍未实机验收。
原始报告留在仓库外，源码与设备凭据/运行状态分别管理。

三仓保持本地编辑构建验证；只有用户要求提交时才同步明确文件清单到 MI6，
在对应仓库提交推送，本地从 origin 拉取。部署验证范围见
[三端部署记录](../research/certificate-fixes-deployment-20261208.md)，提交状态以 Git 历史为准。

## 依据

- [Hub 接口与部署](https://github.com/gengwenguan/camera-hub/blob/unified-device-certificates/docs/deployment/unified-device-certificates.md)
- [Hub 登记实现](https://github.com/gengwenguan/camera-hub/blob/unified-device-certificates/src/device_services.rs)、
  [签发实现](https://github.com/gengwenguan/camera-hub/blob/unified-device-certificates/src/certificates.rs)
- [camera-rust 接入](https://github.com/gengwenguan/libmaix/blob/unified-device-certificates/examples/camera-rust/docs/device-certificates.md)
- [Android 客户端](../../app/src/main/java/site/gwghome/aicontrol/certificates/DeviceCertificates.kt)、
  [HTTPS 监听](../../app/src/main/java/site/gwghome/aicontrol/server/ControlHttpsServer.kt)
- [RFC 8555 CSR finalization](https://www.rfc-editor.org/rfc/rfc8555.html#section-7.4)、
  [instant-acme finalize_csr](https://docs.rs/instant-acme/0.8.5/instant_acme/struct.Order.html#method.finalize_csr)
- [Android LinkAddress](https://developer.android.com/reference/android/net/LinkAddress)
