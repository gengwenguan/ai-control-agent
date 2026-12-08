## 分段拖动与停住观察

`runtime.dragAvailable` 表示无障碍持续手势可用；开始和移动还需要开启屏幕捕获。
普通滑动 `swipe` 一次请求完成整条路径，执行完就松开。
Android 8–9 的无障碍后端自动使用短段续接，以兼容系统 100 ms 的手势采样；
路径坐标不放大，中途不抬指。Android 7 和 Android 10+ 使用系统整段手势。
普通滑块、进度条和拖动对象需要中途观察时，使用以下接口：

| 方法 | 路径 | 用途 |
| --- | --- | --- |
| POST | `/api/v1/actions/drag` | 按住 → 分段移动/暂停观察 → 松开 |
| GET | `/api/v1/drag` | 当前按住状态、最后完成的坐标和自动松开时间 |

它保留同一组按下触点，移动段之间不会松开或重新按下。
人机验证需由用户本人完成，不能用这些接口自动完成验证。

先读截图定位目标，为这次拖动生成一个 `dragId`，每个阶段另用新的 `requestId`。
Web 视频画面可把 `frameId` 替换为已显示帧的 `screenEpoch`，同时必须提供 `instanceId`；
两种引用互斥，坐标仍按服务器保存的原始屏幕尺寸映射。旋转后旧 epoch 不可继续使用。
以下以普通进度条为例，坐标和 frameId 必须换成实际观察值：

```http
POST /api/v1/actions/drag
Content-Type: application/json

{"requestId":"drag-step-001","dragId":"drag-session-001","phase":"start","frameId":"123","point":{"x":0.2,"y":0.5}}
```

`start` 按下后返回 `200 completed`、`drag.phase:"holding"`，触点仍然保持按下。
接着用一小段路径移动：

```http
POST /api/v1/actions/drag
Content-Type: application/json

{"requestId":"drag-step-002","dragId":"drag-session-001","phase":"move","frameId":"124","point":{"x":0.4,"y":0.5},"durationMs":200}
```

`move` 从上段终点移动到新 point，完成后停在那里保持按下。
此时读取 `GET /api/v1/screen/latest.jpg` 查看进度，或读 ui；截图不会松开触点。
检查 frameId/capturedAt，确保看到移动后的新帧。观察后再发下一段 move。
`durationMs` 默认 200、范围 32–5000 毫秒。正在运行的单段不能立即暂停；
需要频繁观察时使用短距离、短时长的段，并等每段响应后再继续。
坐标按物理像素取整，响应 point 是实际注入坐标换算的归一化值。

结束时明确松开，不需要 frameId，也不依赖截图权限：

```http
POST /api/v1/actions/drag
Content-Type: application/json

{"requestId":"drag-step-003","dragId":"drag-session-001","phase":"end"}
```

end 只在最后完成的坐标松开。要拖到最终位置，先 move 到该位置再 end。
手机无障碍后端的最终松开段为 20 ms；它仍按序等待正在执行的移动，
不提前取消最终坐标。start 和中途先移除后新增触点的系统接触段为 16 ms。
每次 start/move 完成后 30 秒内没有继续移动，会自动松开；
截图、ui、wait 和状态查询不延长这个时间。需要延长观察时，可用同一个坐标发 move。
原地保持只等待该段时长并续期，不额外注入触摸事件，以兼容 Android 9。
屏幕尺寸/方向变化或停止捕获也会在当前段结束后自动松开；
无障碍服务断开会清理触点。目标应用也可能自行取消或忽略拖动。
按住期间 tap/swipe/text/launch/global 返回 `409 drag_in_progress`，需先 end。

网络中断或响应丢失后读 `GET /api/v1/drag`：
`active` 表示当前有会话，`drag` 包含 dragId、phase、归一化 point 和 expiresAt。
移动中的 point 是最后完成的终点，不是实时位置；phase 为 moving 时先等本段完成。
相同 requestId 的缓存响应只代表历史结果，不能证明触点现在仍按住。
确认会话后再继续或用对应 dragId 结束；不要因丢失 start 响应就另开一段拖动。
服务端动作等待超时或处理线程中断会取消未执行请求，并对已开始的拖动请求清理；
收到 `action_timeout/action_interrupted` 后读 `/api/v1/drag` 确认已松开。
客户端断网或读超时本身不代表服务端已收到取消请求。

| HTTP / code | 处理 |
| --- | --- |
| 409 `drag_in_progress` | 已有按住的拖动；读取 drag 状态并先结束 |
| 409 `drag_not_active` / `drag_id_mismatch` | 会话不存在或编号不一致；读取当前 drag 状态 |
| 409 `drag_cancelled` / `drag_rejected` / `drag_expired` | 手势被系统取消、拒绝或超时；重新观察当前状态 |
| 409 `touch_limit_reached` | 本次连续操作累计按下次数超限；此次请求未注入，原触点保持，可继续移动/减少触点或 end 后重新 start |

## 网页上选择滑动方式

远控网页的“滑动方式”可选“普通滑动”和“持续拖动”，默认使用持续拖动，
浏览器会记住选择。普通滑动保持原来的轻点点击、拖动后松开再执行整段滑动的操作。
持续拖动时，按住鼠标开始按下，移动鼠标持续拖动，停住鼠标可观察仍在刷新的画面；
松开鼠标结束。也可点击“松开”或按 Esc 主动结束。
竖屏的状态与“松开”位于顶部工具栏区域，横屏位于右侧工具区；
专注模式移到右下角；状态文字无底框，“松开”按钮有细描边与淡底色。
按住期间系统导航和方式选择暂不可用，结束后恢复。
离开网页、切到后台或指针操作中断时会请求松开；网络异常时仍有手机侧 30 秒空闲兜底。

HTTPS Web 使用独立控制 WSS，普通移动段为 32 ms，不逐段等待回执。
Android 8–9 对不增减触点的 32–64 ms 移动再注入中间坐标，
让每段内保留两个真实移动采样，减少网络间隔导致的速度丢失；终点不变。
末段固定为 28 ms，中间坐标按各段时长比例计算，
避开系统小于等于 20 ms 的位置外推窗口。
浏览器按绘制周期发送最新目标，手机合并相邻、未执行且触点集合相同的普通移动。
触点变化等待确认，按下、抬起、增减指和抬起前的最终目标保留顺序。
自定义 WSS 客户端在必须保留的移动上加 `boundary:true`，被替代请求收到
`202 status:"superseded"`，没有 `drag` 字段。连接断开取消排队请求，并释放本连接建立的触点；
新连接不能凭缓存 START 接管旧拖动。HTTP 的逐段调用方式保持不变。

## 多指同时操作

触屏浏览器在“持续拖动”模式下支持多指，每个手指独立按下、移动和抬起。
抬起一指后，其余手指继续保持；最后一指抬起才结束会话。
普通鼠标仍控制一指，浏览器支持触摸的触控屏可控制多指；
触控板缩放通常由系统或浏览器处理，不保证产生多个 Pointer Events。
按 Esc、点“松开”、操作取消或离开网页会释放全部触点。

`status.capabilities.maxTouchPoints` 或 `/api/v1/drag.maxTouchPoints` 表示后端上限，
当前无障碍与 Shell 后端均为 10；目标应用可能只支持其中一部分。
无障碍还限制**全部松开前累计最多按下 10 次**，包含已抬起后再次按下的手指：
Android 注入器在此期间不回收已抬起的触点编号。能力字段 `maxTouchStarts` 表示此上限，
`drag.remainingTouchStarts` 表示剩余次数。达到上限后仍可移动、抬起已有手指，
新增指返回 `409 touch_limit_reached`，已有触点不受影响；全部松开后重置。
同一 move 完全替换全部 id 时，先全部抬起再重新按下，也会重置。
Shell 后端回收编号，`maxTouchStarts` 和 `remainingTouchStarts` 为 null，可持续换指。
网页会提前拦截超过累计上限的按下，只提示全部松开后重试。
旧服务未提供此能力时，网页继续使用原有单指协议。

API 的 start/move 可用 `pointers` 替代 `point`。每个触点使用唯一非负 32 位整数 id，
从按下到抬起保持不变。**每次 move 提供完整的当前按住集合**：
已有 id 同步移动，新增 id 按下，缺失 id 松开，保留的 id 不会重新按下。
不要将每个手指作为独立 dragId 并发提交。

例如三指同时按住，然后只保留第一、第三指：

```json
{"requestId":"multi-start-001","dragId":"multi-session-001","phase":"start","frameId":"123","pointers":[{"id":1,"point":{"x":0.2,"y":0.5}},{"id":2,"point":{"x":0.5,"y":0.5}},{"id":3,"point":{"x":0.8,"y":0.5}}]}
```

```json
{"requestId":"multi-move-001","dragId":"multi-session-001","phase":"move","frameId":"124","pointers":[{"id":1,"point":{"x":0.3,"y":0.4}},{"id":3,"point":{"x":0.7,"y":0.6}}],"durationMs":200}
```

响应 `drag.pointers` 是上段完成后的触点集合，`point` 保留为首指兼容字段。
结束全部触点仍用 `phase:"end"`，响应 pointers 为空；start/move 不接受空数组、
重复 id、超过能力上限的集合或同时传 point 与 pointers。
旧 point 请求等价于 `id:0` 的单指集合，可以继续使用。
需要在抬起前移动该指时，先提交含该指终点的 move，再提交不含该指的集合。

Android 9 要求续接段的起点只含已有触点，因此新增指延后 1 毫秒加入。
同一 move 同时删除和新增 id 时，无障碍后端先用 16 毫秒段松开删除者，
再加入新指并完成移动；保留的手指全程按住。原地保持仅在触点集合和坐标均不变时
本地等待和续期，触点增减仍会注入必要的按下/抬起事件。
