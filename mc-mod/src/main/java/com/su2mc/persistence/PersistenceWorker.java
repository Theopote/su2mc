package com.su2mc.persistence;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Single-thread bounded persistence executor (C04–C08).
 * Queue capacity 4; submit rejects when full (backpressure).
 */
public final class PersistenceWorker {
    public static final int QUEUE_CAPACITY = 4;

    private final LinkedBlockingQueue<Runnable> queue;
    private final ExecutorService executor;
    private final AtomicBoolean shutdown = new AtomicBoolean(false);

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
        CompletableFuture<PersistenceResult> future = new CompletableFuture<>();
        try {
            executor.execute(() -> {
                long started = System.nanoTime();
                boolean forceExecuted = false;
                try {
                    forceExecuted = execute(task);
                    future.complete(PersistenceResult.ok(task, System.nanoTime() - started, forceExecuted));
                } catch (IOException e) {
                    future.complete(PersistenceResult.failed(task, e, System.nanoTime() - started, forceExecuted));
                } catch (Throwable t) {
                    future.complete(PersistenceResult.failed(
                            task,
                            new IOException(t.getMessage(), t),
                            System.nanoTime() - started,
                            forceExecuted));
                }
            });
        } catch (RejectedExecutionException e) {
            return CompletableFuture.failedFuture(e);
        }
        return future;
    }

    public boolean isShutdown() {
        return shutdown.get();
    }

    public int queuedTasks() {
        return queue.size();
    }

    public boolean queueFull() {
        return queue.remainingCapacity() == 0;
    }

    /**
     * Stop accepting work, drain or time-bound cancel (C08).
     */
    public void shutdownGracefully(long timeoutMs) {
        if (!shutdown.compareAndSet(false, true)) return;
        executor.shutdown();
        try {
            if (!executor.awaitTermination(Math.max(1L, timeoutMs), TimeUnit.MILLISECONDS)) {
                executor.shutdownNow();
                executor.awaitTermination(Math.max(1L, timeoutMs), TimeUnit.MILLISECONDS);
            }
        } catch (InterruptedException e) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    /** @return whether a force was executed */
    private static boolean execute(PersistenceTask task) throws IOException {
        return switch (task.kind()) {
            case APPEND_BYTES -> {
                doAppend(task.target(), task.payload(), task.failToken());
                yield false;
            }
            case FORCE -> {
                doForce(task.target(), task.failToken());
                yield true;
            }
            case ATOMIC_WRITE, COMPACT_REWRITE -> {
                doAtomicWrite(task.target(), task.payload(), task.failToken());
                yield true;
            }
        };
    }

    static void doAppend(Path target, byte[] bytes, String failToken) throws IOException {
        PersistenceIoFault.maybeFailWrite(failToken);
        try (FileChannel channel = FileChannel.open(target,
                StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
            ByteBuffer buffer = ByteBuffer.wrap(bytes);
            while (buffer.hasRemaining()) {
                int written = channel.write(buffer);
                if (written < 0) throw new IOException("channel closed during append");
            }
        }
    }

    static void doForce(Path target, String failToken) throws IOException {
        PersistenceIoFault.maybeFailForce(failToken);
        if (!Files.isRegularFile(target)) return;
        try (FileChannel channel = FileChannel.open(target, StandardOpenOption.WRITE)) {
            channel.force(true);
        }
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
