package com.plasticbuild.ripple.formula;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

public final class FormulaTensor {
    public static final int SIDE = 384, PIXELS = SIDE * SIDE, FLOATS = 3 * PIXELS;
    public static final int MAX_TOKENS = 1024, VOCABULARY = 1868;
    public interface Rows { void read(int row, int[] argb); }
    private FormulaTensor() { }
    /** Source must be the already resized/white-composited384x384 image. */
    public static FloatBuffer normalize(Rows rows, FormulaCancellation cancellation) throws FormulaFailure {
        FloatBuffer out = ByteBuffer.allocateDirect(FLOATS * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        int[] row = new int[SIDE];
        try {
            for (int y = 0; y < SIDE; y++) {
                cancellation.check(); rows.read(y, row);
                for (int x = 0; x < SIDE; x++) {
                    int pixel = y * SIDE + x, value = row[x];
                    if ((value >>> 24) != 255) throw new FormulaFailure(FormulaFailure.Code.MODEL_CONTRACT);
                    out.put(pixel, ((value >>> 16) & 255) / 127.5f - 1f);
                    out.put(PIXELS + pixel, ((value >>> 8) & 255) / 127.5f - 1f);
                    out.put(2 * PIXELS + pixel, (value & 255) / 127.5f - 1f);
                }
            }
            return out;
        } catch (FormulaFailure | RuntimeException | Error failure) { wipe(out); throw failure; }
        finally { java.util.Arrays.fill(row, 0); }
    }
    public static int lastArgmax(FloatBuffer logits, int positions) throws FormulaFailure {
        if (positions < 1 || positions > MAX_TOKENS || logits.remaining() != positions * VOCABULARY)
            throw new FormulaFailure(FormulaFailure.Code.MODEL_CONTRACT);
        int base = logits.position() + (positions - 1) * VOCABULARY, winner = 0;
        float best = logits.get(base);
        if (!Float.isFinite(best)) throw new FormulaFailure(FormulaFailure.Code.MODEL_CONTRACT);
        for (int i = 1; i < VOCABULARY; i++) {
            float value = logits.get(base + i);
            if (!Float.isFinite(value)) throw new FormulaFailure(FormulaFailure.Code.MODEL_CONTRACT);
            if (value > best) { best = value; winner = i; }
        }
        return winner;
    }
    public static void wipe(FloatBuffer buffer) { for (int i = 0; i < buffer.capacity(); i++) buffer.put(i, 0f); }
}
