package com.su2mc.persistence;

import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * G06: sort + stream-encode owned checkpoint entries on the Worker thread
 * without building a huge Gson DOM tree (prevents multi-hundred-MB GC pauses).
 */
public final class OwnedCheckpointEncode {
    private OwnedCheckpointEncode() {}

    public record Entry(int x, int y, int z, String block) {}

    public static byte[] toRootJson(long coveredLsn, List<Entry> entries) {
        List<Entry> ordered = sortedCopy(entries);
        // Each entry is ~48 bytes; pre-size StringBuilder to avoid repeated array copies.
        int cap = Math.min(Integer.MAX_VALUE - 64, 32 + ordered.size() * 52);
        StringBuilder sb = new StringBuilder(Math.max(64, cap));
        sb.append("{\"lsn\":").append(coveredLsn).append(",\"owned\":[");
        appendOwnedEntries(sb, ordered);
        sb.append("]}");
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    /** Stream-encode just the sorted owned JSON array without building a Gson DOM tree. */
    public static String toOwnedArrayJson(List<Entry> entries) {
        List<Entry> ordered = sortedCopy(entries);
        int cap = Math.min(Integer.MAX_VALUE - 64, 16 + ordered.size() * 52);
        StringBuilder sb = new StringBuilder(Math.max(16, cap));
        sb.append('[');
        appendOwnedEntries(sb, ordered);
        sb.append(']');
        return sb.toString();
    }

    private static List<Entry> sortedCopy(List<Entry> entries) {
        List<Entry> ordered = new ArrayList<>(entries);
        ordered.sort(Comparator.comparingInt(Entry::x)
                .thenComparingInt(Entry::y)
                .thenComparingInt(Entry::z));
        return ordered;
    }

    private static void appendOwnedEntries(StringBuilder sb, List<Entry> ordered) {
        for (int i = 0; i < ordered.size(); i++) {
            if (i > 0) sb.append(',');
            Entry e = ordered.get(i);
            sb.append("{\"pos\":[").append(e.x()).append(',').append(e.y()).append(',').append(e.z()).append("],\"block\":");
            appendJsonString(sb, e.block());
            sb.append('}');
        }
    }

    /**
     * Stream-encode the full checkpoint JSON directly to a {@link Writer} (64 KB buffer)
     * so multi-million-block worlds never allocate multi-hundred-MB String/byte[] copies.
     */
    public static void writeRootJson(long coveredLsn, List<Entry> entries, Writer out) throws IOException {
        List<Entry> ordered = sortedCopy(entries);
        out.write("{\"lsn\":");
        out.write(Long.toString(coveredLsn));
        out.write(",\"owned\":[");
        for (int i = 0; i < ordered.size(); i++) {
            if (i > 0) out.write(',');
            Entry e = ordered.get(i);
            out.write("{\"pos\":[");
            out.write(Integer.toString(e.x()));
            out.write(',');
            out.write(Integer.toString(e.y()));
            out.write(',');
            out.write(Integer.toString(e.z()));
            out.write("],\"block\":");
            writeJsonString(out, e.block());
            out.write('}');
        }
        out.write("]}");
    }

    private static void writeJsonString(Writer out, String s) throws IOException {
        out.write('"');
        if (s != null) {
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c == '"' || c == '\\') {
                    out.write('\\');
                    out.write(c);
                } else if (c < 0x20) {
                    out.write(String.format("\\u%04x", (int) c));
                } else {
                    out.write(c);
                }
            }
        }
        out.write('"');
    }

    private static void appendJsonString(StringBuilder sb, String s) {
        sb.append('"');
        if (s != null) {
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c == '"' || c == '\\') {
                    sb.append('\\').append(c);
                } else if (c < 0x20) {
                    sb.append(String.format("\\u%04x", (int) c));
                } else {
                    sb.append(c);
                }
            }
        }
        sb.append('"');
    }
}
