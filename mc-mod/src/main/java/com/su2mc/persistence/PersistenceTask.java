package com.su2mc.persistence;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

/**
 * Immutable disk work unit for {@link PersistenceWorker}. Bytes/paths are
 * already prepared on the server thread — the worker never touches game state.
 * G06: owned encode + WAL compact parse/filter may also run on the worker.
 */
public final class PersistenceTask {
    public enum Kind {
        APPEND_BYTES,
        FORCE,
        ATOMIC_WRITE,
        COMPACT_REWRITE,
        /** Owned checkpoint primary+bak promote (E06) — payload is final JSON bytes. */
        OWNED_CHECKPOINT,
        /** G06: sort+JSON encode owned entries then write primary+bak. */
        OWNED_CHECKPOINT_ENCODE,
        /** G06: read/parse/filter/rewrite batch WAL through compactLsn on the Worker. */
        COMPACT_WAL,
        /** EC-R13 test-only: uninterruptible hold until PersistenceIoFault.releaseHold(). */
        TEST_HOLD
    }

    private final Kind kind;
    private final PersistenceContext context;
    private final Path target;
    private final byte[] payload;
    private final String failToken;
    private final long coveredLsn;
    private final long compactLsn;
    private final long ownedCheckpointLsn;
    private final List<OwnedCheckpointEncode.Entry> ownedEntries;
    private final List<String> protectUndoIds;

    private PersistenceTask(
            Kind kind,
            PersistenceContext context,
            Path target,
            byte[] payload,
            String failToken,
            long coveredLsn,
            long compactLsn,
            long ownedCheckpointLsn,
            List<OwnedCheckpointEncode.Entry> ownedEntries,
            List<String> protectUndoIds
    ) {
        this.kind = Objects.requireNonNull(kind, "kind");
        this.context = Objects.requireNonNull(context, "context");
        this.target = target;
        this.payload = payload == null ? null : payload.clone();
        this.failToken = failToken;
        this.coveredLsn = coveredLsn;
        this.compactLsn = compactLsn;
        this.ownedCheckpointLsn = ownedCheckpointLsn;
        this.ownedEntries = ownedEntries == null ? null : List.copyOf(ownedEntries);
        this.protectUndoIds = protectUndoIds == null || protectUndoIds.isEmpty()
                ? null : List.copyOf(protectUndoIds);
    }

    public static PersistenceTask appendBytes(PersistenceContext context, Path target, byte[] bytes, String failToken) {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(bytes, "bytes");
        return new PersistenceTask(Kind.APPEND_BYTES, context, target, bytes, failToken, 0, 0, 0, null, null);
    }

    public static PersistenceTask force(PersistenceContext context, Path target, String failToken) {
        Objects.requireNonNull(target, "target");
        return new PersistenceTask(Kind.FORCE, context, target, null, failToken, 0, 0, 0, null, null);
    }

    public static PersistenceTask atomicWrite(PersistenceContext context, Path target, byte[] bytes, String failToken) {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(bytes, "bytes");
        return new PersistenceTask(Kind.ATOMIC_WRITE, context, target, bytes, failToken, 0, 0, 0, null, null);
    }

    public static PersistenceTask compactRewrite(PersistenceContext context, Path target, byte[] bytes, String failToken) {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(bytes, "bytes");
        return new PersistenceTask(Kind.COMPACT_REWRITE, context, target, bytes, failToken, 0, 0, 0, null, null);
    }

    /** {@code target} is the stateFile sibling root used to resolve owned primary/bak. */
    public static PersistenceTask ownedCheckpoint(PersistenceContext context, Path stateFile, byte[] rootJson, String failToken) {
        Objects.requireNonNull(stateFile, "stateFile");
        Objects.requireNonNull(rootJson, "rootJson");
        return new PersistenceTask(Kind.OWNED_CHECKPOINT, context, stateFile, rootJson, failToken, 0, 0, 0, null, null);
    }

    /** G06: Worker sorts/encodes {@code entries} then writes owned checkpoint. */
    public static PersistenceTask ownedCheckpointEncode(
            PersistenceContext context,
            Path stateFile,
            long coveredLsn,
            List<OwnedCheckpointEncode.Entry> entries,
            String failToken
    ) {
        Objects.requireNonNull(stateFile, "stateFile");
        Objects.requireNonNull(entries, "entries");
        return new PersistenceTask(
                Kind.OWNED_CHECKPOINT_ENCODE, context, stateFile, null, failToken,
                coveredLsn, 0, 0, entries, null);
    }

    /** G06: Worker reads/parses/filters/rewrites the batch WAL. */
    public static PersistenceTask compactWal(
            PersistenceContext context,
            Path journal,
            long compactLsn,
            long ownedCheckpointLsn,
            String failToken
    ) {
        return compactWal(context, journal, compactLsn, ownedCheckpointLsn, null, failToken);
    }

    /** U44: protect unacked undo_id spans during compact. */
    public static PersistenceTask compactWal(
            PersistenceContext context,
            Path journal,
            long compactLsn,
            long ownedCheckpointLsn,
            List<String> protectUndoIds,
            String failToken
    ) {
        Objects.requireNonNull(journal, "journal");
        return new PersistenceTask(
                Kind.COMPACT_WAL, context, journal, null, failToken,
                0, compactLsn, ownedCheckpointLsn, null, protectUndoIds);
    }

    /** EC-R13: block the worker until {@link PersistenceIoFault#releaseHold()}. */
    public static PersistenceTask testHold(PersistenceContext context) {
        return new PersistenceTask(
                Kind.TEST_HOLD, context, context.stateFile(), null, "test-hold",
                0, 0, 0, null, null);
    }

    public Kind kind() { return kind; }
    public PersistenceContext context() { return context; }
    public Path target() { return target; }
    public byte[] payload() { return payload == null ? null : payload.clone(); }
    public String failToken() { return failToken; }
    public long coveredLsn() { return coveredLsn; }
    public long compactLsn() { return compactLsn; }
    public long ownedCheckpointLsn() { return ownedCheckpointLsn; }
    public List<OwnedCheckpointEncode.Entry> ownedEntries() {
        return ownedEntries;
    }
    public List<String> protectUndoIds() { return protectUndoIds; }
}
