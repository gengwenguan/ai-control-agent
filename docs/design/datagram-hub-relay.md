# Hub 中继：逐包转发与优先级调度

状态：首版逐包转发与优先级已部署到 MI6，配套 Hub 0.6.11 与手机 0.1.91。这里的「包」指承载一个视频分片或一个 Opus 包的 **MoQ Object Datagram**，不是原始 UDP 数据报或加密的 QUIC 包。

## 当前实现

复用[直连简版](datagram-direct-minimal.md)的 `SourceOptions` 和发送回调：音频新包 rank 90，
视频新包 rank 32，均为 `repair: None`。优先级仅针对每个观看者连接的下一次媒体选包。
手机房间按需发布可靠轨和 Datagram 轨；多种观看者共存时两档都会发送，编码共享。

1. [手机](../../moq/native/src/hub.rs)在 Catalog 声明 `video-datagram` 和可选的
   `audio-datagram`。第一跳走原生 QUIC，第二跳走 WebTransport，两跳均采用 MoQT draft-22。
2. [Hub](https://github.com/gengwenguan/camera-hub/blob/89be8c7cfd3fabda8d1e6209dd3454cb1d6e4293/src/remote_control/datagrams.rs)
   每房间每轨维护一份入站订阅和缓存。校验合法对象后立即入缓存，首片不用等末片。
   视频缓存上限为 512 片、512 KiB、200 ms；音频为 8 包、120 ms。
   视频入站接收环也放宽到 512 片、512 KiB，仍按需分配，避免 SDK 的 64 包默认上限先淘汰大帧。
3. 每个观看者独立读取共享缓存，慢观看者不会阻塞其他观看者。对象键、分片头、PTS 和
   载荷原样保留，出站连接独立分配 Track Alias、WebTransport 会话头和 QUIC 包号。
   最后一个订阅退出后清缓存并释放上游；房间撤销或设备替换会关闭旧会话。
4. 浏览器组帧后再解码；缺片超过组帧窗口时保留最后画面，必要时通过限频的
   `/media/keyframe` 请求新关键帧。默认使用 HTTPS，选择 Datagram 后播放失败会回退 HTTPS。
   浏览器仍通过 `/clock` 估算手机采样到网页绘制的延时。切换传输会重新校时；若首笔请求被
   房间限频，画面已恢复时延时可能暂显示「—」，直到下一次校时成功。

## 调度与恢复边界

优先级决定同一观看连接下一次发送机会先发哪个媒体包；同 rank 按发送字节轮转。
已经发出的视频包无法撤回，多个观看者共用出口时也不承诺全局顺序或带宽保留。

当前两跳都不补发媒体。未来若增加补发，手机只依据第一跳的判丢补给 Hub；
Hub 只依据该浏览器的第二跳判丢补自己缓存里的片。两跳 ACK 不透传，
也不代表浏览器完成组帧。应分别注入两跳丢包，验证组帧和播放，再评估补发开销。

## 验证

本地验证：Hub 33 项原生远控回归、1 项真实 Chromium 双跳组帧、手机 32 项原生回归
和两端 APK 构建、Lint 通过。双跳用例在浏览器收到首片后才发送 80 KiB 帧的其余分片，
并验证 Opus 包能到达。

MI6 实机：Mac Chrome 通过 Datagram 在 24 秒内绘制 711 帧，画布零隐藏，
最大帧间隔 68.1 ms。HTTPS 与 Datagram 混合观看、持续拖动、主屏及截图通过；
主动关闭媒体 WebTransport 后约 249 ms 恢复 HTTPS 绘制。
尚未验证实机弱网、跨连接出口公平或 Android 10+ 音频。MI6 / Android 9 不提供应用播放音频采集，
音频优先级以本地协议测试结果为依据。
