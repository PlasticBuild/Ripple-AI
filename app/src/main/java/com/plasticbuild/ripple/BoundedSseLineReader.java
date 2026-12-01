package com.plasticbuild.ripple;

import java.io.IOException;
import java.io.Reader;

/** Request-owned line decoding with a fixed scratch buffer and a strict line limit. */
final class BoundedSseLineReader {
    private final Reader reader;
    private final char[] buffer;
    private final int maxLineChars;
    private int position;
    private int available;
    private boolean ended;

    BoundedSseLineReader(Reader reader, int maxLineChars) {
        this(reader, maxLineChars, 8192);
    }

    BoundedSseLineReader(Reader reader, int maxLineChars, int bufferChars) {
        if (maxLineChars <= 0 || bufferChars <= 0) throw new IllegalArgumentException();
        this.reader = reader;
        this.maxLineChars = maxLineChars;
        this.buffer = new char[Math.min(bufferChars, maxLineChars)];
    }

    String readLine() throws IOException {
        StringBuilder pieces = null;
        while (true) {
            if (position == available) {
                if (ended) return pieces == null ? null : withoutCarriageReturn(pieces.toString());
                available = reader.read(buffer, 0, buffer.length);
                position = 0;
                if (available < 0) {
                    ended = true;
                    available = 0;
                    return pieces == null ? null : withoutCarriageReturn(pieces.toString());
                }
                if (available == 0) throw new IOException("The provider response could not be read.");
            }
            int start = position;
            while (position < available && buffer[position] != '\n') position++;
            int count = position - start;
            int previous = pieces == null ? 0 : pieces.length();
            if (count > maxLineChars - previous) throw new IOException("The provider response was too large.");
            if (position < available) {
                position++; // Consume only this line; retain the rest for the next event.
                if (pieces == null) {
                    if (count > 0 && buffer[start + count - 1] == '\r') count--;
                    return new String(buffer, start, count);
                }
                pieces.append(buffer, start, count);
                return withoutCarriageReturn(pieces.toString());
            }
            if (pieces == null) pieces = new StringBuilder(Math.min(maxLineChars, buffer.length));
            pieces.append(buffer, start, count);
        }
    }

    private static String withoutCarriageReturn(String line) {
        return line.endsWith("\r") ? line.substring(0, line.length() - 1) : line;
    }
}
