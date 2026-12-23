# 审查报告：同步停在区块等待

日期：2026-12-23  
版本：工作区 `mc-mod` `0.10.76`（Minecraft 1.21.10，Yarn `1.21.10+build.3`）  
范围：SketchUp → Core → Minecraft 的模型同步，重点是「等待事件很长，并且一直停住」。未跑完整测试套件，也未在游戏里复现；结论来自当前源码，以及 1.21.10 命名 jar 里 `ChunkTicket` / `ChunkTicketManager` / `ServerChunkManager` 的字节码。

## 结论

同步停住发生在 Minecraft 侧加载目标区块的时候。状态会停在「正在加载模型区块 x, z…」，`chunk_wait_ticks` 每个游戏刻加一，方块不再放置。

直接原因：导入票据 6000 tick（5 分钟）后被原版删掉，`ChunkImportScheduler` 仍认为票据还在，于是不再申请新票据。焦点区块一旦卸掉，整批生成都过不去。这条路径不会进入已有的 `CHUNK_LOAD` 失败重试。

暂停再继续可以解开，因为暂停会 `releaseImportChunk()`，清掉调度器里的旧记录，下一刻才会重新要票。一直等不会自己恢复。

## 等待是怎么积起来的

每一刻 `SyncBridge.tickBody` 在能生成时调用 `BatchEngine.applyTick()`。扫描到未加载方块就进 `SyncBridge.ensureImportChunk()`：

1. `ChunkImportScheduler.ensure()` 发现 `isChunkLoaded` 为假。
2. 立刻调用 `waitTickListener`。`SyncBridge` 用 `bridgeTickSeq` 去重，所以每个游戏刻记一次 `chunk_wait_ticks`。
3. 返回 false。`applyTick` 本刻 `break`，不放置。
4. 状态写成 `正在加载模型区块 {x}, {z}…`。

坐标不变、计数一直涨，就是现在看到的「等待事件很长，并且不动」。

SketchUp 侧对得上。放置阶段的进度令牌是 `place:{pending}`（`su-plugin/su2mc/main.rb` 的 `note_sync_progress`）。`pending` 不变时令牌相同，函数直接返回，不刷新 `last_progress_at`。`SceneUploadRecovery.stall_check` 对 `place` 的阈值是 90 秒，只会警告一次：「同步似乎卡住：Minecraft 生成方块…可继续等待大型模型。」警告之后没有第二步，面板就停在那里。

## 为什么等完也不会往前走

`ChunkImportScheduler` 的票据是：

```java
new ChunkTicketType(6000, ChunkTicketType.FOR_LOADING)
```

对照 1.21.10 的 `ChunkTicketType`：

| 事实 | 含义 |
| --- | --- |
| `FOR_LOADING` 的值是 2 | `isForLoading()` 为真，`addChunkLoadingTicket` 不会直接抛异常 |
| 没有 `FOR_SIMULATION`（4）、没有 `CAN_EXPIRE_BEFORE_LOAD`（16） | 允许用来加载；未完成加载时，只要 holder 还在且还不能存档，倒计时暂停 |
| `expiryTicks = 6000`，不是 `NO_EXPIRATION`（0） | `canExpire()` 为真。原版 `PLAYER_LOADING` 用的是 0，永不过期 |
| 半径参数传的是 0 | `ChunkTicketManager.addTicket` 把等级设成 `FULL` 的等级减去半径，也就是 33。`isChunkLoaded` 要求 holder 等级 `<= getLevelFromStatus(FULL)`。等级 33 刚好落在 FULL 边界上，首次加载本身可以成功 |

过期判定在 `ChunkTicketManager.canTicketExpire`：

- 票据能过期，且不允许「加载前过期」。
- holder 为空，**或者** holder 已经 `isSavable()`：本刻调用 `ChunkTicket.tick()`，`ticksLeft` 减 1。
- `ticksLeft < 0` 时原版删掉票据。起点是 6000，大约 5 分钟。

调度器只在 `held` 里没有这条区块时才调用 `addChunkLoadingTicket`。原版 `addTicket` 在同类型、同等级已存在时会 `refreshExpiry()`，把 `ticksLeft` 拨回 6000。因为调度器不再调用它，续期不会发生。

票据被原版删掉之后：

1. 玩家不在旁边时区块卸载，`isChunkLoaded` 又变成假。大模型参考点远离玩家时这是常态。
2. `held` 里还有这条 `Held`。`ensure()` 只在 `future.isCompletedExceptionally()` 时判失败并释放。正常完成、或 future 还在，都直接 `return false`。
3. 不会再次 `requestTicket`。没有超时，也不会把 `persistenceBlocked` 设成 `CHUNK_LOAD`。
4. 焦点锁更死一层：`focus` 仍在 `held` 里且未加载时，对任何其他区块的 `ensure(..., asFocus=true)` 立刻返回 false，连新票都不申请。

`CHUNK_LOAD` 的重试只在 `retryPersistenceBlock()` 里，而那个状态只有 future 异常完成才进得去。过期卸载走不到那里。

所以时间线是：冷区块先正常等加载（等待计数上升，这是预期）；区块一旦可存档，5 分钟倒计时开始；倒计时结束并卸载后，等待计数继续涨，放置永久停止。同一区块上的生成如果本来就要几分钟，看起来就是「等了很久，然后卡住」。

## 状态栏把自救提示盖掉了

`maybeAnnounceSyncStall` 在 `pending` 连续 15 秒不降时，会把状态改成「同步停滞 Ns…（可暂停后重连）」。

同一刻的顺序是先 `applyTick()`，再去轮询 Core。下一刻 `ensureImportChunk` 又把状态写回「正在加载模型区块…」。20 tick/秒下，屏幕上几乎一直是后一句，坐标不变。暂停再继续这条能解开的操作，没有稳定留在状态栏上。

暂停能解开，是因为 `togglePause` 在置 `userPaused` 时调用 `releaseImportChunk()` → `releaseAll()`，`held` 被清空。继续之后下一次 `ensure` 会重新要票。

## 同路径上的其他问题

这些不是另一套根因，但会让同一次卡住更难看出来。

1. SketchUp 的 `place` 停滞警告只发一次，文案建议「继续等待大型模型」。对票据过期这种故障，继续等没有出口。见 `scene_upload_recovery.rb` 的 `STALL_SECONDS['place'] = 90` 和 `stall_check`。
2. 等待回调打在「还没决定要不要发新票」之前。焦点锁直接拒绝时，`chunk_wait_ticks` 照样增加，性能数字会把「拒绝切换焦点」算成加载等待。
3. 今天的开发日志 `mc-mod/run/logs/debug.log` 里，22:05 起对 `127.0.0.1:28761` 的 `/v1/bind` 连续 `ClosedChannelException`，大约每 5 秒一次。那是 Core 没在听，和区块等待不是同一条故障。客户端会一直重试，没有上限。

本次没有把 Core 的全局锁和全量 checkpoint（0.10.74 发布说明里的假死）再审一遍。那条链路的症状是提交/存盘卡住，不是状态停在某一个区块坐标上。

## 建议改法

按这个顺序就能打断永久等待：

1. 导入票据用 `expiryTicks = 0`（与 `PLAYER_LOADING` 相同），或者在 `held` 期间再次 `addChunkLoadingTicket`，让原版走到 `refreshExpiry()`。半径 0、只带 `FOR_LOADING` 可以保持不变。
2. `ensure()` 里如果 future 已经正常结束而 `isChunkLoaded` 仍为假，丢掉这条 `Held` 并重新要票。不要只处理 `isCompletedExceptionally()`。
3. 给同一坐标的连续等待加超时（例如 30–60 秒）。超时后走现成的 `PersistenceBlockReason.CHUNK_LOAD`，这样已有的「暂停后重试区块加载」能用上。
4. 「正在加载模型区块 x, z」带上已等待秒数；不要每刻覆盖「同步停滞」那一行。SketchUp 的 `place` 警告不要写成可以无限等。

临时操作：游戏里暂停生成，再点继续。这会清掉过期票据记录并重新加载。只重开 SketchUp 同步、不暂停 Minecraft 侧，清不掉 `held`。
