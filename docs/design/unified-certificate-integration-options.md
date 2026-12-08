# 统一证书管理接入方案复核

更新日期：2026-12-08。状态：三仓实现及续期反馈修正已部署，手机同机 HTTPS 与摄像头 HTTPS/WSS 接入通过实机验证。范围：同一家庭 `/64` 内的 camera-hub、ai-control-agent 和 camera-rust。使用独立的证书管理 Token，与 HTTP 代理、QQ 推送分别管理。

## 推荐结论

继续采用 **设备本地私钥 + Hub 代签 CSR**，将设备接入改为 **一个低频 HTTPS 同步接口**。中心承担 ACME、DNS 和续期，设备承担本地密钥、领取和 TLS 热更新。

鉴权收敛为一份专用证书管理 Token，全部接入设备共用；不增加每设备 Token、配对或 mTLS。在 DDNS 页面展示独立接口 URL、Token、功能说明和接入示例。此前复用代理 Token 的建议撤回，代理和 QQ 的现有行为不需要为此改动。

前一版设计把登记、领取、回执、删除拆成四个设备接口，职责清晰，但当前家庭规模没有必要让每个客户端实现全部接口。可以把前三项合并；暂停和删除留给 Hub 管理页面。接口合并不会减少缓存匹配、签发去重或 DNS 所有权等必要规则。

最新用户配置收敛为 **Hub HTTPS 地址、证书管理 Token、子域名标签**。应用先自动读取 Hub 的管理主域，再拼接完整域名生成 CSR；IPv6、IID、设备 ID 和 CSR 都在内部获取。新增只读 `GET /api/v1/device-services/info`，登记/领取/报告仍通过一个 sync。详见 [可选增强中的三字段配置](phone-domain-https-onboarding.md)。

当前实现采用单同步接口；[详细契约](unified-certificate-service.md) 已更新为当前路由、字段、DNS、热更新与迁移规则。本页保留选型依据。

## 候选方案比较

下表的改造判断基于当前源码和职责划分，不是耗时或性能测量。设备管理统一采用独立的证书管理 Token；鉴权不是这些架构方案的选型分歧。

| 方案 | 设备 TLS 私钥归属 | Hub 停机后的设备 HTTPS | 接入改造 | 对当前目标的适配 |
| --- | --- | --- | --- | --- |
| 本地私钥 + CSR 同步 | 仅设备保管 | 本地证书有效期内可直连 | HTTPS 客户端、CSR、本地安装 | 推荐；保留独立业务入口，中心统一管理 |
| Hub 生成并下发证书包 | Hub 与设备都保管 | 本地证书有效期内可直连 | HTTPS 客户端、证书包安装；V831 已有安装基础 | 设备端代码更少，但中心持有全部设备私钥 |
| Hub HTTPS 反向代理 | 浏览器入口 key 在 Hub；设备可保留 HTTP | 经 Hub 的 HTTPS 入口不可用 | Hub 增加代理与路由，设备无需为此新增 TLS | 适合统一业务入口；当前要求设备直连时增加中心依赖 |
| 各设备独立 ACME 客户端 | 仅设备保管 | 本地证书有效期内可直连 | 各端维护 ACME 账号、订单、挑战与续期 | 标准协议可用，但重复现有 Hub 能力，管理更分散 |

独立 ACME 客户端不必一定持有 DNSPod 凭据，也可以通过 Hub 的 DNS 挑战代理；但这又增加一套 DNS 挑战接口和设备端 ACME 状态机。ACME 的订单/授权/CSR 过程属于协议本身。<a href="#options-source-3">[cite:3]</a> 对这两个设备应用，直接复用 Hub 已有 `finalize_csr()` 能力更集中。<a href="#options-source-4">[cite:4]</a>

如果目标改成“设备端最少代码，接受中心保存所有私钥”，第二项确实更省。它并非不可用；当前长期方向包含多设备、本机独立密钥和独立业务服务，因此优先选择 CSR。

不建议为这两个应用再部署独立的设备证书 daemon、通用 SDK 服务或自建 ACME 协议服务器。当前 Rust/Kotlin 各自需要很薄的客户端和平台 TLS 安装适配，增加一个常驻组件会带来部署和生命周期工作。未来同一设备有大量服务时再评估本机证书代理。

## 单同步接口

```http
POST /api/v1/device-services/sync
Authorization: Bearer <证书管理 Token>
Content-Type: application/json
```

```json
{
  "protocol_version": 1,
  "device_id": "phone-01",
  "service_id": "ai-control",
  "domain": "phone-01.example.com",
  "ipv6_iid": "0000:0000:0000:0101",
  "csr_pem": "<完整 PKCS#10 PEM CSR>",
  "registration_revision": null,
  "installed_version": null,
  "last_installation": null
}
```

`device_id` 持久自动生成或复用已有配置，`service_id` 由应用固定。同机多服务复用设备 ID；IID 从设备实际稳定地址获取。用户只填写 Hub HTTPS 地址、证书管理 Token 和子域名标签，程序通过 info 取得主域并组成请求中的完整 `domain`。

首次登记后，客户端保存响应中的 `registration_revision`。域名、公钥或 IID 变更时沿用原稿的修订号冲突保护，正常同步不需要用户管理该字段。CSR 始终随同步发送，缓存匹配按 SPKI，而不是 CSR 原文；这避免首次请求与后续请求分成两套参数规则。

服务端依次完成：

1. 强制 HTTPS，校验证书管理 Token；不接受代理/QQ Token、Cookie 或明文 HTTP 代替。
2. 验证域名范围、CSR 签名和 SAN、公钥及稳定 IID。
3. 自动创建或核对登记，确保 DDNS 需求存在。
4. 记录客户端报告的安装结果；只有报告版本与当前版本相同，才能显示“当前证书已安装”。
5. 有当前目标的有效证书就返回结果；没有则合并到现有签发任务并返回 202。

HTTP POST 在通用 HTTP 语义中不保证幂等，本接口的**业务操作**必须幂等：同设备、服务、域名和公钥重复请求不会新增登记或重复创建 ACME 订单。安装回执时间变化也不能被当成重新签发条件。

### 响应与领取

证书未就绪：返回 `202`、`Retry-After`、DNS 状态及签发任务状态，设备仍调用同一接口等待。恢复性错误按退避重试；缺少 Hub 配置等不可推进错误返回明确错误，不伪装成一直签发中。

有有效证书：返回 `200`，例如：

```json
{
  "protocol_version": 1,
  "registration_revision": 1,
  "domain": "phone-01.example.com",
  "dns": {
    "state": "synced",
    "address": "2001:db8:1234:5678::101"
  },
  "certificate": {
    "state": "ready",
    "version": "sha256:<规范化证书链摘要>",
    "changed": true,
    "chain_pem": "<完整 PEM 链>",
    "not_after_epoch": 0,
    "renew_at_epoch": 0
  },
  "retry_after_seconds": 3600
}
```

示例中的尖括号字段需替换，IPv6 使用文档地址；两个时间字段是 Unix 秒，0 为类型占位。

`changed` 表示返回证书版本与请求的 `installed_version` 不同；不等于本次刚签发。相同版本返回 `changed: false` 并省略 `chain_pem`，仍返回必要的状态和下一次同步建议。不再另加 GET、ETag 或 304 分支。

链版本定义及公钥验证沿用原详细设计。Hub 从不在新接口返回设备私钥；IP/IID 变化不改变证书版本。

### 安装结果

设备收到新链后验证并原子切换，再用同一接口报告：

```json
{
  "installed_version": "sha256:<当前实际生效版本>",
  "last_installation": {
    "attempted_version": "sha256:<刚尝试的版本>",
    "ok": true,
    "error_code": null
  }
}
```

这是上一请求中两个字段的更新示例；实际请求仍包含完整登记及 CSR 字段。

安装失败时 `installed_version` 保持旧生效版本，`last_installation.ok` 为 false。报告失败不清空有效旧证书、不新建 ACME 订单。客户端对报告响应不立即再次进入安装循环，失败安装按计划退避再尝试，避免无限“领取—失败—报告—再领取”。

Hub 返回的新版本、设备报告的生效版本、最后安装尝试分别记录。证书管理 Token 在设备间共用，这些仍是客户端报告，须真实 HTTPS 握手验收；不能把回执当成网络可达证明。

### 暂停与删除

设备仅实现同步；Hub 管理页负责暂停、删除及 DNS 引用清理，继续使用已有管理员登录。

暂停服务时保留停用记录，使其同步请求返回 `403 service_disabled`，停止续期。删除前先停止客户端或清除设备的 Hub 配置，避免仍运行的客户端再次自动登记。共享/手工 DNS 引用保护和删除失败重试仍沿用原稿；不因精简接口而省去。

## DDNS 页面的接入入口

在现有 DDNS 页的地址预览下增加“设备接入与证书管理”区域，沿用 QQ 页“外部程序推送”的 URL、Token、复制按钮与示例风格，不新增导航页。

| 首版内容 | 展示与操作 |
| --- | --- |
| HTTPS 同步接口 | 只读完整 URL、复制地址；使用已配置的 Hub TLS 域名与端口 |
| 证书管理 Token | 持续保存、显示/复制、显式重置；首次初始化自动生成 |
| 功能说明 | 自动登记、维护 AAAA、CSR 签发、缓存领取、后台续期和本地热更新 |
| 接入说明 | 必填字段、请求头、JSON 示例、200/202 处理、安装报告与凭据失效处理 |

HTTPS 未准备好时显示“Hub HTTPS 尚未就绪”，不生成一个看似可用的 HTTP 接入地址。基础 DNS/ACME 配置尚缺时显示缺项提示；不能仅因页面有 URL 就表示后端已可签发。

建议功能文案：

> 设备通过 HTTPS 提交本机 CSR 和稳定 IPv6 后 64 位，Hub 自动登记服务、维护 DNSPod AAAA 记录并申请证书。已有匹配的有效证书时直接返回缓存；接近到期由 Hub 后台续期。TLS 私钥由设备本地保管。

建议鉴权文案：

> 用于设备接入和证书同步。重置后需更新设备中的 Token；已安装证书仍可使用至到期。

页面给出以下接入顺序：

1. 在设备“可选增强 → 域名与 HTTPS”中填写 Hub HTTPS 地址、证书管理 Token、子域名标签。
2. 程序自动调用 info 获取主域和网络信息，生成完整域名和本地私钥/CSR，发送 `POST /api/v1/device-services/sync`。
3. 返回 200 时安装有变化的证书链；返回 202 时按 `Retry-After` 重试同一接口。
4. 通过同一接口报告实际生效版本；后续低频同步，无需手工领取或续期。

复制示例默认使用 `$CERTIFICATE_TOKEN` 变量和上文 JSON 字段，不将 Token 拼进 URL，也不提供含设备私钥的示例。字段说明注明 `device_id`、`service_id` 是索引，`domain` 必须与 CSR SAN 一致，`ipv6_iid` 必须对应设备实际稳定地址。

管理员页面使用已有登录会话，设备同步使用独立 Bearer。当前 API 为：

| 方法与路径 | 权限与用途 |
| --- | --- |
| `GET /api/v1/device-services` | 管理员会话 + HTTPS；返回接入 URL、Token 配置及服务概览 |
| `POST /api/v1/device-services/token` | 管理员会话 + HTTPS；重置专用 Token |
| `GET /api/v1/device-services/info` | 专用 Bearer + HTTPS；返回管理主域、Hub 设备 ID 与网络元数据 |
| `POST /api/v1/device-services/sync` | 专用 Bearer + HTTPS；设备登记、同步和安装报告 |
| `POST /api/v1/device-services/manage` | 管理员会话 + HTTPS；启用、暂停和删除登记 |

不要给整个 `/api/v1/device-services/` 前缀统一安装 Bearer 后再顺带开放 Token 管理。按具体路由分组：info/sync 只接受证书 Token，管理路由只接受管理员会话。返回明文 Token 的概览使用 `Cache-Control: no-store`，日志不记录其内容。

Token 配置独立原子保存，可沿用 QQ 的 `32 字节随机值 + SHA-256 摘要 + 常数时间比较` 模式；保存原值支持管理员复制，摘要用于校验。刷新页面、重启或启停任务不换 Token，仅明确重置更换。不把它存成现有 DDNS 表单字段，避免普通 DNS 保存覆盖凭据。

已登记服务的暂停/删除和状态展示按原管理设计接入；首版界面重点为上述接入区域，后端仍需完整的登记、DNS、CSR、缓存和续期能力。

## Hub 同机的 ai-control-agent 如何接入

当前 ai-control-agent 与 camera-hub 即使安装在同一手机，仍是两个独立 Android App。统一方案把 ai-control-agent 作为同机证书消费者，使用同一个 HTTPS 同步接口和专用证书 Token，不读取 Hub 私有目录，也不额外建设 ContentProvider/Binder 证书包接口。

### Hub 自身 HTTPS 的启动

camera-hub 的自用证书继续由现有 `CertificateService` 在进程内直接管理：

1. Hub 启动时恢复自己的证书缓存或配置的 PEM 文件，构建 TLS 配置。
2. 无缓存或到续期时间时，直接运行 ACME/DNS-01，用现有 DNSPod 凭据申请自己的证书。
3. 自用路径仍调用 `order.finalize()`，Hub 保管自己的私钥。
4. 证书可用后启动 HTTPS 8443，续期后调用现有 `deploy_local()` 热更新。

该链路已有代码，不调用新同步 API，也不依赖 ai-control-agent。没有自用证书时，8443 等待内部证书任务完成；不能让“先提供 HTTPS API”成为 Hub 取得首张自用证书的前提。

新外部 CSR 任务复用 Hub 的账号、DNS 客户端与续期 worker，但不替代自用证书的启动路径。Hub 的缓存恢复与自用续期应优先保证管理入口可用。

### 同机远控的领取流程

ai-control-agent 配置：

| 项目 | 示例 |
| --- | --- |
| Hub HTTPS 地址 | `https://hub.example.com:8443` |
| 凭据 | DDNS 页显示的证书管理 Token |
| 服务标识 | `ai-control` |
| 子域名标签 | 可填 `hub` 复用同机域名，或配置独立标签；后缀自动读取 |
| 设备标识 / IID | info 的 Hub 地址确认属于本机时自动复用 Hub 设备 ID 与实际 IID，用户不填写 |

默认沿用域名 HTTPS 地址，保留正常证书链与主机名校验。若该域名的 AAAA 指向本手机地址，同机请求的目标就是手机自身的监听；部署时仍需验证 DNS 和监听地址正确。

```json
{
  "protocol_version": 1,
  "device_id": "hub-phone",
  "service_id": "ai-control",
  "domain": "hub.example.com",
  "ipv6_iid": "0000:0000:0000:0101",
  "csr_pem": "<ai-control-agent 用自己的私钥生成的 CSR>",
  "installed_version": null,
  "last_installation": null
}
```

以上为文档示例，设备 ID、IID 和 CSR 需取实际值。远控先保管本机私钥，再提交 CSR；Hub 检查匹配缓存，没有就代申请并返回 202，有就返回链；远控安装后开启自己的 HTTPS 9443 并报告版本。

可以同时访问：

```text
https://hub.example.com:8443  → camera-hub
https://hub.example.com:9443  → ai-control-agent
```

证书绑定域名和公钥，不绑定端口；两个服务可以使用同一域名、同一 AAAA 和同一个设备 ID，但分别管理私钥及证书。新登记模型将 Hub 自用域名/IID 视为固定占用，允许同设备的远控引用同一 DNS；删除远控服务不会删除 Hub 仍在使用的记录。

**Hub 已有自己的同域名证书，不代表远控的新 CSR 能直接命中那张证书。** Hub 自用叶证书对应 Hub 的私钥；远控的 CSR 对应远控私钥。应按 `device_id + service_id + domain + SPKI` 选择远控缓存，需要时另签同域名证书，不能只返回 Hub 自用链让远控配自己的 key。

如果以后需要同机请求不依赖公网 DNS，可以在客户端内部将已配置 Hub 域名的连接地址映射到本机回环地址，仍保留原 URL 主机名、SNI 和域名校验。不能直接改成 `https://127.0.0.1` 并关闭校验。这属于可选传输优化，首版不以它为前置，不新开明文管理接口。

### 启停与状态边界

- ai-control-agent 启动先加载自己的有效证书；Hub 暂未启动时继续原业务，后台重试同步。
- 首次没有本地证书时，已有 HTTP 9080 仍按原逻辑工作，9443 显示等待证书；Hub HTTPS 就绪后自动继续领取。
- Hub 重启或自用换证不重启远控控制服务；远控证书安装只更新新握手使用的 TLS 配置。
- 统一同机同步已在 MI6 实测：新 APK 运行，独立远控证书安装成功，9443 受信任握手、HTTP/HTTPS 共用后端和安装回执通过。实际断电恢复和到期续期仍待验收。

DDNS 接入说明应同时列出“本机远控”和“其他设备”的三字段示例，使用同一 info/sync 流程。其他设备自动生成设备 ID、获取 IID；同机自动识别 Hub 的设备归属，服务 ID 固定为 `ai-control`。

## 客户端生命周期

```mermaid
sequenceDiagram
    participant D as 设备
    participant H as camera-hub
    D->>D: 加载本地私钥和有效证书
    D->>H: sync：CSR + IID + 当前安装版本
    H->>H: 登记 / DNS / 缓存匹配
    alt 有匹配有效证书
        H-->>D: 200：状态 + 必要时的证书链
        D->>D: 校验并热更新
        D->>H: sync：报告实际生效版本
        H-->>D: 200：changed=false
    else 需要签发
        H-->>D: 202 + Retry-After
        H->>H: 后台 ACME / DNS-01
        D->>H: 按提示再次 sync
        H-->>D: 200：证书链
    end
```

成功后的同步低频执行，启动、网络恢复和配置改变时额外触发。Hub 续期仍通过原有检查 worker，在设备离线时复用已保存 CSR。已有有效证书让设备不依赖 Hub 实时在线。

## 为什么不直接沿用媒体 WebSocket 下发

旧媒体 `FrameWebSocket` 使用 `TcpStream`，URL 解析只接受 `http://`，旧证书包包含 `chain + key`。新 CSR 客户端使用独立 HTTPS 通道；保存 CSR 配置后固定本机 key 并永久停止旧包接收，Hub 对进入 CSR 管理的域名也停止旧 key 下发。<a href="#options-source-1">[cite:1]</a><a href="#options-source-2">[cite:2]</a>

把证书管理 Token 和证书协议直接塞进该连接，仍需要实现 WSS、信任链验证和新认证握手，改动会进入媒体连接路径。独立 HTTPS 同步也需要 TLS 客户端，但不用改写现有媒体 framing 和发送循环，且同样适用于没有该媒体连接的 ai-control-agent。

现有连接在 Hub URL 配置非空时尝试维持，不是“仅开启视频上传才连接”。选择独立同步的理由是传输与职责边界，不是声称媒体关闭就必然无法领取。未来已有受保护管理连接时，可以只推送“证书有更新”通知，再调用同一同步接口；首版无需新增长连接。

## 实施范围与验证

- Hub：新增独立证书管理 Token、外部 CSR 签发、设备/服务缓存和 DDNS 引用；设备路由收敛为一个同步入口，DDNS 页展示接入区域并承担服务管理。
- camera-rust：保留原媒体路径，增加 HTTPS 同步与本机 CSR，复用 `TlsService` 候选验证和 `Arc<TlsContext>` 热切换。
- ai-control-agent：同样增加薄客户端；9443 必须共享现有业务状态，不因接口简化新建第二套动作锁和去重缓存。
- 迁移：能读取本机旧 key 时保留它生成 CSR；保存新配置即停止旧 key 接收，未迁移设备保留兼容。真实握手验收后清理 Hub 的外部旧私钥缓存。

接口合并后的新增验收重点是：安装报告不触发重复订单，失败报告不形成无限安装循环，相同版本省略链但状态仍更新，域名与 CSR SAN 不一致时拒绝且不改 DNS。独立 Token 验收须覆盖代理/QQ 凭据不能调用同步接口、证书凭据不能调用代理/QQ/管理员接口、各 Token 重置互不影响，以及 DDNS 页面 URL、Token 复制和说明内容正确。其他真实 DNS、续期、重启、缓存公钥、共享记录及热更新验证继续沿用原稿。

本轮已修改三仓业务代码及文档，本地构建与验证已完成；Android 新单测只生成、不运行，真实 DNS/ACME/设备握手及续期待部署验收。没有修改在线 Token/DNS 或部署。Git 继续本地编辑验证、用户要求提交时由 MI6 提交推送、本地拉取。

## 来源与事实边界

架构取舍和接口合并是工程建议；源码事实按 2026-12-07 本地状态核对。

<a id="options-source-1"></a>[cite:1] camera-rust 媒体连接与证书接收：[remote_hub.rs](https://github.com/gengwenguan/libmaix/blob/unified-device-certificates/examples/camera-rust/src/remote_hub.rs)，本地 TLS 安装：[tls.rs](https://github.com/gengwenguan/libmaix/blob/unified-device-certificates/examples/camera-rust/src/tls.rs)。

<a id="options-source-2"></a>[cite:2] Hub 当前签发与设备 key 下发：[certificates.rs](https://github.com/gengwenguan/camera-hub/blob/unified-device-certificates/src/certificates.rs)、[certificate_edge.rs](https://github.com/gengwenguan/camera-hub/blob/unified-device-certificates/src/certificate_edge.rs)。独立 Token 参考：[qq.rs](https://github.com/gengwenguan/camera-hub/blob/unified-device-certificates/src/qq.rs)，DDNS/QQ 页面结构：[index.html](https://github.com/gengwenguan/camera-hub/blob/unified-device-certificates/web-src/static/index.html)。

<a id="options-source-3"></a>[cite:3] RFC 8555，ACME 订单、授权与 CSR finalization：https://www.rfc-editor.org/rfc/rfc8555.html#section-7.4

<a id="options-source-4"></a>[cite:4] instant-acme 0.8.5 外部 CSR：https://docs.rs/instant-acme/0.8.5/instant_acme/struct.Order.html#method.finalize_csr
