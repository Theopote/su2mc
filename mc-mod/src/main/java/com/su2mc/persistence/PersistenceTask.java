package com.su2mc.persistence;

import java.nio.file.Path;
import java.util.Objects;

/**
 * Immutable disk work unit for {@link PersistenceWorker}. Bytes/paths are
 * already prepared on the server thread — the worker never touches game state.
 */
public final class PersistenceTask {
    public enum Kind {
        APPEND_BYTES,
        FORCE,
        ATOMIC_WRITE,
        COMPACT_REWRITE,
        /** Owned checkpoint primary+bak promote (E06). */
        OWNED_CHECKPOINT
    }

    private final Kind kind;
    private final PersistenceContext context;
    private final Path target;
    private final byte[] payload;
    private final String failToken;

    private PersistenceTask(Kind kind, PersistenceContext context, Path target, byte[] payload, String failToken) {
        this.kind = Objects.requireNonNull(kind, "kind");
        this.context = Objects.requireNonNull(context, "context");
        this.target = target;
        this.payload = payload == null ? null : payload.clone();
        this.failToken = failToken;
    }

    public static PersistenceTask appendBytes(PersistenceContext context, Path target, byte[] bytes, String failToken) {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(bytes, "bytes");
        return new PersistenceTask(Kind.APPEND_BYTES, context, target, bytes, failToken);
    }

    public static PersistenceTask force(PersistenceContext context, Path target, String failToken) {
        Objects.requireNonNull(target, "target");
        return new PersistenceTask(Kind.FORCE, context, target, null, failToken);
    }

    public static PersistenceTask atomicWrite(PersistenceContext context, Path target, byte[] bytes, String failToken) {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(bytes, "bytes");
        return new PersistenceTask(Kind.ATOMIC_WRITE, context, target, bytes, failToken);
    }

    public static PersistenceTask compactRewrite(PersistenceContext context, Path target, byte[] bytes, String failToken) {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(bytes, "bytes");
        return new PersistenceTask(Kind.COMPACT_REWRITE, context, target, bytes, failToken);
    }

    /** {@code target} is the stateFile sibling root used to resolve owned primary/bak. */
    public static PersistenceTask ownedCheckpoint(PersistenceContext context, Path stateFile, byte[] rootJson, String failToken) {
        Objects.requireNonNull(stateFile, "stateFile");
        Objects.requireNonNull(rootJson, "rootJson");
        return new PersistenceTask(Kind.OWNED_CHECKPOINT, context, stateFile, rootJson, failToken);
    }

    public Kind kind() { return kind; }
    public PersistenceContext context() { return context; }
    public Path target() { return target; }
    public byte[] payload() { return payload == null ? null : payload.clone(); }
    public String failToken() { return failToken; }
}
