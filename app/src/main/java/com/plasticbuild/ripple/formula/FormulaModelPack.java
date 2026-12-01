package com.plasticbuild.ripple.formula;

import java.net.URI;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** Metadata independently checked against the exact model publisher revision, not a moving URL. */
public final class FormulaModelPack {
    public static final String REVISION = "1cef9f0bdcd6a4c63df7de1311fb0894593340cc";
    public static final String MODEL_PAGE = "https://huggingface.co/breezedeus/pix2text-mfr-1.5/tree/" + REVISION;
    public static final long TOTAL_BYTES = 119_650_191L;
    public static final String ID = "pix2text-mfr-1.5/" + REVISION;
    public static final class FilePin {
        public final String name, sha256;
        public final long bytes;
        FilePin(String name, long bytes, String sha256) {
            if (!name.matches("[a-z_]+\\.(onnx|json)") || bytes <= 0 || !sha256.matches("[a-f0-9]{64}"))
                throw new IllegalArgumentException("Invalid model pin");
            this.name = name; this.bytes = bytes; this.sha256 = sha256;
        }
        public URI url() { return URI.create("https://huggingface.co/breezedeus/pix2text-mfr-1.5/resolve/" + REVISION + "/" + name); }
    }
    public static final List<FilePin> FILES = Collections.unmodifiableList(Arrays.asList(
        new FilePin("encoder_model.onnx", 87_510_770L, "080a3f660f08bc9ebcacdd96e34be6b6400f8c7e62d7cd0dd8251badc37f610b"),
        new FilePin("decoder_model.onnx", 32_026_253L, "917deb98e91a0453c5f234f58a0f32f9fb037de8527c7eb4ed394daf9e692f2a"),
        new FilePin("tokenizer.json", 113_168L, "4ffbeb2143e6a38324bb6111b7a8109530d38a076a8439aa5777535f0a32758a")
    ));
    private FormulaModelPack() { }
}
