package com.su2mc.persistence;

import java.nio.file.Path;
import java.util.Objects;

/**
 * Immutable identity for a persistence generation — results must match before
 * applying memory side effects on the server thread (C07).
 */
public record PersistenceContext(
        String worldId,
        String sessionId,
        int generation,
        Path stateFile
) {
    public PersistenceContext {
        Objects.requireNonNull(stateFile, "stateFile");
    }

    public boolean matches(PersistenceContext other) {
        if (other == null) return false;
        return generation == other.generation
                && Objects.equals(worldId, other.worldId)
                && Objects.equals(sessionId, other.sessionId)
                && Objects.equals(stateFile, other.stateFile);
    }
}
