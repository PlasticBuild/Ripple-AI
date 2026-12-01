package com.plasticbuild.ripple;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;

/** One accepted upload's immutable encoded bytes; no media cache or persistent state. */
final class JsonUtf8RequestBody implements AutoCloseable {
    static final int CHUNK_BYTES = 64 * 1024;
    private static final char[] HEX = "0123456789abcdef".toCharArray();
    private final int size;
    private List<byte[]> chunks;
    private boolean claimed;
    private long retainedCapacity;

    private JsonUtf8RequestBody(List<byte[]> chunks, int size) {
        this.chunks = chunks;
        this.size = size;
        for (byte[] chunk : chunks) retainedCapacity += chunk.length;
    }

    static JsonUtf8RequestBody encode(JSONObject value) throws IOException {
        return encode(value, Integer.MAX_VALUE);
    }

    /** The caller supplies its existing wire limit; this does not shorten or resize input. */
    static JsonUtf8RequestBody encode(JSONObject value, int maximumBytes) throws IOException {
        Objects.requireNonNull(value, "value");
        if (maximumBytes < 0) throw new IllegalArgumentException("Negative request limit");
        Builder output = new Builder(maximumBytes);
        boolean complete = false;
        try {
            try (Writer writer = new BufferedWriter(
                    new OutputStreamWriter(output, StandardCharsets.UTF_8), 8192)) {
                writeValue(writer, value);
            }
            JsonUtf8RequestBody result = new JsonUtf8RequestBody(output.chunks, output.size);
            complete = true;
            return result;
        } catch (JSONException failure) {
            throw new IOException("The request could not be encoded.", failure);
        } finally {
            if (!complete) output.chunks.clear();
        }
    }

    int size() { return size; }

    /** Transfers this sole upload once and releases every request-owned chunk on all exits. */
    void writeToAndRelease(OutputStream target) throws IOException {
        Objects.requireNonNull(target, "target");
        final List<byte[]> owned;
        synchronized (this) {
            if (claimed) throw new IllegalStateException("Request body already released");
            claimed = true;
            owned = chunks;
            chunks = null;
        }
        try {
            int remaining = size;
            for (int i = 0; i < owned.size(); i++) {
                byte[] chunk = owned.set(i, null);
                int count = Math.min(remaining, chunk.length);
                target.write(chunk, 0, count);
                remaining -= count;
                synchronized (this) { retainedCapacity -= chunk.length; }
            }
        } finally {
            owned.clear();
            synchronized (this) { retainedCapacity = 0; }
        }
    }

    /** Protocol inspection only. Production uploads use writeToAndRelease without this copy. */
    synchronized byte[] snapshotBytes() {
        if (claimed) throw new IllegalStateException("Request body already released");
        byte[] result = new byte[size];
        int offset = 0;
        for (byte[] chunk : chunks) {
            int count = Math.min(chunk.length, size - offset);
            System.arraycopy(chunk, 0, result, offset, count);
            offset += count;
        }
        return result;
    }

    /** Disposes an unsent body; an active write owns its own finally cleanup. */
    @Override public synchronized void close() {
        if (claimed) return;
        claimed = true;
        chunks.clear();
        chunks = null;
        retainedCapacity = 0;
    }

    synchronized long retainedCapacityBytes() { return retainedCapacity; }

    // Compact Android org.json order/escaping/number semantics, directly into UTF-8.
    private static void writeValue(Writer out, Object value) throws IOException, JSONException {
        if (value instanceof JSONObject) {
            JSONObject object = (JSONObject) value;
            out.write('{');
            Iterator<String> keys = object.keys();
            boolean first = true;
            while (keys.hasNext()) {
                String key = keys.next();
                if (!first) out.write(',');
                first = false;
                writeString(out, key);
                out.write(':');
                writeValue(out, object.opt(key));
            }
            out.write('}');
        } else if (value instanceof JSONArray) {
            JSONArray array = (JSONArray) value;
            out.write('[');
            for (int i = 0; i < array.length(); i++) {
                if (i != 0) out.write(',');
                writeValue(out, array.opt(i));
            }
            out.write(']');
        } else if (value == null || value == JSONObject.NULL || value instanceof Boolean) {
            out.write(String.valueOf(value));
        } else if (value instanceof Number) {
            out.write(JSONObject.numberToString((Number) value));
        } else {
            writeString(out, value.toString());
        }
    }

    private static void writeString(Writer out, String value) throws IOException {
        out.write('"');
        int start = 0;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            String escape;
            switch (c) {
                case '"': escape = "\\\""; break;
                case '\\': escape = "\\\\"; break;
                case '/': escape = "\\/"; break;
                case '\t': escape = "\\t"; break;
                case '\b': escape = "\\b"; break;
                case '\n': escape = "\\n"; break;
                case '\r': escape = "\\r"; break;
                case '\f': escape = "\\f"; break;
                default: escape = null;
            }
            if (escape != null || c <= 0x1f) {
                if (i > start) out.write(value, start, i - start);
                if (escape != null) out.write(escape);
                else {
                    out.write("\\u00");
                    out.write(HEX[c >>> 4]);
                    out.write(HEX[c & 15]);
                }
                start = i + 1;
            }
        }
        if (start < value.length()) out.write(value, start, value.length() - start);
        out.write('"');
    }

    static final class BodyLimitException extends IOException {
        BodyLimitException() { super("Encoded request exceeds its existing byte limit"); }
    }

    private static final class Builder extends OutputStream {
        final List<byte[]> chunks = new ArrayList<>();
        private final int maximum;
        private byte[] current;
        private int position;
        int size;
        Builder(int maximum) { this.maximum = maximum; }
        private void room(int count) throws BodyLimitException {
            if (count > maximum - size) throw new BodyLimitException();
        }
        private void nextChunk() {
            current = new byte[Math.min(CHUNK_BYTES, maximum - size)];
            chunks.add(current);
            position = 0;
        }
        @Override public void write(int value) throws IOException {
            room(1);
            if (current == null || position == current.length) nextChunk();
            current[position++] = (byte) value;
            size++;
        }
        @Override public void write(byte[] bytes, int offset, int count) throws IOException {
            if (offset < 0 || count < 0 || offset > bytes.length - count) throw new IndexOutOfBoundsException();
            room(count);
            while (count != 0) {
                if (current == null || position == current.length) nextChunk();
                int copied = Math.min(count, current.length - position);
                System.arraycopy(bytes, offset, current, position, copied);
                offset += copied;
                count -= copied;
                position += copied;
                size += copied;
            }
        }
    }
}
