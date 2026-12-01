package com.plasticbuild.ripple.formula;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Iterator;
import org.json.JSONObject;

/** Decode only: the pinned model emits ByteLevel BPE IDs; no prompt tokenization or guessed substitutions. */
public final class FormulaTokenizer {
    public static final int VOCABULARY = 1868;
    private final byte[][] tokens;
    public FormulaTokenizer(byte[] verifiedJson) throws FormulaFailure {
        if (verifiedJson.length > 256 * 1024) throw new FormulaFailure(FormulaFailure.Code.MODEL_CONTRACT);
        try {
            String raw = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(verifiedJson)).toString();
            JSONObject root = new JSONObject(raw), model = root.getJSONObject("model");
            if (!"BPE".equals(model.getString("type")) || !"ByteLevel".equals(root.getJSONObject("decoder").getString("type")))
                throw new IllegalArgumentException("Tokenizer contract");
            JSONObject vocab = model.getJSONObject("vocab");
            if (vocab.length() != VOCABULARY) throw new IllegalArgumentException("Vocabulary contract");
            int[] byteByScalar = new int[512]; Arrays.fill(byteByScalar, -1);
            boolean[] direct = new boolean[256];
            for (int i = 33; i <= 126; i++) direct[i] = true;
            for (int i = 161; i <= 172; i++) direct[i] = true;
            for (int i = 174; i <= 255; i++) direct[i] = true;
            for (int i = 0; i < 256; i++) if (direct[i]) byteByScalar[i] = i;
            int extra = 256;
            for (int i = 0; i < 256; i++) if (!direct[i]) byteByScalar[extra++] = i;
            tokens = new byte[VOCABULARY][];
            Iterator<String> keys = vocab.keys();
            while (keys.hasNext()) {
                String token = keys.next(); Object value = vocab.get(token);
                if (!(value instanceof Integer) || (Integer)value < 0 || (Integer)value >= VOCABULARY || tokens[(Integer)value] != null)
                    throw new IllegalArgumentException("Token ID contract");
                int id = (Integer)value;
                if (id <= 4) { tokens[id] = new byte[0]; continue; }
                if (token.codePointCount(0, token.length()) > 22) throw new IllegalArgumentException("Pinned token size");
                ByteArrayOutputStream decoded = new ByteArrayOutputStream();
                for (int at = 0; at < token.length();) {
                    int scalar = token.codePointAt(at); at += Character.charCount(scalar);
                    if (scalar >= byteByScalar.length || byteByScalar[scalar] < 0) throw new IllegalArgumentException("Invalid byte token");
                    decoded.write(byteByScalar[scalar]);
                }
                tokens[id] = decoded.toByteArray();
            }
            String[] specials = {"<pad>", "<s>", "</s>", "<unk>", "<mask>"};
            for (int i = 0; i < specials.length; i++) if (vocab.getInt(specials[i]) != i) throw new IllegalArgumentException("Special token contract");
        } catch (Exception invalid) { throw new FormulaFailure(FormulaFailure.Code.MODEL_CONTRACT, invalid); }
    }
    public String decode(long[] ids, int count) throws FormulaFailure {
        if (count < 0 || count > 1024 || count > ids.length) throw new FormulaFailure(FormulaFailure.Code.MODEL_CONTRACT);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(count * 8);
        for (int i = 0; i < count; i++) {
            if (ids[i] < 0 || ids[i] >= tokens.length) throw new FormulaFailure(FormulaFailure.Code.MODEL_CONTRACT);
            byte[] token = tokens[(int)ids[i]]; bytes.write(token, 0, token.length);
        }
        byte[] raw = bytes.toByteArray();
        try {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(raw)).toString();
        } catch (Exception invalid) { throw new FormulaFailure(FormulaFailure.Code.MODEL_CONTRACT, invalid); }
        finally { Arrays.fill(raw, (byte)0); }
    }
}
