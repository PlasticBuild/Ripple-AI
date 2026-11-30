package com.plasticbuild.ripple;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.os.SystemClock;
import com.googlecode.tesseract.android.ResultIterator;
import com.googlecode.tesseract.android.TessBaseAPI;
import java.io.*;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.locks.ReentrantLock;

/** Optional selected quality pass. Separate storage keeps preferred bundled OCR intact. */
final class QualityOcr {
    private static final ReentrantLock SCAN = new ReentrantLock();
    private static final String[] NAMES = {"eng", "tur"};
    private static final long[] SIZES = {15400601L, 7456265L};
    private static final String[] HASHES = {
        "8280aed0782fe27257a68ea10fe7ef324ca0f8d85bd2fd145d1c2b560bcb66ba",
        "e0c3338dc17503dc7d335a507c9ae01b2b46cfd07561171e1e1ac55d85e8e438"};
    private static File verified;

    private static synchronized File install(Context context) throws Exception {
        File root = new File(context.getFilesDir(), "ocr_quality");
        if (verified != null && verified.equals(root)) return root;
        File data = new File(root, "tessdata");
        if (!data.isDirectory() && !data.mkdirs()) throw new IOException("Cannot create quality OCR storage");
        for (int i = 0; i < NAMES.length; i++) {
            OcrModels.interrupted();
            File target = new File(data, NAMES[i] + ".traineddata");
            if (valid(target, i)) continue;
            File temporary = new File(data, NAMES[i] + ".installing");
            try {
                try (InputStream in = context.getAssets().open("ocr-quality/" + NAMES[i] + ".traineddata");
                     FileOutputStream out = new FileOutputStream(temporary)) {
                    byte[] buffer = new byte[65536]; int count;
                    while ((count = in.read(buffer)) != -1) { OcrModels.interrupted(); out.write(buffer, 0, count); }
                    out.getFD().sync();
                }
                if (!valid(temporary, i)) throw new IOException("Quality OCR model failed verification");
                Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally { temporary.delete(); }
        }
        verified = root;
        return root;
    }

    private static boolean valid(File file, int index) throws Exception {
        if (!file.isFile() || file.length() != SIZES[index]) return false;
        MessageDigest hash = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new FileInputStream(file)) {
            byte[] bytes = new byte[65536]; int count;
            while ((count = in.read(bytes)) != -1) { OcrModels.interrupted(); hash.update(bytes, 0, count); }
        }
        StringBuilder actual = new StringBuilder();
        for (byte value : hash.digest()) actual.append(String.format(Locale.ROOT, "%02x", value & 255));
        return HASHES[index].equals(actual.toString());
    }

    static List<ExpandedOcr.Row> lines(Context context, Bitmap bitmap) throws Exception {
        File root = install(context);
        SCAN.lockInterruptibly();
        try {
            long deadline = SystemClock.elapsedRealtime() + 90000;
            Thread owner = Thread.currentThread();
            final TessBaseAPI[] active = new TessBaseAPI[1];
            TessBaseAPI api = new TessBaseAPI(progress -> {
                if (owner.isInterrupted() || SystemClock.elapsedRealtime() >= deadline) {
                    if (active[0] != null) active[0].stop();
                }
            });
            active[0] = api;
            try {
                if (!api.init(root.getAbsolutePath(), "eng+tur", TessBaseAPI.OEM_LSTM_ONLY)) throw new IOException("Cannot load quality OCR readers");
                api.setPageSegMode(TessBaseAPI.PageSegMode.PSM_SPARSE_TEXT);
                api.setImage(bitmap);
                api.getHOCRText(0);
                OcrModels.interrupted();
                if (SystemClock.elapsedRealtime() >= deadline) throw new IOException("Quality OCR timed out");
                List<CopyOcr.Candidate> words = new ArrayList<>();
                List<ExpandedOcr.Row> rows = new ArrayList<>();
                ResultIterator iterator = api.getResultIterator();
                if (iterator == null) return rows;
                try {
                    iterator.begin();
                    do {
                        OcrModels.interrupted();
                        if (iterator.isAtBeginningOf(TessBaseAPI.PageIteratorLevel.RIL_TEXTLINE) && !words.isEmpty()) {
                            addLine(rows, words); words = new ArrayList<>();
                        }
                        String text = iterator.getUTF8Text(TessBaseAPI.PageIteratorLevel.RIL_WORD);
                        Rect box = OcrAcceptance.bounds(iterator.getBoundingRect(TessBaseAPI.PageIteratorLevel.RIL_WORD), bitmap.getWidth(), bitmap.getHeight());
                        float confidence = iterator.confidence(TessBaseAPI.PageIteratorLevel.RIL_WORD) / 100f;
                        if (text == null || text.trim().isEmpty() || box == null || box.isEmpty() || confidence < .80f) continue;
                        if (!OcrAcceptance.word(text, confidence, Float.NaN, 0, 1)) continue;
                        float score = CopyOcr.score(text, confidence, 0);
                        if (score >= 0) words.add(new CopyOcr.Candidate(text, box, score, 0, confidence));
                    } while (iterator.next(TessBaseAPI.PageIteratorLevel.RIL_WORD));
                    addLine(rows, words);
                } finally { iterator.delete(); }
                return rows;
            } finally { active[0] = null; api.recycle(); }
        } finally { SCAN.unlock(); }
    }

    static List<CopyOcr.Candidate> read(Context context, Bitmap bitmap) throws Exception {
        List<CopyOcr.Candidate> words = new ArrayList<>();
        for (ExpandedOcr.Row row : lines(context, bitmap)) words.addAll(row.words);
        return words;
    }

    private static void addLine(List<ExpandedOcr.Row> rows, List<CopyOcr.Candidate> words) {
        if (words.isEmpty()) return;
        Rect box = new Rect(words.get(0).box); float confidence = 0;
        for (CopyOcr.Candidate word : words) { box.union(word.box); confidence += word.confidence; }
        rows.add(new ExpandedOcr.Row(CopyOcr.lineText(words), box, confidence / words.size(), rows.size(), 0, words));
    }
}
