package com.su2mc.persistence;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Single-thread bounded persistence executor.
 * Queue capacity 4; submit rejects when full (backpressure).
 * Shutdown completes outstanding Futures as cancelled/failed (D02).
 */
public final class PersistenceWorker {
    public static final int QUEUE_CAPACITY = 4;

    private final LinkedBlockingQueue<Runnable> queue;
    private final ThreadPoolExecutor executor;
    private final AtomicBoolean shutdown = new AtomicBoolean(false);
    private final ConcurrentHashMap<Long, CompletableFuture<PersistenceResult>> pending = new ConcurrentHashMap<>();
    private final AtomicLong nextSubmitId = new AtomicLong(1);
    private final AtomicBoolean appendBlocked = new AtomicBoolean(false);
    private final AtomicLong tasksStarted = new AtomicLong(0);

    public PersistenceWorker() {
        this.queue = new LinkedBlockingQueue<>(QUEUE_CAPACITY);
        this.executor = new ThreadPoolExecutor(
                1,
                1,
                0L,
                TimeUnit.MILLISECONDS,
                queue,
                r -> {
                    Thread t = new Thread(r, "su2mc-persistence");
                    t.setDaemon(true);
                    return t;
                },
                new ThreadPoolExecutor.AbortPolicy()
        );
    }

    public long nextTaskId() {
        return nextSubmitId.getAndIncrement();
    }

    public boolean appendBlocked() {
        return appendBlocked.get();
    }

    public void clearAppendBlock() {
        appendBlocked.set(false);
    }

    /** True when no queued work and no running task. */
    public boolean isIdle() {
        return queue.isEmpty() && executor.getActiveCount() == 0 && pending.isEmpty();
    }

    /**
     * Submit immutable disk work. Returns a failed future with
     * {@link RejectedExecutionException} when the queue is full or shut down.
     */
    public CompletableFuture<PersistenceResult> submit(PersistenceTask task) {
        Objects.requireNonNull(task, "task");
        if (shutdown.get()) {
            return CompletableFuture.failedFuture(
                    new RejectedExecutionException("PersistenceWorker shut down"));
        }
        if (appendBlocked.get() && task.kind() == PersistenceTask.Kind.APPEND_BYTES) {
            return CompletableFuture.completedFuture(PersistenceResult.failed(
                    task, new IOException("WAL append blocked after truncate failure"), 0L, false));
        }
        long submitId = nextSubmitId.getAndIncrement();
        long t0 = System.nanoTime();
        CompletableFuture<PersistenceResult> future = new CompletableFuture<>();
        pending.put(submitId, future);
        try {
            executor.execute(() -> {
                long t1 = System.nanoTime();
                tasksStarted.incrementAndGet();
                boolean forceExecuted = false;
                try {
                    forceExecuted = execute(task);
                    long t2 = System.nanoTime();
                    PersistenceResult ok = PersistenceResult.ok(task, t2 - t1, forceExecuted);
                    ok = ok.withTiming(t0, t1, t2, System.nanoTime());
                    future.complete(ok);
                } catch (IOException e) {
                    long t2 = System.nanoTime();
                    PersistenceResult failed = PersistenceResult.failed(task, e, t2 - t1, forceExecuted);
                    failed = failed.withTiming(t0, t1, t2, System.nanoTime());
                    future.complete(failed);
                } catch (Throwable t) {
                    long t2 = System.nanoTime();
                    PersistenceResult failed = PersistenceResult.failed(
                            task,
                            new IOException(t.getMessage(), t),
                            t2 - t1,
                            forceExecuted);
                    failed = failed.withTiming(t0, t1, t2, System.nanoTime());
                    future.complete(failed);
                } finally {
                    pending.remove(submitId, future);
                }
            });
        } catch (RejectedExecutionException e) {
            pending.remove(submitId, future);
            return CompletableFuture.failedFuture(e);
        }
        return future;
    }

    public boolean isShutdown() {
        return shutdown.get();
    }

    public boolean isTerminated() {
        return executor.isTerminated();
    }

    public int queuedTasks() {
        return queue.size();
    }

    public boolean queueFull() {
        return queue.remainingCapacity() == 0;
    }

    /**
     * Stop accepting work; cancel queued Futures; interrupt running work (D02).
     * {@code timeoutMs} is a single monotonic budget for graceful wait + forced wait (EC-R04).
     * @return true if terminated within timeout
     */
    public boolean shutdownGracefully(long timeoutMs) {
        if (!shutdown.compareAndSet(false, true)) {
            return executor.isTerminated();
        }
        long budgetMs = Math.max(1L, timeoutMs);
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budgetMs);
        executor.shutdown();
        try {
            long gracefulBudget = budgetMs >= 100L ? Math.max(1L, (budgetMs * 85L) / 100L) : budgetMs;
            long remaining = Math.min(gracefulBudget, Math.max(1L, remainingMs(deadlineNanos)));
            if (!executor.awaitTermination(remaining, TimeUnit.MILLISECONDS)) {
                List<Runnable> leftover = executor.shutdownNow();
                failLeftover(leftover, new IOException("PersistenceWorker shutdown cancelled"));
                long postCancelBudget = Math.max(50L, remainingMs(deadlineNanos));
                executor.awaitTermination(postCancelBudget, TimeUnit.MILLISECONDS);
            }
        } catch (InterruptedException e) {
            List<Runnable> leftover = executor.shutdownNow();
            failLeftover(leftover, new IOException("PersistenceWorker interrupted during shutdown", e));
            Thread.currentThread().interrupt();
        }
        // Any futures still pending (race) complete as cancelled.
        IOException cancelled = new IOException("PersistenceWorker shut down");
        for (CompletableFuture<PersistenceResult> future : new ArrayList<>(pending.values())) {
            if (!future.isDone()) {
                future.completeExceptionally(new RejectedExecutionException(cancelled));
            }
        }
        pending.clear();
        return executor.isTerminated();
    }

    /** Milliseconds left until deadline; 0 when past (EC-R15 — do not clamp to 1). */
    private static long remainingMs(long deadlineNanos) {
        long left = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
        return Math.max(0L, left);
    }

    private void failLeftover(List<Runnable> leftover, IOException cause) {
        // Runnables may not expose futures; pending map covers submit-tracked work.
        for (CompletableFuture<PersistenceResult> future : new ArrayList<>(pending.values())) {
            if (!future.isDone()) {
                future.completeExceptionally(new RejectedExecutionException(cause));
            }
        }
        if (leftover != null) leftover.clear();
    }

    /** @return whether a force was executed */
    private boolean execute(PersistenceTask task) throws IOException {
        return switch (task.kind()) {
            case APPEND_BYTES -> {
                WalDisk.appendBytes(task.target(), task.payload(), task.failToken(), appendBlocked);
                yield false;
            }
            case FORCE -> {
                WalDisk.force(task.target(), task.failToken());
                yield true;
            }
            case ATOMIC_WRITE, COMPACT_REWRITE -> {
                doAtomicWrite(task.target(), task.payload(), task.failToken());
                yield true;
            }
            case OWNED_CHECKPOINT -> {
                PersistenceIoFault.maybeFailWrite(task.failToken());
                new com.su2mc.OwnedCheckpoint(task.target()).saveBytes(task.payload());
                yield true;
            }
            case OWNED_CHECKPOINT_ENCODE -> {
                PersistenceIoFault.maybeFailWrite(task.failToken());
                byte[] bytes = OwnedCheckpointEncode.toRootJson(
                        task.coveredLsn(),
                        task.ownedEntries() == null ? List.of() : task.ownedEntries());
                new com.su2mc.OwnedCheckpoint(task.target()).saveBytes(bytes);
                yield true;
            }
            case TEST_HOLD -> {
                PersistenceIoFault.runUninterruptibleHold();
                yield false;
            }
            case COMPACT_WAL -> {
                PersistenceIoFault.maybeFailWrite(task.failToken());
                WalCompactCompute.Result compact = WalCompactCompute.compute(
                        task.target(), task.compactLsn(), task.ownedCheckpointLsn(),
                        task.protectUndoIds());
                if (compact.deleteJournal()) {
                    Files.deleteIfExists(task.target());
                } else {
                    doAtomicWrite(task.target(), compact.bytes(), task.failToken());
                }
                yield true;
            }
        };
    }

    static void doAtomicWrite(Path target, byte[] bytes, String failToken) throws IOException {
        PersistenceIoFault.maybeFailWrite(failToken);
        Path temp = target.resolveSibling(target.getFileName().toString() + ".tmp");
        Files.write(temp, bytes, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
        PersistenceIoFault.maybeFailForce(failToken);
        try (FileChannel channel = FileChannel.open(temp, StandardOpenOption.WRITE)) {
            channel.force(true);
        }
        try {
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
