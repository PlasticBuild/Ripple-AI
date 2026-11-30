package com.plasticbuild.ripple;
import java.util.List;
/** Typed state exposed to Find by the Copy Text view. */
public interface CopySelectionState { List<? extends OcrWord> getRecognizedWords(); void clearSelection(); }
