package com.su2mc;

import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.util.math.ChunkSectionPos;
import net.minecraft.server.world.ChunkTicketType;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.LongConsumer;

/**
 * Multi-ticket sliding window for import/undo/recovery (Phase 2.3d.1 Wave B G07–G15).
 * Loads early but never mutates blocks — SyncBridge keeps Batch/WAL ordering.
 */
public final class ChunkImportScheduler {
    public static final int DEFAULT_PREFETCH = 2;
    public static final int DEFAULT_MAX_TICKETS = 3;

    static final ChunkTicketType IMPORT_TICKET = new ChunkTicketType(6000, ChunkTicketType.FOR_LOADING);

    private ServerWorld level;
    private final int maxTickets;
    private final int prefetchLimit;
    /** Insertion order = LRU for eviction (eldest first). */
    private final LinkedHashMap<ChunkPos, Held> held = new LinkedHashMap<>();
    private ChunkPos focus;
    private boolean failed;
    private Runnable waitListener;
    private LongConsumer ticketRequestListener;
    private LongConsumer ticketReleaseListener;
    private LongConsumer reloadListener;
    private LongConsumer prefetchHitListener;
    private LongConsumer waitCheckListener;
    private LongConsumer loadLatencyListener;

    public ChunkImportScheduler() {
        this(DEFAULT_MAX_TICKETS, DEFAULT_PREFETCH);
    }

    public ChunkImportScheduler(int maxTickets, int prefetchLimit) {
        this.maxTickets = Math.max(1, maxTickets);
        this.prefetchLimit = Math.max(0, prefetchLimit);
    }

    public void bindLevel(ServerWorld level) {
        if (this.level != level) {
            releaseAll();
            this.level = level;
        }
    }

    public void setWaitListener(Runnable waitListener) { this.waitListener = waitListener; }
    public void setTicketRequestListener(LongConsumer listener) { this.ticketRequestListener = listener; }
    public void setTicketReleaseListener(LongConsumer listener) { this.ticketReleaseListener = listener; }
    public void setReloadListener(LongConsumer listener) { this.reloadListener = listener; }
    public void setPrefetchHitListener(LongConsumer listener) { this.prefetchHitListener = listener; }
    public void setWaitCheckListener(LongConsumer listener) { this.waitCheckListener = listener; }
    public void setLoadLatencyListener(LongConsumer listener) { this.loadLatencyListener = listener; }

    public ChunkPos focus() { return focus; }
    public boolean isFailed() { return failed; }
    public int heldCount() { return held.size(); }
    public int maxTickets() { return maxTickets; }
    public int prefetchLimit() { return prefetchLimit; }

    public Set<ChunkPos> held() {
        return Collections.unmodifiableSet(new LinkedHashSet<>(held.keySet()));
    }

    /** Compatibility: current focus ticket chunk (may be null). */
    public ChunkPos importChunk() { return focus; }

    public CompletableFuture<?> importChunkFuture() {
        if (focus == null) return null;
        Held h = held.get(focus);
        return h == null ? null : h.future;
    }

    public boolean isReady(BlockPos pos) {
        return level != null && isChunkLoaded(chunkOf(pos));
    }

    public boolean isReady(ChunkPos chunk) {
        return level != null && isChunkLoaded(chunk);
    }

    /**
     * Pin {@code pos}'s chunk as the loading focus. Does not replace an in-flight focus
     * ticket for a different chunk (G09) — callers should wait for the current focus.
     * Returns true when the chunk is already loaded.
     */
    public boolean ensure(BlockPos pos) {
        return ensure(chunkOf(pos), true);
    }

    public boolean ensure(ChunkPos chunk) {
        return ensure(chunk, true);
    }

    /**
     * @param asFocus when true, treats this as the execution focus; when false, prefetch only.
     */
    public boolean ensure(ChunkPos chunk, boolean asFocus) {
        Objects.requireNonNull(chunk, "chunk");
        if (level == null) return false;
        if (isChunkLoaded(chunk)) {
            if (asFocus) focus = chunk;
            if (held.containsKey(chunk) && prefetchHitListener != null) prefetchHitListener.accept(1);
            touch(chunk);
            return true;
        }
        if (waitCheckListener != null) waitCheckListener.accept(1);
        if (waitListener != null) waitListener.run();

        if (asFocus) {
            // G09: keep an unfinished focus ticket; do not thrash within a PREPARED group.
            if (focus != null && !focus.equals(chunk) && held.containsKey(focus) && !isChunkLoaded(focus)) {
                return false;
            }
            focus = chunk;
        }

        Held existing = held.get(chunk);
        if (existing != null) {
            if (existing.future != null && existing.future.isCompletedExceptionally()) {
                failed = true;
                release(chunk);
                return false;
            }
            touch(chunk);
            return false;
        }

        requestTicket(chunk, asFocus);
        return false;
    }

    /** Prefetch upcoming chunks after the current focus (G12). */
    public void prefetch(Collection<ChunkPos> upcoming) {
        if (level == null || prefetchLimit <= 0 || upcoming == null || upcoming.isEmpty()) return;
        int added = 0;
        for (ChunkPos chunk : upcoming) {
            if (chunk == null) continue;
            if (focus != null && chunk.equals(focus)) continue;
            if (isChunkLoaded(chunk) || held.containsKey(chunk)) {
                if (isChunkLoaded(chunk) && held.containsKey(chunk) && prefetchHitListener != null)
                    prefetchHitListener.accept(1);
                continue;
            }
            if (added >= prefetchLimit) break;
            if (held.size() >= maxTickets && !evictFor(chunk)) break;
            requestTicket(chunk, false);
            added++;
        }
    }

    public void release(ChunkPos chunk) {
        if (chunk == null) return;
        Held removed = held.remove(chunk);
        if (removed != null && level != null) {
            level.getChunkManager().removeTicket(IMPORT_TICKET, chunk, 0);
            if (ticketReleaseListener != null) ticketReleaseListener.accept(1);
            recordLatency(removed);
        }
        if (chunk.equals(focus)) focus = null;
    }

    public void releaseAll() {
        List<ChunkPos> keys = new ArrayList<>(held.keySet());
        for (ChunkPos chunk : keys) release(chunk);
        focus = null;
        failed = false;
    }

    /** Drop prefetch tickets that are no longer needed; keep focus. */
    public void releasePrefetchOnly() {
        List<ChunkPos> drop = new ArrayList<>();
        for (ChunkPos chunk : held.keySet()) {
            if (focus == null || !chunk.equals(focus)) drop.add(chunk);
        }
        for (ChunkPos chunk : drop) release(chunk);
    }

    private void requestTicket(ChunkPos chunk, boolean asFocus) {
        if (held.size() >= maxTickets && !held.containsKey(chunk) && !evictFor(chunk)) return;
        if (held.containsKey(chunk)) {
            if (reloadListener != null) reloadListener.accept(1);
            touch(chunk);
            return;
        }
        long now = System.nanoTime();
        CompletableFuture<?> future = level.getChunkManager().addChunkLoadingTicket(IMPORT_TICKET, chunk, 0);
        held.put(chunk, new Held(future, now));
        if (ticketRequestListener != null) ticketRequestListener.accept(1);
        if (asFocus) focus = chunk;
        if (future.isCompletedExceptionally()) {
            failed = true;
            release(chunk);
        }
    }

    private boolean evictFor(ChunkPos needed) {
        // Never evict current focus or the chunk we are about to pin.
        for (Map.Entry<ChunkPos, Held> entry : new ArrayList<>(held.entrySet())) {
            ChunkPos candidate = entry.getKey();
            if (candidate.equals(needed)) return true;
            if (focus != null && candidate.equals(focus)) continue;
            release(candidate);
            if (held.size() < maxTickets) return true;
        }
        return held.size() < maxTickets || held.containsKey(needed);
    }

    private void touch(ChunkPos chunk) {
        Held h = held.remove(chunk);
        if (h != null) held.put(chunk, h);
    }

    private void recordLatency(Held heldChunk) {
        if (loadLatencyListener == null || heldChunk == null) return;
        long ms = Math.max(0L, (System.nanoTime() - heldChunk.requestedAtNanos) / 1_000_000L);
        loadLatencyListener.accept(ms);
    }

    private boolean isChunkLoaded(ChunkPos chunk) {
        return level.getChunkManager().isChunkLoaded(chunk.x, chunk.z);
    }

    public static ChunkPos chunkOf(BlockPos pos) {
        return new ChunkPos(ChunkSectionPos.getSectionCoord(pos.getX()), ChunkSectionPos.getSectionCoord(pos.getZ()));
    }

    private static final class Held {
        final CompletableFuture<?> future;
        final long requestedAtNanos;

        Held(CompletableFuture<?> future, long requestedAtNanos) {
            this.future = future;
            this.requestedAtNanos = requestedAtNanos;
        }
    }
}
