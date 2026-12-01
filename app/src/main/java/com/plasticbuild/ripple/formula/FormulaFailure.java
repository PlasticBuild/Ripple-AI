package com.plasticbuild.ripple.formula;

import java.io.IOException;

/** Closed user-facing errors; native paths, captured text and server bodies are not messages. */
public final class FormulaFailure extends IOException {
    public enum Code { BUSY, CANCELLED, TIMEOUT, NOT_INSTALLED, INTEGRITY, STORAGE,
        HTTP, MODEL_CONTRACT, RUNTIME, TOKEN_LIMIT, EMPTY_RESULT, STALE_OWNER }
    public final Code code;
    public FormulaFailure(Code code) { super(code.name()); this.code = code; }
    public FormulaFailure(Code code, Throwable cause) { super(code.name(), cause); this.code = code; }
}
