package com.su2mc.persistence;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * G06: sort + JSON encode owned checkpoint entries on the Worker thread.
 * Coordinates are plain ints — no Minecraft types on the persistence path.
 */
public final class OwnedCheckpointEncode {
    private OwnedCheckpointEncode() {}

    public record Entry(int x, int y, int z, String block) {}

    public static byte[] toRootJson(long coveredLsn, List<Entry> entries) {
        List<Entry> ordered = new ArrayList<>(entries);
        ordered.sort(Comparator.comparingInt(Entry::x)
                .thenComparingInt(Entry::y)
                .thenComparingInt(Entry::z));
        JsonArray owned = new JsonArray();
        for (Entry e : ordered) {
            JsonObject row = new JsonObject();
            JsonArray pos = new JsonArray();
            pos.add(e.x());
            pos.add(e.y());
            pos.add(e.z());
            row.add("pos", pos);
            row.addProperty("block", e.block());
            owned.add(row);
        }
        JsonObject root = new JsonObject();
        root.addProperty("lsn", coveredLsn);
        root.add("owned", owned);
        return root.toString().getBytes(StandardCharsets.UTF_8);
    }
}
