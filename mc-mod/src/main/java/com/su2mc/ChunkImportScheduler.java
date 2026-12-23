package com.su2mc;

import net.minecraft.server.world.ChunkTicketType;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.util.math.ChunkSectionPos;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.LongConsumer;

/**
 * Multi-ticket demand-priority sliding window (Wave B wrap-up I02/I03/I07).
 * Loads early but never mutates blocks — SyncBridge keeps Batch/WAL ordering.
 */
public final class ChunkImportScheduler {
    public static final int DEFAULT_PREFETCH = 2;
    public static final int DEFAULT_MAX_TICKETS = 3;

    /**
     * Never expires. A 6000-tick ticket was removed by vanilla once the chunk was savable,
     * while {@code held} still blocked a new request — sync then waited forever.
     * Same flags as {@link ChunkTicketType#PLAYER_LOADING}: load to FULL, no simulation.
     */
    static final ChunkTicketType IMPORT_TICKET =
            new ChunkTicketType(ChunkTicketType.NO_EXPIRATION, ChunkTicketType.FOR_LOADING);

    private ServerWorld level;
    private final int maxTickets;
    private final int prefetchLimit;
    private final LinkedHashMap<ChunkPos, Held> held = new LinkedHashMap<>();
    /** Chunks previously ticketed this world bind — used for reload counting. */
    private final Set<ChunkPos> everRequested = new HashSet<>();
    private ChunkPos focus;
    private boolean failed;
    private LongConsumer activeTicketsListener;
    private LongConsumer ticketRequestListener;
    private LongConsumer ticketReleaseListener;
    private LongConsumer reloadListener;
    private LongConsumer prefetchHitListener;
    private LongConsumer waitCheckListener;
    private LongConsumer loadLatencyListener;
    private LongConsumer holdLatencyListener;
    /** Wait-tick callback — SyncBridge dedupes to once per game tick. */
    private Runnable waitTickListener;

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
            everRequested.clear();
            this.level = level;
        }
    }

    public void setWaitListener(Runnable waitTickListener) { this.waitTickListener = waitTickListener; }
    public void setTicketRequestListener(LongConsumer listener) { this.ticketRequestListener = listener; }
    public void setTicketReleaseListener(LongConsumer listener) { this.ticketReleaseListener = listener; }
    public void setReloadListener(LongConsumer listener) { this.reloadListener = listener; }
    public void setPrefetchHitListener(LongConsumer listener) { this.prefetchHitListener = listener; }
    public void setWaitCheckListener(LongConsumer listener) { this.waitCheckListener = listener; }
    public void setLoadLatencyListener(LongConsumer listener) { this.loadLatencyListener = listener; }
    public void setHoldLatencyListener(LongConsumer listener) { this.holdLatencyListener = listener; }
    public void setActiveTicketsListener(LongConsumer listener) { this.activeTicketsListener = listener; }

    public ChunkPos focus() { return focus; }
    public boolean isFailed() { return failed; }
    public void clearFailed() { failed = false; }
    public int heldCount() { return held.size(); }
    public int maxTickets() { return maxTickets; }
    public int prefetchLimit() { return prefetchLimit; }

    public Set<ChunkPos> held() {
        return Collections.unmodifiableSet(new LinkedHashSet<>(held.keySet()));
    }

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

    public boolean ensure(BlockPos pos) {
        return ensure(chunkOf(pos), true);
    }

    public boolean ensure(ChunkPos chunk) {
        return ensure(chunk, true);
    }

    public boolean ensure(ChunkPos chunk, boolean asFocus) {
        Objects.requireNonNull(chunk, "chunk");
        if (level == null) return false;
        noteReady(chunk);
        if (isChunkLoaded(chunk)) {
            if (asFocus) focus = chunk;
            consumePrefetchHit(chunk);
            return true;
        }
        if (waitCheckListener != null) waitCheckListener.accept(1);
        if (waitTickListener != null) waitTickListener.run();

        if (asFocus) {
            if (focus != null && !focus.equals(chunk) && held.containsKey(focus) && !isChunkLoaded(focus)) {
                Held focusHeld = held.get(focus);
                // In-flight load of the current focus: do not abandon it for another chunk.
                if (focusHeld != null && focusHeld.future != null && !focusHeld.future.isDone()) return false;
                if (focusHeld != null && focusHeld.future != null && focusHeld.future.isCompletedExceptionally()) {
                    failed = true;
                    release(focus, Set.of());
                    return false;
                }
                // Finished ticket, chunk still not addressable. Drop it so this request can proceed.
                release(focus, Set.of());
            }
            focus = chunk;
        }

        Held existing = held.get(chunk);
        if (existing != null) {
            if (existing.future != null && existing.future.isCompletedExceptionally()) {
                failed = true;
                release(chunk, Set.of());
                return false;
            }
            if (existing.future != null && existing.future.isDone() && !isChunkLoaded(chunk)) {
                if (existing.rearmed) {
                    failed = true;
                    release(chunk, Set.of());
                    return false;
                }
                // One fresh ticket. A completed future is not proof the chunk stayed loaded.
                release(chunk, Set.of());
                if (requestTicket(chunk, asFocus, Set.of(chunk))) {
                    Held again = held.get(chunk);
                    if (again != null) again.rearmed = true;
                }
                return false;
            }
            return false;
        }

        requestTicket(chunk, asFocus, Set.of(chunk));
        return false;
    }

    /**
     * J01 demand-priority window: protect only {@code protectedChunks} (focus + PREPARED / prior WAITING),
     * admit limited {@code ahead} prefetch. Never put the full remaining WAITING set into protect —
     * that filtered every prefetch candidate (Wave B P1-01).
     */
    public void syncWindow(ChunkPos newFocus, Collection<ChunkPos> protectedChunks, Collection<ChunkPos> ahead) {
        if (level == null) return;
        Set<ChunkPos> mustKeep = new LinkedHashSet<>();
        if (newFocus != null) {
            focus = newFocus;
            mustKeep.add(newFocus);
        }
        if (protectedChunks != null) {
            for (ChunkPos c : protectedChunks) {
                if (mustKeep.size() >= maxTickets) break;
                if (c != null) mustKeep.add(c);
            }
        }
        List<ChunkPos> prefetchTargets = new ArrayList<>();
        if (ahead != null) {
            for (ChunkPos c : ahead) {
                if (c == null || mustKeep.contains(c)) continue;
                if (prefetchTargets.size() >= prefetchLimit) break;
                prefetchTargets.add(c);
            }
        }
        // desired = protect first (capped to maxTickets), then ahead trimmed to maxTickets.
        Set<ChunkPos> desired = new LinkedHashSet<>(mustKeep);
        List<ChunkPos> admittedPrefetch = new ArrayList<>();
        for (ChunkPos c : prefetchTargets) {
            if (desired.size() >= maxTickets) break;
            if (desired.add(c)) admittedPrefetch.add(c);
        }

        for (ChunkPos heldChunk : new ArrayList<>(held.keySet())) {
            if (!desired.contains(heldChunk)) {
                release(heldChunk, mustKeep);
            }
        }

        if (newFocus != null) {
            if (!held.containsKey(newFocus) && !isChunkLoaded(newFocus)) {
                requestTicket(newFocus, true, mustKeep);
            } else {
                noteReady(newFocus);
            }
        }
        for (ChunkPos c : admittedPrefetch) {
            if (!held.containsKey(c) && !isChunkLoaded(c)) {
                requestTicket(c, false, mustKeep);
            } else {
                noteReady(c);
            }
        }
        noteActive();
    }

    /** Prefetch helpers for callers that have not built a full window yet. */
    public void prefetch(Collection<ChunkPos> upcoming) {
        if (level == null || prefetchLimit <= 0 || upcoming == null || upcoming.isEmpty()) return;
        Set<ChunkPos> keep = new HashSet<>();
        if (focus != null) keep.add(focus);
        keep.addAll(held.keySet());
        int added = 0;
        for (ChunkPos chunk : upcoming) {
            if (chunk == null || (focus != null && chunk.equals(focus))) continue;
            if (isChunkLoaded(chunk) || held.containsKey(chunk)) {
                noteReady(chunk);
                continue;
            }
            if (added >= prefetchLimit) break;
            if (requestTicket(chunk, false, keep)) added++;
        }
    }

    public void release(ChunkPos chunk) {
        release(chunk, Set.of());
    }

    public void releaseAll() {
        List<ChunkPos> keys = new ArrayList<>(held.keySet());
        for (ChunkPos chunk : keys) release(chunk, Set.of());
        focus = null;
        failed = false;
        noteActive();
    }

    public void releasePrefetchOnly() {
        List<ChunkPos> drop = new ArrayList<>();
        for (ChunkPos chunk : held.keySet()) {
            if (focus == null || !chunk.equals(focus)) drop.add(chunk);
        }
        for (ChunkPos chunk : drop) release(chunk, focus == null ? Set.of() : Set.of(focus));
    }

    private void release(ChunkPos chunk, Set<ChunkPos> protectedChunks) {
        if (chunk == null) return;
        if (protectedChunks != null && protectedChunks.contains(chunk)) return;
        Held removed = held.remove(chunk);
        if (removed != null) {
            if (removed.future != null && !removed.future.isDone()) removed.future.cancel(false);
            if (level != null) {
                level.getChunkManager().removeTicket(IMPORT_TICKET, chunk, 0);
                if (ticketReleaseListener != null) ticketReleaseListener.accept(1);
                recordHoldLatency(removed);
            }
        }
        if (chunk.equals(focus)) focus = null;
        noteActive();
    }

    private boolean requestTicket(ChunkPos chunk, boolean asFocus, Set<ChunkPos> protectedChunks) {
        if (held.containsKey(chunk)) {
            noteReady(chunk);
            return true;
        }
        while (held.size() >= maxTickets && !held.containsKey(chunk)) {
            if (!evictOne(protectedChunks, chunk)) return false;
        }
        boolean reload = everRequested.contains(chunk);
        long now = System.nanoTime();
        // addChunkLoadingTicket also calls updateChunks(), which flushes every pending
        // chunk holder on this thread (TicketDistanceLevelPropagator.update(Integer.MAX_VALUE)).
        // After a view-distance change that flush does not return, so the server tick,
        // the 60s chunk timeout, and UI reconnect never run. addTicket only records the
        // ticket; ServerChunkManager.tick promotes the chunk on later world ticks.
        // The future stays incomplete until the chunk is actually addressable. A vanilla
        // loading future can complete while isChunkLoaded is still false, and the rearm
        // path would then treat that as a failed load on the next tick.
        CompletableFuture<Void> ready = new CompletableFuture<>();
        level.getChunkManager().addTicket(IMPORT_TICKET, chunk, 0);
        Held entry = new Held(ready, now, !asFocus);
        held.put(chunk, entry);
        everRequested.add(chunk);
        if (ticketRequestListener != null) ticketRequestListener.accept(1);
        if (reload && reloadListener != null) reloadListener.accept(1);
        if (asFocus) focus = chunk;
        noteActive();
        if (isChunkLoaded(chunk)) noteReady(chunk);
        return true;
    }

    /** Evict a non-protected, non-focus prefetch/idle ticket. Never evict remaining-ops chunks. */
    private boolean evictOne(Set<ChunkPos> protectedChunks, ChunkPos needed) {
        for (ChunkPos candidate : new ArrayList<>(held.keySet())) {
            if (candidate.equals(needed)) return true;
            if (focus != null && candidate.equals(focus)) continue;
            if (protectedChunks != null && protectedChunks.contains(candidate)) continue;
            release(candidate, protectedChunks);
            return held.size() < maxTickets;
        }
        return held.size() < maxTickets || held.containsKey(needed);
    }

    private void noteReady(ChunkPos chunk) {
        Held h = held.get(chunk);
        if (h == null || !isChunkLoaded(chunk)) return;
        if (h.future != null && !h.future.isDone()) h.future.complete(null);
        if (h.loadedAtNanos == 0) {
            h.loadedAtNanos = System.nanoTime();
            if (loadLatencyListener != null) {
                long ms = Math.max(0L, (h.loadedAtNanos - h.requestedAtNanos) / 1_000_000L);
                loadLatencyListener.accept(ms);
            }
        }
    }

    private void consumePrefetchHit(ChunkPos chunk) {
        Held h = held.get(chunk);
        if (h == null || !h.prefetch || h.prefetchConsumed) return;
        h.prefetchConsumed = true;
        if (prefetchHitListener != null) prefetchHitListener.accept(1);
    }

    private void recordHoldLatency(Held heldChunk) {
        if (holdLatencyListener == null || heldChunk == null) return;
        long ms = Math.max(0L, (System.nanoTime() - heldChunk.requestedAtNanos) / 1_000_000L);
        holdLatencyListener.accept(ms);
    }

    private void noteActive() {
        if (activeTicketsListener != null) activeTicketsListener.accept(held.size());
    }

    private boolean isChunkLoaded(ChunkPos chunk) {
        return level.getChunkManager().isChunkLoaded(chunk.x, chunk.z);
    }

    public static ChunkPos chunkOf(BlockPos pos) {
        return new ChunkPos(ChunkSectionPos.getSectionCoord(pos.getX()), ChunkSectionPos.getSectionCoord(pos.getZ()));
    }

    private static final class Held {
        final CompletableFuture<Void> future;
        final long requestedAtNanos;
        final boolean prefetch;
        long loadedAtNanos;
        boolean prefetchConsumed;
        /** Already replaced once after a completed future left the chunk unloaded. */
        boolean rearmed;

        Held(CompletableFuture<Void> future, long requestedAtNanos, boolean prefetch) {
            this.future = future;
            this.requestedAtNanos = requestedAtNanos;
            this.prefetch = prefetch;
        }
    }
}
