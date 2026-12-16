# 手机直连 Datagram：简化实现方案

状态：手机直连网页在受支持设备上默认开启 Datagram 视频补发，可手动关闭；协议仍由连接请求显式启用。仍用一条 QUIC 连接，每个 Datagram 订阅一个 `source`，回调实现共用。当前手机发布一路视频和可选的一路音频；副视频 rank 仅用于说明和测试。Hub 模式单独启用同样的有界视频补发，见[Hub 转发](datagram-hub-relay.md)。

首版只保留 **新包 rank、可选的每轨补发配置、一个取包回调、一个连接级补发额度**。新包和补发各有一个 rank，已经能表达媒体类别和轨道顺序，不再单独设置 `track_priority`。

## 接口语义（下节给出实际调用代码）

```rust
use bytes::Bytes;
use std::{num::NonZeroU8, time::Duration};

type DatagramId = u64;

struct SourceOptions {
    /// 本轨新包的优先级。越大越先发；相同 rank 的源按发送字节轮转。
    fresh_rank: u8,
    /// None：本轨不跟踪、不补发；新包的优先级不变。
    /// Some(options)：本轨可补发，按指定 rank 调度。
    repair: Option<RepairOptions>,
}

#[derive(Clone, Copy)]
struct RepairOptions {
    /// 本轨补发包的优先级；与所有可发候选直接比较。
    rank: u8,
    /// 此轨上每个分片最多补发几次，不含首发。
    max_retries: NonZeroU8,
    /// 从原数据首次进入发送端媒体缓存算起，允许补发的最大年龄。
    /// 不是从判丢或上一次重发算起；补发不续期。
    max_age: Duration,
}

struct OutgoingDatagram {
    /// 一条 source 内的稳定 ID。补发用原 ID；None 表示这个包不跟踪。
    /// 此值是本地跟踪标签，不新增线上字段。
    id: Option<DatagramId>,
    payload: Bytes,
}

trait DatagramSource: Send + Sync + 'static {
    /// 调度器先选中 source，再调用此方法；一次最多取一个包。
    ///
    /// max_payload：此层容许的载荷上限；MoQ 和 WebTransport 逐层扣除封装开销。
    /// repair_hint = None：取一个新包；没有就等生产者在回调外唤醒。
    /// repair_hint = Some(id)：只取指定补片，返回原 ID 和原字节；
    ///   不值得补就返回 None，不得改返新包，也不影响该轨新包的就绪状态。
    fn next_datagram(
        &mut self,
        max_payload: usize,
        repair_hint: Option<DatagramId>,
    ) -> Option<OutgoingDatagram>;
}
```

注册时用同一份 `SourceOptions` 配置回调对象和连接。QUIC 只需 `fresh_rank` 和 `repair.as_ref().map(|r| r.rank)` 来调度和决定是否跟踪；次数和时限由应用的 `Reader` 按媒体缓存检查。沿用现有 `SourceId`、唤醒、退订注销机制，无需第二个业务回调。回调可能在 QUIC 连接锁内运行，应立即返回，避免 I/O、调用编码器或重入连接。

## 怎么排序

QUIC 只比较当前候选的 **rank**，数值大的先发，数值相同的源按发送字节轮转。直连由应用给不同类别分配不重叠的范围，在范围内给主、副轨留出不同数值。下面是首版配置示例：

| 应用约定的 rank 范围 | 数据 | 示例 |
| --- | --- | --- |
| `80–99` | 音频新包 | `fresh_rank: 90` |
| `60–79` | 音频补发 | 预留 rank `70`；首测用 `repair: None` |
| `40–59` | 视频补发 | 主视频 `repair.rank: 52`，副视频 `repair.rank: 51` |
| `20–39` | 视频新包 | 主视频 `32`，副视频 `31` |

如果所有候选都可发，顺序就是：**新音频 → 主视频补发 → 副视频补发 → 主视频新包 → 副视频新包**。应用生成或校验直连配置，确保视频的 rank 不会越过音频；`kuic` 不硬编码音视频范围。以后启用音频补发，只需填预留范围内的 rank，再加独立的音频补发额度。

每次有发送机会时，只比较当前可发的包。没有可发音频就继续发视频，不等待未来的音频。补片过期或额度耗尽就让新包继续发。该规则约束下一次媒体装包选择：控制和协议报文沿用其调度，已经装包或在途的视频不能撤回，也不因此保证音频带宽。

## 调用示例：把 rank 和回调一起注册

实际入口分两层：[手机发布端](../../moq/native/src/lib.rs)把 Reader 工厂和策略绑到轨上；网页订阅成功后，[WebTransport 适配层](../../moq/patches/moq-tokio.patch)再注册连接上的具体回调。关闭补发的音频仍参加跨轨排序。

```rust
let datagram_video = media_datagrams::MediaDatagrams::configured(true, repair);
let datagram_audio = media_datagrams::MediaDatagrams::new(false);
if let Some(track) = video_datagrams.as_mut() {
    track.set_scheduled_source(Arc::new(datagram_video.clone()), datagram_video.options)?;
}
if let Some(track) = audio_datagrams.as_mut() {
    track.set_scheduled_source(Arc::new(datagram_audio.clone()), datagram_audio.options)?;
}
```

下面是订阅创建后实际经过的两次调用。`source` 是 MoQ 的取包回调，`header` 是此 WebTransport 会话真实使用的前缀。`kuic` 只看数值 rank；Reader 持有同一份完整策略，检查次数和期限。

```rust
// moq-tokio: quic/web/session.rs → quic/driver/connection.rs
let options = kuic::datagram::SourceOptions {
    fresh_rank: policy.fresh_rank,
    repair_rank: policy.repair.map(|r| r.rank),
};
let callback = Box::new(DatagramSource { source, header });
// 驱动持有连接锁时调用；返回的注册句柄由该订阅持有，丢弃句柄即注销。
let id = conn.datagrams().add_scheduled_source(callback, options)?;

// 手机端 Reader::poll_datagram：同一个回调区分新包与补片。
if let Some(id) = repair_hint {
    return Poll::Ready(Ok(self.repair_at(id, max_size, Instant::now())));
}
self.poll_at(waiter, max_size, Instant::now())
```

例如，主视频有一个待补片（rank `52`），但同时有新音频（rank `90`），调度器先调用音频源的 `next_datagram(max_payload, None)`。音频无可发包后，才用 `Some(分片 ID)` 调用主视频源。回调不用自己比较跨轨优先级。

入缓存后沿用订阅的 waiter 唤醒发送驱动；退订只取消该注册。普通 `set_source()` / `add_source()` 继续使用原来的发送组。应用层不直接读写 QUIC 包号。

## 判丢和补发

1. **首次装包**：QUIC 记录 `本连接的 QUIC 包号 → 本包的 (SourceId, DatagramId) 列表`。一包可能有多片；不同源可以用相同的分片 ID。只在实际装包时登记，不能在回调刚返回或包尾暂存时算已发。关闭补发的轨不记账。
2. **判丢**：沿用 QUIC 的判丢事件，向对应源加入有界的补发候选。轮到该源时传 `Some(id)`。应用用现有分片 ID 找到原帧和片号，返回原始字节；本次补发使用新的 QUIC 包号。
3. **确认和清理**：只要旧包或补发包有一份被 ACK，就撤掉还未交付的补发提示，后续旧判丢不能把它重新加入。ACK 不回调应用。应用缓存按帧龄、容量和 GOP 管理；退订、换轨或换 GOP 使旧候选失效。底层跟踪有时间和容量上限，超限不影响新包正常发送。

IDR 和 P 帧都可以补片。`max_retries` 是**每轨配置、每片计数**：当前实验设 **3 次，不含首发**；只有 `Reader` 实际交出合法补片才计数，收到提示不计。`max_age` 是帧从进入发送缓存算起的 **200 ms**。若任一上限已达到，或原数据已淘汰、依赖链已放弃或新关键帧已接管，`Reader` 返回 `None`，不凑满次数。[发送端](../../moq/native/src/media_datagrams.rs)仍检查原有 250 ms 视频帧龄上限。[浏览器](../../moq/web/video-datagrams.mjs)开启补发时从发现缺片或缺口起最多等 **200 ms**，普通 Datagram 仍是 **100 ms**。开启补发时最多保留最近 16 个帧号，关闭时为 6 个；单帧上限 256 KiB，补发模式缓存载荷上界 4 MiB。帧数窗与时间窗独立，避免高帧率和网络突发提前淘汰有效补片；任一端都不因补发而续期。

每发 4 字节新视频积累 1 字节补发额度，按实际 QUIC DATAGRAM 帧字节计；冷启动及桶上限为 4 个路径大小的数据报。未开启跟踪的音频不增加额度。每连接最多保留 1,024 个包号、每包最多跟踪 64 片、每源最多排队 64 个提示；超过 1 秒的历史在后续取包、装包或处理丢失时清理。超限时放弃补片，新数据仍可发送。

## 落地与验收

| 顺序 | 要完成的改动 | 验收 |
| --- | --- | --- |
| 1. 通底层 ID 和提示 | 在 `kuic` 装包、ACK、判丢路径加关联；`moq-tokio` 和 `moq-net` 透传 ID 与提示。 | 两路同号分片不串轨；一包多片逐条定位；迟到 ACK 撤销待补项；退订后不再提示。 |
| 2. 按 rank 取包 | 每源注册新包和补发的 rank；连接统一选下一媒体包并限制补发额度。 | 新音频先于任何视频；副视频补发先于主视频新包；同 rank 的源能轮转；关闭音频补发不影响音频优先级，候选被拒绝或额度耗尽仍能发新包。 |
| 3. 接直连视频 | `Reader` 按原 ID 重建缺片，检查次数、期限和 GOP；网页继续用原有轨名和组帧格式。 | 在 UDP 层分别丢 IDR 和 P 帧分片，浏览器确实补齐；次数达上限但仍新鲜、次数未用尽但已到期限，都不能继续补；模式切换、静音和控制仍正常。 |
| 4. 做实机对照 | 同一版 APK 比较直连 Datagram 开关补发，可靠流仍为默认。 | MI6 查画面与控制，K50 另查断音；比较实际救回的帧、卡画时长、恢复时间、补发流量。收到 QUIC ACK 不算救回一帧。 |

本地 UDP A/B：由[回环代理](../../tests/integration/moq_udp_repair.py)在浏览器收到包之前分别丢弃 80 KiB 测试 IDR 的第 3 号片、P 帧的第 1 号片。开启时两片均用新 QUIC 包号再次到达，Chromium 拼出对应时间戳的完整 AU 并校验载荷；关闭时两张原帧均未交付，后续从新 IDR 恢复。合成载荷用于验证组帧，不衡量真实解码、显示或弱网流畅度。MI6/K50 实机 A/B 待测。

复现：先按[开发说明](../development.md)构建 `bridge` 和网页包。在安装 Playwright、Chromium 和 `aioquic` 的 Python 环境中，分别执行 `python3 tests/integration/moq_catalog.py --udp-repair <bridge> <moq.js>` 和 `--udp-no-repair`。手动对照时，在手机直连网页选择「视频（MoQ）→ Datagram（实验）」，切换「Datagram 视频丢包补发（实验）」。开关更改需重新建连；同一会话内原有的可靠流 / Datagram 切换仍不重连。
