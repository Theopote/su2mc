package com.su2mc;

import com.google.gson.*;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/** Soft-hold + reconnect disk handoff — extracted from SyncBridge. */
final class LifecycleController {
    private final SyncBridge bridge;

    LifecycleController(SyncBridge bridge) {
        this.bridge = bridge;
    }

    boolean diskIdleForReconnect() {
        if (bridge.activePersistence != null)
            return false;
        if (bridge.hasPendingPersistenceHopsForServer(bridge.server))
            return false;
        if (bridge.persistenceWorker != null && !bridge.persistenceWorker.isShutdown() && !bridge.persistenceWorker.isIdle())
            return false;
        if (!bridge.pendingResultWal.isEmpty())
            return false;
        if (bridge.commitWalPhase == BatchEngine.CommitWalPhase.APPENDED)
            return false;
        if (bridge.batchPersistPhase == BatchEngine.BatchPersistPhase.BEGIN_PENDING
                || bridge.batchPersistPhase == BatchEngine.BatchPersistPhase.RESULT_PENDING
                || bridge.batchPersistPhase == BatchEngine.BatchPersistPhase.COMMIT_PENDING
                || bridge.batchPersistPhase == BatchEngine.BatchPersistPhase.METADATA_PENDING
                || bridge.batchPersistPhase == BatchEngine.BatchPersistPhase.FORCE_RETRY_PENDING)
            return false;
        if (bridge.undo.undoDiskBusy())
            return false;
        if (bridge.undo.undoExecPhase != UndoEngine.UndoExecPhase.IDLE && bridge.undo.undoExecPhase != UndoEngine.UndoExecPhase.ACKED
                && bridge.undo.undoExecPhase != UndoEngine.UndoExecPhase.READY_TO_SEND)
            return false;
        return bridge.tryRefreshArchiveGate();
    }

    void continueConnectAfterDiskIdle(MinecraftServer target, UUID playerId) throws Exception {
            bridge.reconnectPhase = SyncBridge.ReconnectPhase.RECOVER_OWNERSHIP;
            if (bridge.anchor == null) {
                bridge.reconnectPhase = SyncBridge.ReconnectPhase.IDLE;
                bridge.automaticConnect = false;
                bridge.status = "请先用同步工具右键方块设置模型参考点";
                SU2MC.LOGGER.warn("SU2MC continueConnectAfterDiskIdle() blocked: anchor is null");
                return;
            }
            // D5-R02: ArchiveDiskGate idle ≠ world initialized — re-prepare before bind.
            if (!bridge.worldLoaded || bridge.archiveWriteBlocked || !bridge.bindAdmissionOk(target, playerId)) {
                bridge.prepareWorld(target, playerId);
                if (!bridge.worldLoaded || bridge.archiveWriteBlocked) {
                    bridge.reconnectPhase = SyncBridge.ReconnectPhase.WAIT_OLD_DISK_TASK;
                    bridge.status = "存档尚未完成初始化，已暂停连接";
                    SU2MC.LOGGER.warn("SU2MC continueConnectAfterDiskIdle() deferred: worldLoaded={}, archiveWriteBlocked={}",
                            bridge.worldLoaded, bridge.archiveWriteBlocked);
                    return;
                }
            }
            // D5-R08: after prepareWorld, re-admit before session/generation/bind.
            if (!bridge.bindAdmissionOk(target, playerId) || !diskIdleForReconnect()) {
                bridge.reconnectPhase = SyncBridge.ReconnectPhase.WAIT_OLD_DISK_TASK;
                bridge.status = "最终准入未通过，已暂停连接";
                SU2MC.LOGGER.warn("SU2MC continueConnectAfterDiskIdle() deferred: bindAdmissionOk={}, diskIdle={}",
                        bridge.bindAdmissionOk(target, playerId), diskIdleForReconnect());
                return;
            }
            String newToken;
            int newPort;
            boolean fromConfirmed = bridge.pairingSwitchPending()
                    && bridge.confirmedPairingPort() > 0
                    && bridge.confirmedPairingToken() != null;
            if (fromConfirmed) {
                // D5-R03: capture confirmed snapshot — do not re-read a newer Core C file.
                newPort = bridge.confirmedPairingPort();
                newToken = bridge.confirmedPairingToken();
            } else {
                bridge.pairingFile = SyncBridge.findPairingFile();
                if (bridge.pairingFile == null)
                    throw new IOException("未找到配对文件，请在 SketchUp 点击启动并连接；预期路径：" + bridge.pairingPathHint());
                JsonObject pairing = JsonParser.parseString(Files.readString(bridge.pairingFile)).getAsJsonObject();
                newToken = pairing.get("token").getAsString();
                newPort = pairing.get("port").getAsInt();
                if (newPort < 1 || newPort > 65535 || newToken.length() < 16)
                    throw new IOException("配对配置无效");
                // Mid-WAIT file drift vs live connection: require two-vote confirm (do not bind C after confirming B).
                if (bridge.port > 0 && bridge.token != null
                        && (newPort != bridge.port || !newToken.equals(bridge.token))) {
                    bridge.reconnectPhase = SyncBridge.ReconnectPhase.WAIT_OLD_DISK_TASK;
                    bridge.status = "配对配置已变化，请等待确认后再连接…";
                    SU2MC.LOGGER.warn("SU2MC continueConnectAfterDiskIdle() deferred: pairing drifted (oldPort={}, newPort={}, tokenChanged={})",
                            bridge.port, newPort, !newToken.equals(bridge.token));
                    // Drive pairingRedirected on next tick via mismatched read votes.
                    return;
                }
            }
            // D5-R07 / ED-00C / L16-01: cancel OLD identity and await briefly before reminting session.
            bridge.cancelActivePayloadAwait("reconnect", 1500L);
            if (fromConfirmed)
                bridge.clearConfirmedPairingSnapshot();
            bridge.token = newToken;
            bridge.port = newPort;
            SU2MC.LOGGER.info("Connecting SU2MC core using {} on 127.0.0.1:{}", bridge.pairingFile, bridge.port);
            bridge.session = UUID.randomUUID().toString();
            bridge.generation++;
            bridge.invalidateActivePersistence();
            bridge.coreRecoveryFaulted = false;
            bridge.clearPayloadContext();
            bridge.automaticConnect = true;
            bridge.userConnectWanted = true;
            bridge.reverseScanning=false; bridge.reverseBlocks=null; bridge.reverseUpload=null; bridge.reverseSentId=null;
            JsonObject unfinished=bridge.batch!=null?bridge.batch:bridge.pendingBatch;
            if(bridge.batch!=null) bridge.pendingRecovered=false;
            // C01/D05/F04: APPENDED is not ACK-ready — force journal even if dirty cleared.
            if (unfinished != null && bridge.commitWalPhase == BatchEngine.CommitWalPhase.APPENDED) {
                try {
                    bridge.batchEngine.forceBatchWalIfNeeded(true);
                    bridge.commitWalPhase = BatchEngine.CommitWalPhase.DURABLE;
                    unfinished.addProperty("commit_durable", true);
                    unfinished.remove("commit_appended");
                    bridge.writeState(unfinished);
                } catch (IOException forceFail) {
                    bridge.blockPersistence(SyncBridge.PersistenceBlockReason.WAL_FORCE, bridge.status);
                    bridge.commitWalPhase = BatchEngine.CommitWalPhase.APPENDED;
                    bridge.forceRetryKind = BatchEngine.ForceRetryKind.COMMIT;
                    bridge.batchPersistPhase = BatchEngine.BatchPersistPhase.FORCE_RETRY_PENDING;
                    bridge.reconnectPhase = SyncBridge.ReconnectPhase.WAIT_OLD_DISK_TASK;
                    bridge.automaticConnect = true;
                    bridge.userConnectWanted = true;
                    bridge.status = "COMMIT 已追加但刷盘未完成，保留未完成批次：" + SyncBridge.concise(forceFail);
                    bridge.pendingBatch = unfinished.deepCopy();
                    // D05: do not continue replay/recover/bind until disk recovers.
                    return;
                }
            }
            if (unfinished != null && bridge.batchEngine.isAckWaitingBatch(unfinished)) {
                unfinished = null;
                bridge.pendingBatch = null;
                bridge.pendingRecovered = false;
                bridge.commitWalPhase = BatchEngine.CommitWalPhase.NOT_WRITTEN;
            }
            bridge.pendingBatch=unfinished==null?null:unfinished.deepCopy();
            // New session must never continue or ACK an old batch under the new UUID.
            bridge.batch = null; bridge.ack = null; bridge.cursor = 0; bridge.results = null;
            bridge.ownedCount = bridge.owned.size(); bridge.conflictCount = 0; bridge.pendingCount = 0;
            bridge.ackFailures=0;
            bridge.bindAfterRecovery = false;
            bridge.recoveryWalReplayed = false;
            bridge.recoveryFocusChunk = null;
            bridge.pendingResultWal.clear();
            if (!bridge.undo.flushPendingUndoOwnedWal()) {
                // R16-01: session already reminted — keep auto-retry instead of a one-shot dead end.
                bridge.reconnectPhase = SyncBridge.ReconnectPhase.WAIT_OLD_DISK_TASK;
                bridge.automaticConnect = true;
                bridge.userConnectWanted = true;
                bridge.status = "撤销所有权尚未落盘，暂缓连接：" + bridge.status;
                return;
            }
            if (bridge.pendingBatch != null) {
                // Snapshot + WAL → finish ownership recovery before formal bind.
                bridge.batchEngine.replayBatchWal(bridge.pendingBatch);
                bridge.recoveryWalReplayed = true;
                if (bridge.walRecoveryBlocked) {
                    bridge.reconnectPhase = SyncBridge.ReconnectPhase.IDLE;
                    return;
                }
                bridge.batchEngine.abandonUnexecutedOps(bridge.pendingBatch);
                bridge.pendingRecovered = bridge.batchEngine.recover(bridge.pendingBatch);
                if (bridge.recoveryProgressed) bridge.batchEngine.checkpointBatch(bridge.pendingBatch);
                if (bridge.pendingRecovered) {
                    // R11-01: owned fail-closed must not throw into reconnect and mis-label as WAL fault.
                    if (!bridge.ownedCheckpointBlocked)
                        bridge.maybeOwnedCheckpoint(true);
                    else {
                        bridge.blockPersistence(
                                SyncBridge.PersistenceBlockReason.CHECKPOINT,
                                com.su2mc.OwnedCheckpoint.CORRUPT_STATUS);
                        bridge.status = com.su2mc.OwnedCheckpoint.CORRUPT_STATUS;
                    }
                    bridge.recoveryFocusChunk = null;
                } else {
                    bridge.bindAfterRecovery = true;
                    bridge.automaticConnect = false;
                    bridge.reconnectPhase = SyncBridge.ReconnectPhase.IDLE;
                    bridge.status = bridge.paused() ? "正在认领未完成所有权（已暂停）" : "正在认领未完成所有权，稍后再绑定";
                    return;
                }
            } else bridge.saveWorldMetadata();
            bridge.reconnectPhase = SyncBridge.ReconnectPhase.REQUEST_BIND;
            bridge.requestBind();
            bridge.reconnectPhase = SyncBridge.ReconnectPhase.IDLE;
    }

    void applyLifecycleHoldStatus(SyncBridge.LifecycleHoldReason reason) {
        switch (reason) {
            case OFF_DIMENSION ->
                    bridge.status = "SU2MC 已暂停：请返回绑定维度后继续同步";
            case PLAYER_ABSENT ->
                    bridge.status = "SU2MC 已暂停：绑定玩家不在线，暂不施工";
            case NON_CREATIVE ->
                    bridge.status = "SU2MC 已暂停：切回创造模式后自动继续（不影响其他模组）";
            case USER_PAUSED -> { /* userPaused path sets its own status */ }
            case NONE -> { }
        }
    }

    void enterLifecycleHold(SyncBridge.LifecycleHoldReason reason) {
        if (reason == null || reason == SyncBridge.LifecycleHoldReason.NONE) return;
        bridge.releaseImportChunk(); // G15
        boolean first = bridge.lifecycleHold == SyncBridge.LifecycleHoldReason.NONE || !bridge.creativeParked;
        bridge.lifecycleHold = reason;
        bridge.creativeParked = true;
        if (first) {
            // D3-R15: preserve explicit connect intent across Soft Hold mid-bind.
            bridge.parkedWantedConnect = bridge.userConnectWanted || bridge.connected || bridge.automaticConnect
                    || bridge.bindAfterRecovery || bridge.payloadParts != null;
            bridge.connected = false;
            bridge.reachable = false;
            bridge.busy = false;
            bridge.automaticConnect = false;
            bridge.bindCleanupPending = false;
            // D3-R09: invalidate in-flight HTTP without bumping persistence generation.
            bridge.requestTicket = ++bridge.requestSerial;
            if (bridge.payloadUndoNotice != null) {
                bridge.undo.undoNotice = bridge.payloadUndoNotice;
                bridge.payloadUndoNotice = null;
            }
            bridge.cancelActivePayload("lifecycle-hold");
            bridge.pairingChangeVotes = 0;
            bridge.pendingPairingPort = 0;
            bridge.pendingPairingToken = null;
        }
        applyLifecycleHoldStatus(reason);
    }

    void parkForNonCreative() {
        enterLifecycleHold(SyncBridge.LifecycleHoldReason.NON_CREATIVE);
    }

    void resumeFromCreativePark() {
        bridge.lifecycleHold = SyncBridge.LifecycleHoldReason.NONE;
        bridge.creativeParked = false;
        if ((bridge.parkedWantedConnect || bridge.userConnectWanted) && bridge.anchor != null && bridge.worldLoaded
                && !bridge.coreRecoveryFaulted) {
            bridge.automaticConnect = true;
            bridge.nextConnect = 0;
            bridge.status = "已回到创造模式，正在重新连接…";
        }
        bridge.parkedWantedConnect = false;
    }

    void resumeLifecycleHoldIfReady(ServerPlayerEntity player) {
        if (bridge.lifecycleHold == SyncBridge.LifecycleHoldReason.NONE && !bridge.creativeParked) return;
        if (player == null || player.isSpectator() || !player.isInCreativeMode()) return;
        if (!bridge.playerInBoundDimension(player)) return;
        resumeFromCreativePark();
        if (!bridge.userPaused && (bridge.status == null || bridge.status.startsWith("SU2MC 已暂停")))
            bridge.status = "已满足施工条件，正在重新连接…";
    }
}
