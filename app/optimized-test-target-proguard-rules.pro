# Opt-in optimized QA target only; ordinary debug and ARM release do not load this file.
# The separate test APK uses -dontoptimize and -applymapping, so it cannot call
# ABI signatures whose parameters R8 reordered or whose entry points disappeared.
# Exact boundary derived from the 13 smoke selectors, their nested callback
# classes, and the AndroidJUnitRunner/test-library call graph. Shared superclass/
# interface headers, exact overridden slots, and inherited member references with
# test-defined CP owners and exact reachable invokedynamic bootstrap handles
# are included. Names and signatures stay stable only at these QA boundaries;
# unmatched app code remains optimized and obfuscated.
# Only these externally called members are retained; Gson model fields and native/
# PDF implementation internals are not kept. Descriptor classes retain their ABI.

-keep,includedescriptorclasses class androidx.activity.ComponentActivity {
    androidx.lifecycle.Lifecycle getLifecycle();
}

-keep,includedescriptorclasses class androidx.activity.compose.ComponentActivityKt {
    void setContent$default(androidx.activity.ComponentActivity,androidx.compose.runtime.CompositionContext,kotlin.jvm.functions.Function2,int,java.lang.Object);
    void setContent(androidx.activity.ComponentActivity,androidx.compose.runtime.CompositionContext,kotlin.jvm.functions.Function2);
}

-keep,includedescriptorclasses class androidx.collection.IntObjectMapKt {
    androidx.collection.MutableIntObjectMap mutableIntObjectMapOf();
}

-keep,includedescriptorclasses class androidx.collection.MutableIntObjectMap {
    java.lang.Object remove(int);
    void set(int,java.lang.Object);
}

-keep,includedescriptorclasses class androidx.compose.foundation.layout.SizeKt {
    androidx.compose.ui.Modifier fillMaxSize$default(androidx.compose.ui.Modifier,float,int,java.lang.Object);
}

-keep,includedescriptorclasses class androidx.compose.material3.MaterialThemeKt {
    void MaterialTheme(androidx.compose.material3.ColorScheme,androidx.compose.material3.Shapes,androidx.compose.material3.Typography,kotlin.jvm.functions.Function2,androidx.compose.runtime.Composer,int,int);
}

-keep,includedescriptorclasses class androidx.compose.material3.SurfaceKt {
    void Surface-T9BRK9s(androidx.compose.ui.Modifier,androidx.compose.ui.graphics.Shape,long,long,float,float,androidx.compose.foundation.BorderStroke,kotlin.jvm.functions.Function2,androidx.compose.runtime.Composer,int,int);
}

-keep,includedescriptorclasses class androidx.compose.runtime.Composer {
    androidx.compose.runtime.Composer$Companion Companion;
    boolean changedInstance(java.lang.Object);
    boolean getSkipping();
    java.lang.Object consume(androidx.compose.runtime.CompositionLocal);
    java.lang.Object rememberedValue();
    void endReplaceGroup();
    void skipToGroupEnd();
    void startReplaceGroup(int);
    void updateRememberedValue(java.lang.Object);
}

-keep,includedescriptorclasses class androidx.compose.runtime.Composer$Companion {
    java.lang.Object getEmpty();
}

-keep,includedescriptorclasses class androidx.compose.runtime.ComposerKt {
    boolean isTraceInProgress();
    void sourceInformation(androidx.compose.runtime.Composer,java.lang.String);
    void sourceInformationMarkerEnd(androidx.compose.runtime.Composer);
    void sourceInformationMarkerStart(androidx.compose.runtime.Composer,int,java.lang.String);
    void traceEventEnd();
    void traceEventStart(int,int,int,java.lang.String);
}

-keep class androidx.compose.runtime.CompositionContext

-keep class androidx.compose.runtime.CompositionLocal

-keep,includedescriptorclasses class androidx.compose.runtime.CompositionLocalKt {
    void CompositionLocalProvider(androidx.compose.runtime.ProvidedValue,kotlin.jvm.functions.Function2,androidx.compose.runtime.Composer,int);
}

-keep,includedescriptorclasses class androidx.compose.runtime.EffectsKt {
    void SideEffect(kotlin.jvm.functions.Function0,androidx.compose.runtime.Composer,int);
}

-keep,includedescriptorclasses class androidx.compose.runtime.MonotonicFrameClock {
    java.lang.Object withFrameNanos(kotlin.jvm.functions.Function1,kotlin.coroutines.Continuation);
}

-keep,includedescriptorclasses class androidx.compose.runtime.MonotonicFrameClock$DefaultImpls {
    java.lang.Object fold(androidx.compose.runtime.MonotonicFrameClock,java.lang.Object,kotlin.jvm.functions.Function2);
    kotlin.coroutines.CoroutineContext minusKey(androidx.compose.runtime.MonotonicFrameClock,kotlin.coroutines.CoroutineContext$Key);
    kotlin.coroutines.CoroutineContext plus(androidx.compose.runtime.MonotonicFrameClock,kotlin.coroutines.CoroutineContext);
    kotlin.coroutines.CoroutineContext$Element get(androidx.compose.runtime.MonotonicFrameClock,kotlin.coroutines.CoroutineContext$Key);
}

-keep,includedescriptorclasses class androidx.compose.runtime.MutableState {
    java.lang.Object getValue();
}

-keep,includedescriptorclasses class androidx.compose.runtime.ProvidableCompositionLocal {
    androidx.compose.runtime.ProvidedValue provides(java.lang.Object);
}

-keep,includedescriptorclasses class androidx.compose.runtime.ProvidedValue {
    int $stable;
}

-keep,includedescriptorclasses class androidx.compose.runtime.Recomposer {
    <init>(kotlin.coroutines.CoroutineContext);
    boolean getHasPendingWork();
    java.lang.Object runRecomposeAndApplyChanges(kotlin.coroutines.Continuation);
    kotlin.coroutines.CoroutineContext getEffectCoroutineContext();
    void cancel();
}

-keep,includedescriptorclasses class androidx.compose.runtime.internal.ComposableLambdaKt {
    androidx.compose.runtime.internal.ComposableLambda composableLambdaInstance(int,boolean,java.lang.Object);
    androidx.compose.runtime.internal.ComposableLambda rememberComposableLambda(int,boolean,java.lang.Object,androidx.compose.runtime.Composer,int);
}

-keep,includedescriptorclasses class androidx.compose.runtime.snapshots.Snapshot {
    androidx.compose.runtime.snapshots.Snapshot$Companion Companion;
    boolean hasPendingChanges();
}

-keep,includedescriptorclasses class androidx.compose.runtime.snapshots.Snapshot$Companion {
    androidx.compose.runtime.snapshots.Snapshot getCurrent();
    void sendApplyNotifications();
}

-keep,includedescriptorclasses class androidx.compose.runtime.snapshots.SnapshotStateList {
    boolean isEmpty();
    int size();
}

-keep,includedescriptorclasses class androidx.compose.ui.Modifier {
    androidx.compose.ui.Modifier$Companion Companion;
}

-keep,includedescriptorclasses class androidx.compose.ui.focus.FocusManager {
    void clearFocus(boolean);
}

-keep,includedescriptorclasses class androidx.compose.ui.geometry.Offset {
    androidx.compose.ui.geometry.Offset box-impl(long);
    androidx.compose.ui.geometry.Offset$Companion Companion;
    java.lang.String toString-impl(long);
    long constructor-impl(long);
    long minus-MK-Hz9U(long,long);
    long plus-MK-Hz9U(long,long);
    long unbox-impl();
}

-keep,includedescriptorclasses class androidx.compose.ui.geometry.Offset$Companion {
    long getUnspecified-F1C5BW0();
    long getZero-F1C5BW0();
}

-keep,includedescriptorclasses class androidx.compose.ui.geometry.OffsetKt {
    long lerp-Wko1d7g(long,long,float);
}

-keep,includedescriptorclasses class androidx.compose.ui.geometry.Rect {
    <init>(float,float,float,float);
    androidx.compose.ui.geometry.Rect intersect(androidx.compose.ui.geometry.Rect);
    androidx.compose.ui.geometry.Rect translate-k-4lQ0M(long);
    boolean contains-k-4lQ0M(long);
    boolean isEmpty();
    float getBottom();
    float getLeft();
    float getRight();
    float getTop();
    long getTopLeft-F1C5BW0();
}

-keep,includedescriptorclasses class androidx.compose.ui.geometry.RectKt {
    androidx.compose.ui.geometry.Rect Rect-tz77jQw(long,long);
}

-keep,includedescriptorclasses class androidx.compose.ui.input.key.Key {
    androidx.compose.ui.input.key.Key box-impl(long);
    androidx.compose.ui.input.key.Key$Companion Companion;
    boolean equals-impl(long,java.lang.Object);
    boolean equals-impl0(long,long);
    java.lang.String toString-impl(long);
    long unbox-impl();
}

-keep,includedescriptorclasses class androidx.compose.ui.input.key.Key$Companion {
    long getAltLeft-EK5gGoQ();
    long getAltRight-EK5gGoQ();
    long getCapsLock-EK5gGoQ();
    long getCtrlLeft-EK5gGoQ();
    long getCtrlRight-EK5gGoQ();
    long getFunction-EK5gGoQ();
    long getMetaLeft-EK5gGoQ();
    long getMetaRight-EK5gGoQ();
    long getNumLock-EK5gGoQ();
    long getScrollLock-EK5gGoQ();
    long getShiftLeft-EK5gGoQ();
    long getShiftRight-EK5gGoQ();
}

-keep,includedescriptorclasses class androidx.compose.ui.input.key.Key_androidKt {
    int getNativeKeyCode-YVgTNJs(long);
}

-keep,includedescriptorclasses class androidx.compose.ui.layout.LayoutCoordinates {
    androidx.compose.ui.layout.LayoutCoordinates getParentLayoutCoordinates();
}

-keep,includedescriptorclasses class androidx.compose.ui.layout.LayoutCoordinatesKt {
    androidx.compose.ui.geometry.Rect boundsInParent(androidx.compose.ui.layout.LayoutCoordinates);
    long positionInRoot(androidx.compose.ui.layout.LayoutCoordinates);
}

-keep,includedescriptorclasses class androidx.compose.ui.layout.LayoutInfo {
    androidx.compose.ui.layout.LayoutCoordinates getCoordinates();
    androidx.compose.ui.layout.LayoutInfo getParentInfo();
    androidx.compose.ui.platform.ViewConfiguration getViewConfiguration();
    androidx.compose.ui.unit.Density getDensity();
    androidx.compose.ui.unit.LayoutDirection getLayoutDirection();
    boolean isDeactivated();
    boolean isPlaced();
}

-keep,includedescriptorclasses class androidx.compose.ui.node.RootForTest {
    androidx.compose.ui.semantics.SemanticsOwner getSemanticsOwner();
    void measureAndLayoutForTest();
    void setUncaughtExceptionHandler(androidx.compose.ui.node.RootForTest$UncaughtExceptionHandler);
}

-keep,includedescriptorclasses class androidx.compose.ui.node.RootForTest$UncaughtExceptionHandler {
    void onUncaughtException(java.lang.Throwable);
}

-keep,includedescriptorclasses class androidx.compose.ui.platform.AndroidCompositionLocals_androidKt {
    androidx.compose.runtime.ProvidableCompositionLocal getLocalContext();
}

-keep,includedescriptorclasses class androidx.compose.ui.platform.CompositionLocalsKt {
    androidx.compose.runtime.ProvidableCompositionLocal getLocalFocusManager();
}

-keep,includedescriptorclasses class androidx.compose.ui.platform.InfiniteAnimationPolicy {
    java.lang.Object onInfiniteOperation(kotlin.jvm.functions.Function1,kotlin.coroutines.Continuation);
}

-keep,includedescriptorclasses class androidx.compose.ui.platform.InfiniteAnimationPolicy$DefaultImpls {
    java.lang.Object fold(androidx.compose.ui.platform.InfiniteAnimationPolicy,java.lang.Object,kotlin.jvm.functions.Function2);
    kotlin.coroutines.CoroutineContext minusKey(androidx.compose.ui.platform.InfiniteAnimationPolicy,kotlin.coroutines.CoroutineContext$Key);
    kotlin.coroutines.CoroutineContext plus(androidx.compose.ui.platform.InfiniteAnimationPolicy,kotlin.coroutines.CoroutineContext);
    kotlin.coroutines.CoroutineContext$Element get(androidx.compose.ui.platform.InfiniteAnimationPolicy,kotlin.coroutines.CoroutineContext$Key);
}

-keep,includedescriptorclasses class androidx.compose.ui.platform.ViewRootForTest {
    android.view.View getView();
    androidx.compose.ui.platform.ViewRootForTest$Companion Companion;
    boolean getHasPendingMeasureOrLayout();
}

-keep,includedescriptorclasses class androidx.compose.ui.platform.ViewRootForTest$Companion {
    kotlin.jvm.functions.Function1 getOnViewCreatedCallback();
    void setOnViewCreatedCallback(kotlin.jvm.functions.Function1);
}

-keep,includedescriptorclasses class androidx.compose.ui.platform.WindowRecomposerFactory {
    androidx.compose.runtime.Recomposer createRecomposer(android.view.View);
}

-keep,includedescriptorclasses class androidx.compose.ui.platform.WindowRecomposerPolicy {
    androidx.compose.ui.platform.WindowRecomposerFactory getAndSetFactory(androidx.compose.ui.platform.WindowRecomposerFactory);
    androidx.compose.ui.platform.WindowRecomposerPolicy INSTANCE;
    boolean compareAndSetFactory(androidx.compose.ui.platform.WindowRecomposerFactory,androidx.compose.ui.platform.WindowRecomposerFactory);
}

-keep,includedescriptorclasses class androidx.compose.ui.semantics.AccessibilityAction {
    kotlin.Function getAction();
}

-keep,includedescriptorclasses class androidx.compose.ui.semantics.ScrollAxisRange {
    boolean getReverseScrolling();
}

-keep,includedescriptorclasses class androidx.compose.ui.semantics.SemanticsActions {
    androidx.compose.ui.semantics.SemanticsActions INSTANCE;
    androidx.compose.ui.semantics.SemanticsPropertyKey getInsertTextAtCursor();
    androidx.compose.ui.semantics.SemanticsPropertyKey getRequestFocus();
    androidx.compose.ui.semantics.SemanticsPropertyKey getScrollBy();
    androidx.compose.ui.semantics.SemanticsPropertyKey getScrollToIndex();
    androidx.compose.ui.semantics.SemanticsPropertyKey getSetText();
}

-keep,includedescriptorclasses class androidx.compose.ui.semantics.SemanticsConfiguration {
    boolean contains(androidx.compose.ui.semantics.SemanticsPropertyKey);
    boolean isClearingSemantics();
    boolean isMergingSemanticsOfDescendants();
    java.lang.Object get(androidx.compose.ui.semantics.SemanticsPropertyKey);
    java.lang.Object getOrElseNullable(androidx.compose.ui.semantics.SemanticsPropertyKey,kotlin.jvm.functions.Function0);
}

-keep,includedescriptorclasses class androidx.compose.ui.semantics.SemanticsConfigurationKt {
    java.lang.Object getOrNull(androidx.compose.ui.semantics.SemanticsConfiguration,androidx.compose.ui.semantics.SemanticsPropertyKey);
}

-keep,includedescriptorclasses class androidx.compose.ui.semantics.SemanticsNode {
    androidx.compose.ui.geometry.Rect getBoundsInRoot();
    androidx.compose.ui.geometry.Rect getBoundsInWindow();
    androidx.compose.ui.layout.LayoutInfo getLayoutInfo();
    androidx.compose.ui.node.RootForTest getRoot();
    androidx.compose.ui.semantics.SemanticsConfiguration getConfig();
    androidx.compose.ui.semantics.SemanticsNode getParent();
    int getId();
    java.util.List getChildren();
    long getPositionInRoot-F1C5BW0();
    long getPositionInWindow-F1C5BW0();
    long getSize-YbymL2g();
}

-keep,includedescriptorclasses class androidx.compose.ui.semantics.SemanticsOwner {
    androidx.compose.ui.semantics.SemanticsNode getRootSemanticsNode();
}

-keep,includedescriptorclasses class androidx.compose.ui.semantics.SemanticsOwnerKt {
    java.util.List getAllSemanticsNodes(androidx.compose.ui.semantics.SemanticsOwner,boolean,boolean);
}

-keep,includedescriptorclasses class androidx.compose.ui.semantics.SemanticsProperties {
    androidx.compose.ui.semantics.SemanticsProperties INSTANCE;
    androidx.compose.ui.semantics.SemanticsPropertyKey getContentDescription();
    androidx.compose.ui.semantics.SemanticsPropertyKey getDisabled();
    androidx.compose.ui.semantics.SemanticsPropertyKey getEditableText();
    androidx.compose.ui.semantics.SemanticsPropertyKey getFocused();
    androidx.compose.ui.semantics.SemanticsPropertyKey getHorizontalScrollAxisRange();
    androidx.compose.ui.semantics.SemanticsPropertyKey getInputText();
    androidx.compose.ui.semantics.SemanticsPropertyKey getTestTag();
    androidx.compose.ui.semantics.SemanticsPropertyKey getText();
    androidx.compose.ui.semantics.SemanticsPropertyKey getVerticalScrollAxisRange();
}

-keep,includedescriptorclasses class androidx.compose.ui.semantics.SemanticsPropertyKey {
    java.lang.String getName();
}

-keep,includedescriptorclasses class androidx.compose.ui.text.AnnotatedString {
    <init>(java.lang.String,java.util.List,int,kotlin.jvm.internal.DefaultConstructorMarker);
    java.lang.String getText();
    java.util.List getParagraphStyles();
    java.util.List getSpanStyles();
    java.util.List getStringAnnotations(int,int);
}

-keep,includedescriptorclasses class androidx.compose.ui.unit.AndroidDensity_androidKt {
    androidx.compose.ui.unit.Density Density(android.content.Context);
}

-keep,includedescriptorclasses class androidx.compose.ui.unit.Density {
    androidx.compose.ui.geometry.Rect toRect(androidx.compose.ui.unit.DpRect);
    float getDensity();
    float toDp-u2uoSUM(float);
    float toDp-u2uoSUM(int);
    float toPx--R2X_6o(long);
    float toPx-0680j_4(float);
    int roundToPx--R2X_6o(long);
    int roundToPx-0680j_4(float);
    long toDpSize-k-rfVVM(long);
    long toSize-XkaWNTQ(long);
    long toSp-kPz2Gy4(float);
    long toSp-kPz2Gy4(int);
}

-keep,includedescriptorclasses class androidx.compose.ui.unit.FontScaling {
    float getFontScale();
    float toDp-GaN1DYA(long);
    long toSp-0xMU5do(float);
}

-keep,includedescriptorclasses class androidx.compose.ui.unit.IntSize {
    androidx.compose.ui.unit.IntSize box-impl(long);
    long constructor-impl(long);
    long unbox-impl();
}

-keep,includedescriptorclasses class androidx.compose.ui.unit.IntSizeKt {
    long toSize-ozmzZPI(long);
}

-keep,includedescriptorclasses class androidx.compose.ui.unit.LayoutDirection {
    androidx.compose.ui.unit.LayoutDirection Rtl;
}

-keep,includedescriptorclasses class androidx.compose.ui.util.MathHelpersKt {
    long lerp(long,long,float);
}

-keep,includedescriptorclasses class androidx.core.content.FileProvider {
    android.net.Uri getUriForFile(android.content.Context,java.lang.String,java.io.File);
}

-keep,includedescriptorclasses class androidx.core.graphics.Insets {
    int bottom;
}

-keep,includedescriptorclasses class androidx.core.view.ViewCompat {
    androidx.core.view.WindowInsetsCompat getRootWindowInsets(android.view.View);
}

-keep,includedescriptorclasses class androidx.core.view.ViewConfigurationCompat {
    float getScaledHorizontalScrollFactor(android.view.ViewConfiguration,android.content.Context);
    float getScaledVerticalScrollFactor(android.view.ViewConfiguration,android.content.Context);
}

-keep,includedescriptorclasses class androidx.core.view.WindowCompat {
    androidx.core.view.WindowInsetsControllerCompat getInsetsController(android.view.Window,android.view.View);
}

-keep,includedescriptorclasses class androidx.core.view.WindowInsetsCompat {
    androidx.core.graphics.Insets getInsets(int);
    boolean isVisible(int);
}

-keep,includedescriptorclasses class androidx.core.view.WindowInsetsCompat$Type {
    int ime();
}

-keep,includedescriptorclasses class androidx.core.view.WindowInsetsControllerCompat {
    void hide(int);
}

-keep,includedescriptorclasses class androidx.lifecycle.Lifecycle {
    androidx.lifecycle.Lifecycle$State getCurrentState();
    void addObserver(androidx.lifecycle.LifecycleObserver);
    void removeObserver(androidx.lifecycle.LifecycleObserver);
}

-keep,includedescriptorclasses class androidx.lifecycle.Lifecycle$Event {
    androidx.lifecycle.Lifecycle$Event ON_RESUME;
}

-keep,includedescriptorclasses class androidx.lifecycle.Lifecycle$State {
    androidx.lifecycle.Lifecycle$State CREATED;
    androidx.lifecycle.Lifecycle$State DESTROYED;
    androidx.lifecycle.Lifecycle$State RESUMED;
    androidx.lifecycle.Lifecycle$State STARTED;
    androidx.lifecycle.Lifecycle$State[] values();
    boolean isAtLeast(androidx.lifecycle.Lifecycle$State);
}

-keep,includedescriptorclasses class androidx.lifecycle.LifecycleEventObserver {
    void onStateChanged(androidx.lifecycle.LifecycleOwner,androidx.lifecycle.Lifecycle$Event);
}

-keep class androidx.lifecycle.LifecycleObserver

-keep,includedescriptorclasses class androidx.lifecycle.LifecycleOwner {
    androidx.lifecycle.Lifecycle getLifecycle();
}

-keep,includedescriptorclasses class androidx.lifecycle.ViewTreeLifecycleOwner {
    androidx.lifecycle.LifecycleOwner get(android.view.View);
}

-keep,includedescriptorclasses class androidx.tracing.Trace {
    void beginSection(java.lang.String);
    void endSection();
    void forceEnableAppTracing();
}

-keep,includedescriptorclasses class com.plasticbuild.ripple.data.ActionType {
    com.plasticbuild.ripple.data.ActionType CTS_AUTO;
}

-keep,includedescriptorclasses class com.plasticbuild.ripple.data.GestureType {
    com.plasticbuild.ripple.data.GestureType DOUBLE_TAP;
    com.plasticbuild.ripple.data.GestureType LONG_PRESS;
}

-keep,includedescriptorclasses class com.plasticbuild.ripple.data.OverlayConfig {
    com.plasticbuild.ripple.data.OverlayConfig copy$default(com.plasticbuild.ripple.data.OverlayConfig,boolean,boolean,boolean,int,java.util.List,int,java.lang.Object);
    int getActiveSegmentIndex();
    java.util.List getSegments();
}

-keep,includedescriptorclasses class com.plasticbuild.ripple.data.OverlayConfigCodec {
    com.plasticbuild.ripple.data.OverlayConfig decode$default(com.plasticbuild.ripple.data.OverlayConfigCodec,java.lang.String,com.plasticbuild.ripple.data.OverlayConfig,kotlin.jvm.functions.Function2,int,java.lang.Object);
    com.plasticbuild.ripple.data.OverlayConfigCodec INSTANCE;
    java.lang.String encode(com.plasticbuild.ripple.data.OverlayConfig);
}

-keep,includedescriptorclasses class com.plasticbuild.ripple.data.OverlaySegment {
    com.plasticbuild.ripple.data.OverlaySegment copy$default(com.plasticbuild.ripple.data.OverlaySegment,int,int,int,int,java.util.Map,java.util.Map,int,int,int,int,int,int,java.lang.String,boolean,float,int,java.lang.Object);
    float getHeightDp();
    int getHeight();
    int getTargetScreen();
    int getWidth();
    java.util.Map getGestureData();
    java.util.Map getGestures();
}

-keep,includedescriptorclasses class com.plasticbuild.ripple.ocr.TesseractEngine {
    com.plasticbuild.ripple.ocr.TesseractEngine INSTANCE;
    java.lang.Object extractText(android.content.Context,android.graphics.Bitmap,kotlin.coroutines.Continuation);
}

-keep,includedescriptorclasses class com.plasticbuild.ripple.ui.components.TextNode {
    android.graphics.Rect getBounds();
    java.lang.String getFullText();
    java.util.List getWords();
}

-keep,includedescriptorclasses class com.plasticbuild.ripple.ui.components.Word {
    android.graphics.RectF getBounds();
    java.lang.String getText();
}

-keep,includedescriptorclasses class com.google.android.gms.tasks.Tasks {
    java.lang.Object await(com.google.android.gms.tasks.Task,long,java.util.concurrent.TimeUnit);
}

-keep,includedescriptorclasses class com.google.common.util.concurrent.ListenableFuture {
    void addListener(java.lang.Runnable,java.util.concurrent.Executor);
}

-keep,includedescriptorclasses class com.google.mlkit.vision.common.InputImage {
    com.google.mlkit.vision.common.InputImage fromBitmap(android.graphics.Bitmap,int);
}

-keep,includedescriptorclasses class com.google.mlkit.vision.text.Text {
    java.util.List getTextBlocks();
}

-keep,includedescriptorclasses class com.google.mlkit.vision.text.Text$Element {
    float getConfidence();
    java.lang.String getText();
}

-keep,includedescriptorclasses class com.google.mlkit.vision.text.Text$Line {
    float getConfidence();
    java.lang.String getText();
    java.util.List getElements();
}

-keep,includedescriptorclasses class com.google.mlkit.vision.text.Text$TextBase {
    android.graphics.Rect getBoundingBox();
}

-keep,includedescriptorclasses class com.google.mlkit.vision.text.Text$TextBlock {
    java.util.List getLines();
}

-keep,includedescriptorclasses class com.google.mlkit.vision.text.TextRecognition {
    com.google.mlkit.vision.text.TextRecognizer getClient(com.google.mlkit.vision.text.TextRecognizerOptionsInterface);
}

-keep,includedescriptorclasses class com.google.mlkit.vision.text.TextRecognizer {
    com.google.android.gms.tasks.Task process(com.google.mlkit.vision.common.InputImage);
    void close();
}

-keep class com.google.mlkit.vision.text.TextRecognizerOptionsInterface

-keep,includedescriptorclasses class com.google.mlkit.vision.text.latin.TextRecognizerOptions {
    com.google.mlkit.vision.text.latin.TextRecognizerOptions DEFAULT_OPTIONS;
}

-keep,includedescriptorclasses class com.tom_roush.pdfbox.android.PDFBoxResourceLoader {
    void init(android.content.Context);
}

-keep,includedescriptorclasses class com.tom_roush.pdfbox.pdmodel.PDDocument {
    com.tom_roush.pdfbox.pdmodel.PDDocument load(byte[]);
    com.tom_roush.pdfbox.pdmodel.PDPage getPage(int);
    int getNumberOfPages();
}

-keep,includedescriptorclasses class com.tom_roush.pdfbox.pdmodel.PDPage {
    com.tom_roush.pdfbox.pdmodel.common.PDRectangle getMediaBox();
    int getRotation();
    java.io.InputStream getContents();
}

-keep,includedescriptorclasses class com.tom_roush.pdfbox.pdmodel.common.PDRectangle {
    float getHeight();
    float getWidth();
}

-keep,includedescriptorclasses class com.tom_roush.pdfbox.text.PDFTextStripper {
    <init>();
    java.lang.String getText(com.tom_roush.pdfbox.pdmodel.PDDocument);
    void setEndPage(int);
    void setStartPage(int);
}

-keep,includedescriptorclasses class javax.inject.Provider {
    java.lang.Object get();
}

-keep class kotlin.ExceptionsKt

-keep,includedescriptorclasses class kotlin.ExceptionsKt__ExceptionsKt {
    void addSuppressed(java.lang.Throwable,java.lang.Throwable);
}

-keep class kotlin.Function

-keep,includedescriptorclasses class kotlin.KotlinNothingValueException {
    <init>();
}

-keep,includedescriptorclasses class kotlin.Lazy {
    java.lang.Object getValue();
}

-keep class kotlin.LazyKt

-keep,includedescriptorclasses class kotlin.LazyKt__LazyJVMKt {
    kotlin.Lazy lazy(kotlin.jvm.functions.Function0);
}

-keep,includedescriptorclasses class kotlin.NoWhenBranchMatchedException {
    <init>();
}

-keep,includedescriptorclasses class kotlin.Pair {
    <init>(java.lang.Object,java.lang.Object);
    java.lang.Object component1();
    java.lang.Object component2();
}

-keep,includedescriptorclasses class kotlin.Result {
    boolean isFailure-impl(java.lang.Object);
    java.lang.Object constructor-impl(java.lang.Object);
    java.lang.Object unbox-impl();
    java.lang.Throwable exceptionOrNull-impl(java.lang.Object);
    kotlin.Result box-impl(java.lang.Object);
    kotlin.Result$Companion Companion;
}

-keep,includedescriptorclasses class kotlin.ResultKt {
    java.lang.Object createFailure(java.lang.Throwable);
    void throwOnFailure(java.lang.Object);
}

-keep,includedescriptorclasses class kotlin.TuplesKt {
    kotlin.Pair to(java.lang.Object,java.lang.Object);
}

-keep,includedescriptorclasses class kotlin.Unit {
    kotlin.Unit INSTANCE;
}

-keep,includedescriptorclasses class kotlin.collections.AbstractIterator {
    <init>();
    void computeNext();
    void done();
    void setNext(java.lang.Object);
}

-keep,includedescriptorclasses class kotlin.collections.ArrayDeque {
    <init>();
    boolean isEmpty();
    java.lang.Object removeFirstOrNull();
    void addLast(java.lang.Object);
}

-keep class kotlin.collections.ArraysKt

-keep,includedescriptorclasses class kotlin.collections.ArraysKt___ArraysJvmKt {
    byte[] copyOfRange(byte[],int,int);
}

-keep,includedescriptorclasses class kotlin.collections.ArraysKt___ArraysKt {
    java.lang.String joinToString$default(byte[],java.lang.CharSequence,java.lang.CharSequence,java.lang.CharSequence,int,java.lang.CharSequence,kotlin.jvm.functions.Function1,int,java.lang.Object);
}

-keep class kotlin.collections.CollectionsKt

-keep,includedescriptorclasses class kotlin.collections.CollectionsKt__CollectionsJVMKt {
    java.util.List listOf(java.lang.Object);
}

-keep,includedescriptorclasses class kotlin.collections.CollectionsKt__CollectionsKt {
    java.util.List emptyList();
    java.util.List listOf(java.lang.Object[]);
    void throwIndexOverflow();
}

-keep,includedescriptorclasses class kotlin.collections.CollectionsKt__IterablesKt {
    int collectionSizeOrDefault(java.lang.Iterable,int);
}

-keep,includedescriptorclasses class kotlin.collections.CollectionsKt__MutableCollectionsKt {
    boolean addAll(java.util.Collection,java.lang.Iterable);
}

-keep,includedescriptorclasses class kotlin.collections.CollectionsKt___CollectionsKt {
    boolean contains(java.lang.Iterable,java.lang.Object);
    int count(java.lang.Iterable);
    java.lang.Object first(java.util.List);
    java.lang.Object firstOrNull(java.util.List);
    java.lang.Object last(java.util.List);
    java.lang.Object lastOrNull(java.util.List);
    java.lang.Object single(java.util.List);
    java.lang.String joinToString$default(java.lang.Iterable,java.lang.CharSequence,java.lang.CharSequence,java.lang.CharSequence,int,java.lang.CharSequence,kotlin.jvm.functions.Function1,int,java.lang.Object);
    java.util.List distinct(java.lang.Iterable);
    java.util.List drop(java.lang.Iterable,int);
    java.util.List plus(java.util.Collection,java.lang.Iterable);
    java.util.List sorted(java.lang.Iterable);
    java.util.List sortedWith(java.lang.Iterable,java.util.Comparator);
    java.util.List toList(java.lang.Iterable);
    java.util.Set toSet(java.lang.Iterable);
    kotlin.sequences.Sequence asSequence(java.lang.Iterable);
}

-keep class kotlin.collections.MapsKt

-keep,includedescriptorclasses class kotlin.collections.MapsKt__MapsKt {
    java.util.Map mapOf(kotlin.Pair[]);
    java.util.Map mutableMapOf(kotlin.Pair[]);
}

-keep class kotlin.collections.SetsKt

-keep,includedescriptorclasses class kotlin.collections.SetsKt__SetsKt {
    java.util.Set setOf(java.lang.Object[]);
}

-keep,includedescriptorclasses class kotlin.collections.SetsKt___SetsKt {
    java.util.Set minus(java.util.Set,java.lang.Iterable);
}

-keep class kotlin.comparisons.ComparisonsKt

-keep,includedescriptorclasses class kotlin.comparisons.ComparisonsKt__ComparisonsKt {
    int compareValues(java.lang.Comparable,java.lang.Comparable);
    int compareValuesBy(java.lang.Object,java.lang.Object,kotlin.jvm.functions.Function1[]);
}

-keep,includedescriptorclasses class kotlin.coroutines.AbstractCoroutineContextElement {
    <init>(kotlin.coroutines.CoroutineContext$Key);
    kotlin.coroutines.CoroutineContext minusKey(kotlin.coroutines.CoroutineContext$Key);
    kotlin.coroutines.CoroutineContext$Element get(kotlin.coroutines.CoroutineContext$Key);
    kotlin.coroutines.CoroutineContext$Key getKey();
}

-keep,includedescriptorclasses class kotlin.coroutines.Continuation {
    kotlin.coroutines.CoroutineContext getContext();
    void resumeWith(java.lang.Object);
}

-keep,includedescriptorclasses class kotlin.coroutines.ContinuationInterceptor {
    kotlin.coroutines.Continuation interceptContinuation(kotlin.coroutines.Continuation);
    kotlin.coroutines.ContinuationInterceptor$Key Key;
    kotlin.coroutines.CoroutineContext minusKey(kotlin.coroutines.CoroutineContext$Key);
    kotlin.coroutines.CoroutineContext$Element get(kotlin.coroutines.CoroutineContext$Key);
    void releaseInterceptedContinuation(kotlin.coroutines.Continuation);
}

-keep,includedescriptorclasses class kotlin.coroutines.ContinuationInterceptor$DefaultImpls {
    kotlin.coroutines.CoroutineContext minusKey(kotlin.coroutines.ContinuationInterceptor,kotlin.coroutines.CoroutineContext$Key);
    kotlin.coroutines.CoroutineContext$Element get(kotlin.coroutines.ContinuationInterceptor,kotlin.coroutines.CoroutineContext$Key);
    void releaseInterceptedContinuation(kotlin.coroutines.ContinuationInterceptor,kotlin.coroutines.Continuation);
}

-keep,includedescriptorclasses class kotlin.coroutines.CoroutineContext {
    java.lang.Object fold(java.lang.Object,kotlin.jvm.functions.Function2);
    kotlin.coroutines.CoroutineContext minusKey(kotlin.coroutines.CoroutineContext$Key);
    kotlin.coroutines.CoroutineContext plus(kotlin.coroutines.CoroutineContext);
    kotlin.coroutines.CoroutineContext$Element get(kotlin.coroutines.CoroutineContext$Key);
}

-keep,includedescriptorclasses class kotlin.coroutines.CoroutineContext$Element {
    java.lang.Object fold(java.lang.Object,kotlin.jvm.functions.Function2);
    kotlin.coroutines.CoroutineContext minusKey(kotlin.coroutines.CoroutineContext$Key);
    kotlin.coroutines.CoroutineContext$Element get(kotlin.coroutines.CoroutineContext$Key);
    kotlin.coroutines.CoroutineContext$Key getKey();
}

-keep,includedescriptorclasses class kotlin.coroutines.CoroutineContext$Element$DefaultImpls {
    java.lang.Object fold(kotlin.coroutines.CoroutineContext$Element,java.lang.Object,kotlin.jvm.functions.Function2);
    kotlin.coroutines.CoroutineContext minusKey(kotlin.coroutines.CoroutineContext$Element,kotlin.coroutines.CoroutineContext$Key);
    kotlin.coroutines.CoroutineContext plus(kotlin.coroutines.CoroutineContext$Element,kotlin.coroutines.CoroutineContext);
    kotlin.coroutines.CoroutineContext$Element get(kotlin.coroutines.CoroutineContext$Element,kotlin.coroutines.CoroutineContext$Key);
}

-keep class kotlin.coroutines.CoroutineContext$Key

-keep,includedescriptorclasses class kotlin.coroutines.EmptyCoroutineContext {
    kotlin.coroutines.EmptyCoroutineContext INSTANCE;
}

-keep class kotlin.coroutines.intrinsics.IntrinsicsKt

-keep,includedescriptorclasses class kotlin.coroutines.intrinsics.IntrinsicsKt__IntrinsicsJvmKt {
    kotlin.coroutines.Continuation intercepted(kotlin.coroutines.Continuation);
}

-keep,includedescriptorclasses class kotlin.coroutines.intrinsics.IntrinsicsKt__IntrinsicsKt {
    java.lang.Object getCOROUTINE_SUSPENDED();
}

-keep,includedescriptorclasses class kotlin.coroutines.jvm.internal.BaseContinuationImpl {
    java.lang.Object invokeSuspend(java.lang.Object);
    kotlin.coroutines.Continuation create(java.lang.Object,kotlin.coroutines.Continuation);
    kotlin.coroutines.Continuation create(kotlin.coroutines.Continuation);
}

-keep,includedescriptorclasses class kotlin.coroutines.jvm.internal.Boxing {
    java.lang.Float boxFloat(float);
    java.lang.Integer boxInt(int);
}

-keep,includedescriptorclasses class kotlin.coroutines.jvm.internal.ContinuationImpl {
    <init>(kotlin.coroutines.Continuation);
}

-keep class kotlin.coroutines.jvm.internal.CoroutineStackFrame

-keep,includedescriptorclasses class kotlin.coroutines.jvm.internal.DebugProbesKt {
    void probeCoroutineSuspended(kotlin.coroutines.Continuation);
}

-keep class kotlin.coroutines.jvm.internal.SuspendFunction

-keep,includedescriptorclasses class kotlin.coroutines.jvm.internal.SuspendLambda {
    <init>(int,kotlin.coroutines.Continuation);
}

-keep,includedescriptorclasses class kotlin.enums.EnumEntriesKt {
    kotlin.enums.EnumEntries enumEntries(java.lang.Enum[]);
}

-keep,includedescriptorclasses class kotlin.io.ByteStreamsKt {
    byte[] readBytes(java.io.InputStream);
}

-keep,includedescriptorclasses class kotlin.io.CloseableKt {
    void closeFinally(java.io.Closeable,java.lang.Throwable);
}

-keep class kotlin.io.FilesKt

-keep,includedescriptorclasses class kotlin.io.FilesKt__FileReadWriteKt {
    byte[] readBytes(java.io.File);
    void writeBytes(java.io.File,byte[]);
    void writeText$default(java.io.File,java.lang.String,java.nio.charset.Charset,int,java.lang.Object);
}

-keep,includedescriptorclasses class kotlin.io.FilesKt__UtilsKt {
    java.io.File resolve(java.io.File,java.lang.String);
}

-keep,includedescriptorclasses class kotlin.jdk7.AutoCloseableKt {
    void closeFinally(java.lang.AutoCloseable,java.lang.Throwable);
}

-keep,includedescriptorclasses class kotlin.jvm.functions.Function0 {
    java.lang.Object invoke();
}

-keep,includedescriptorclasses class kotlin.jvm.functions.Function1 {
    java.lang.Object invoke(java.lang.Object);
}

-keep,includedescriptorclasses class kotlin.jvm.functions.Function2 {
    java.lang.Object invoke(java.lang.Object,java.lang.Object);
}

-keep,includedescriptorclasses class kotlin.jvm.internal.CallableReference {
    java.lang.Object receiver;
}

-keep class kotlin.jvm.internal.FunctionBase

-keep class kotlin.jvm.internal.FunctionReference

-keep,includedescriptorclasses class kotlin.jvm.internal.FunctionReferenceImpl {
    <init>(int,java.lang.Class,java.lang.String,java.lang.String,int);
    <init>(int,java.lang.Object,java.lang.Class,java.lang.String,java.lang.String,int);
}

-keep,includedescriptorclasses class kotlin.jvm.internal.InlineMarker {
    void finallyEnd(int);
    void finallyStart(int);
}

-keep,includedescriptorclasses class kotlin.jvm.internal.Intrinsics {
    boolean areEqual(java.lang.Object,java.lang.Object);
    void checkNotNull(java.lang.Object);
    void checkNotNull(java.lang.Object,java.lang.String);
    void checkNotNullExpressionValue(java.lang.Object,java.lang.String);
    void checkNotNullParameter(java.lang.Object,java.lang.String);
    void throwUninitializedPropertyAccessException(java.lang.String);
}

-keep class kotlin.jvm.internal.Intrinsics$Kotlin

-keep,includedescriptorclasses class kotlin.jvm.internal.Lambda {
    <init>(int);
}

-keep class kotlin.jvm.internal.PropertyReference

-keep class kotlin.jvm.internal.PropertyReference1

-keep,includedescriptorclasses class kotlin.jvm.internal.PropertyReference1Impl {
    <init>(java.lang.Class,java.lang.String,java.lang.String,int);
    java.lang.Object get(java.lang.Object);
}

-keep,includedescriptorclasses class kotlin.jvm.internal.Ref$BooleanRef {
    <init>();
    boolean element;
}

-keep,includedescriptorclasses class kotlin.jvm.internal.Ref$FloatRef {
    <init>();
    float element;
}

-keep,includedescriptorclasses class kotlin.jvm.internal.Ref$ObjectRef {
    <init>();
    java.lang.Object element;
}

-keep,includedescriptorclasses class kotlin.jvm.internal.Reflection {
    kotlin.reflect.KClass getOrCreateKotlinClass(java.lang.Class);
}

-keep class kotlin.jvm.internal.markers.KMappedMarker

-keep class kotlin.math.MathKt

-keep,includedescriptorclasses class kotlin.math.MathKt__MathJVMKt {
    int roundToInt(float);
}

-keep,includedescriptorclasses class kotlin.ranges.IntProgression {
    int getFirst();
    int getLast();
    int getStep();
}

-keep,includedescriptorclasses class kotlin.ranges.LongProgression {
    long getFirst();
    long getLast();
}

-keep,includedescriptorclasses class kotlin.ranges.LongRange {
    <init>(long,long);
}

-keep class kotlin.ranges.RangesKt

-keep,includedescriptorclasses class kotlin.ranges.RangesKt___RangesKt {
    kotlin.ranges.IntProgression step(kotlin.ranges.IntProgression,int);
    kotlin.ranges.IntRange until(int,int);
}

-keep class kotlin.reflect.KAnnotatedElement

-keep class kotlin.reflect.KCallable

-keep,includedescriptorclasses class kotlin.reflect.KClass {
    java.lang.String getSimpleName();
}

-keep class kotlin.reflect.KFunction

-keep class kotlin.reflect.KProperty

-keep,includedescriptorclasses class kotlin.reflect.KProperty1 {
    java.lang.Object get(java.lang.Object);
}

-keep,includedescriptorclasses class kotlin.sequences.Sequence {
    java.util.Iterator iterator();
}

-keep class kotlin.sequences.SequencesKt

-keep,includedescriptorclasses class kotlin.sequences.SequencesKt___SequencesKt {
    int count(kotlin.sequences.Sequence);
    java.util.List toList(kotlin.sequences.Sequence);
    kotlin.sequences.Sequence filter(kotlin.sequences.Sequence,kotlin.jvm.functions.Function1);
    kotlin.sequences.Sequence zipWithNext(kotlin.sequences.Sequence,kotlin.jvm.functions.Function2);
}

-keep class kotlin.text.CharsKt

-keep,includedescriptorclasses class kotlin.text.CharsKt__CharJVMKt {
    boolean isWhitespace(char);
}

-keep,includedescriptorclasses class kotlin.text.Charsets {
    java.nio.charset.Charset US_ASCII;
    java.nio.charset.Charset UTF_8;
}

-keep,includedescriptorclasses class kotlin.text.Regex {
    <init>(java.lang.String);
    java.lang.String replace(java.lang.CharSequence,java.lang.String);
    kotlin.sequences.Sequence findAll$default(kotlin.text.Regex,java.lang.CharSequence,int,int,java.lang.Object);
}

-keep class kotlin.text.StringsKt

-keep,includedescriptorclasses class kotlin.text.StringsKt__StringsJVMKt {
    boolean endsWith(java.lang.String,java.lang.String,boolean);
    boolean equals(java.lang.String,java.lang.String,boolean);
}

-keep,includedescriptorclasses class kotlin.text.StringsKt__StringsKt {
    boolean contains$default(java.lang.CharSequence,java.lang.CharSequence,boolean,int,java.lang.Object);
    boolean contains(java.lang.CharSequence,java.lang.CharSequence,boolean);
}

-keep,includedescriptorclasses class kotlin.time.AbstractLongTimeSource {
    <init>(kotlin.time.DurationUnit);
    long read();
}

-keep,includedescriptorclasses class kotlin.time.Duration {
    boolean isNegative-impl(long);
    java.lang.String toString-impl(long);
    kotlin.time.Duration box-impl(long);
    kotlin.time.Duration$Companion Companion;
    long getInWholeMilliseconds-impl(long);
    long unbox-impl();
}

-keep,includedescriptorclasses class kotlin.time.Duration$Companion {
    long getINFINITE-UwyO8pc();
    long parse-UwyO8pc(java.lang.String);
}

-keep,includedescriptorclasses class kotlin.time.DurationKt {
    long toDuration(int,kotlin.time.DurationUnit);
    long toDuration(long,kotlin.time.DurationUnit);
}

-keep,includedescriptorclasses class kotlin.time.DurationUnit {
    kotlin.time.DurationUnit MILLISECONDS;
    kotlin.time.DurationUnit SECONDS;
}

-keep class kotlin.time.TimeSource

-keep class kotlin.time.TimeSource$WithComparableMarks

-keep,includedescriptorclasses class kotlinx.coroutines.AbstractCoroutine {
    <init>(kotlin.coroutines.CoroutineContext,boolean,boolean);
    kotlin.coroutines.CoroutineContext getContext();
    kotlin.coroutines.CoroutineContext getCoroutineContext();
    void start(kotlinx.coroutines.CoroutineStart,java.lang.Object,kotlin.jvm.functions.Function2);
}

-keep,includedescriptorclasses class kotlinx.coroutines.BuildersKt {
    java.lang.Object runBlocking$default(kotlin.coroutines.CoroutineContext,kotlin.jvm.functions.Function2,int,java.lang.Object);
    java.lang.Object runBlocking(kotlin.coroutines.CoroutineContext,kotlin.jvm.functions.Function2);
    java.lang.Object withContext(kotlin.coroutines.CoroutineContext,kotlin.jvm.functions.Function2,kotlin.coroutines.Continuation);
    kotlinx.coroutines.Job launch$default(kotlinx.coroutines.CoroutineScope,kotlin.coroutines.CoroutineContext,kotlinx.coroutines.CoroutineStart,kotlin.jvm.functions.Function2,int,java.lang.Object);
}

-keep,includedescriptorclasses class kotlinx.coroutines.CancellableContinuation {
    boolean isActive();
    void invokeOnCancellation(kotlin.jvm.functions.Function1);
    void resume(java.lang.Object,kotlin.jvm.functions.Function1);
    void resumeUndispatched(kotlinx.coroutines.CoroutineDispatcher,java.lang.Object);
}

-keep,includedescriptorclasses class kotlinx.coroutines.CancellableContinuationImpl {
    <init>(kotlin.coroutines.Continuation,int);
    java.lang.Object getResult();
    void initCancellability();
}

-keep,includedescriptorclasses class kotlinx.coroutines.CancellableContinuationKt {
    void disposeOnCancellation(kotlinx.coroutines.CancellableContinuation,kotlinx.coroutines.DisposableHandle);
}

-keep class kotlinx.coroutines.ChildJob

-keep,includedescriptorclasses class kotlinx.coroutines.CompletableJob {
    boolean complete();
}

-keep,includedescriptorclasses class kotlinx.coroutines.CoroutineDispatcher {
    <init>();
    boolean isDispatchNeeded(kotlin.coroutines.CoroutineContext);
    java.lang.String toString();
    kotlin.coroutines.Continuation interceptContinuation(kotlin.coroutines.Continuation);
    kotlinx.coroutines.CoroutineDispatcher$Key Key;
    void dispatch(kotlin.coroutines.CoroutineContext,java.lang.Runnable);
    void dispatchYield(kotlin.coroutines.CoroutineContext,java.lang.Runnable);
}

-keep,includedescriptorclasses class kotlinx.coroutines.CoroutineExceptionHandler {
    kotlinx.coroutines.CoroutineExceptionHandler$Key Key;
    void handleException(kotlin.coroutines.CoroutineContext,java.lang.Throwable);
}

-keep,includedescriptorclasses class kotlinx.coroutines.CoroutineExceptionHandlerKt {
    void handleCoroutineException(kotlin.coroutines.CoroutineContext,java.lang.Throwable);
}

-keep,includedescriptorclasses class kotlinx.coroutines.CoroutineName {
    <init>(java.lang.String);
}

-keep,includedescriptorclasses class kotlinx.coroutines.CoroutineScope {
    kotlin.coroutines.CoroutineContext getCoroutineContext();
}

-keep,includedescriptorclasses class kotlinx.coroutines.CoroutineScopeKt {
    boolean isActive(kotlinx.coroutines.CoroutineScope);
    kotlinx.coroutines.CoroutineScope CoroutineScope(kotlin.coroutines.CoroutineContext);
    void cancel$default(kotlinx.coroutines.CoroutineScope,java.util.concurrent.CancellationException,int,java.lang.Object);
}

-keep,includedescriptorclasses class kotlinx.coroutines.CoroutineStart {
    kotlinx.coroutines.CoroutineStart UNDISPATCHED;
}

-keep,includedescriptorclasses class kotlinx.coroutines.DebugKt {
    boolean getRECOVER_STACK_TRACES();
}

-keep,includedescriptorclasses class kotlinx.coroutines.DefaultExecutorKt {
    kotlinx.coroutines.Delay getDefaultDelay();
}

-keep,includedescriptorclasses class kotlinx.coroutines.Delay {
    java.lang.Object delay(long,kotlin.coroutines.Continuation);
    kotlinx.coroutines.DisposableHandle invokeOnTimeout(long,java.lang.Runnable,kotlin.coroutines.CoroutineContext);
    void scheduleResumeAfterDelay(long,kotlinx.coroutines.CancellableContinuation);
}

-keep,includedescriptorclasses class kotlinx.coroutines.Delay$DefaultImpls {
    java.lang.Object delay(kotlinx.coroutines.Delay,long,kotlin.coroutines.Continuation);
}

-keep,includedescriptorclasses class kotlinx.coroutines.DelayKt {
    java.lang.Object delay(long,kotlin.coroutines.Continuation);
}

-keep,includedescriptorclasses class kotlinx.coroutines.DelayWithTimeoutDiagnostics {
    java.lang.String timeoutMessage-LRDsOJo(long);
}

-keep,includedescriptorclasses class kotlinx.coroutines.Dispatchers {
    kotlinx.coroutines.CoroutineDispatcher getDefault();
    kotlinx.coroutines.MainCoroutineDispatcher getMain();
}

-keep,includedescriptorclasses class kotlinx.coroutines.ExecutorsKt {
    kotlinx.coroutines.CoroutineDispatcher from(java.util.concurrent.Executor);
}

-keep,includedescriptorclasses class kotlinx.coroutines.InterruptibleKt {
    java.lang.Object runInterruptible(kotlin.coroutines.CoroutineContext,kotlin.jvm.functions.Function0,kotlin.coroutines.Continuation);
}

-keep,includedescriptorclasses class kotlinx.coroutines.Job {
    boolean isActive();
    boolean isCompleted();
    kotlinx.coroutines.Job$Key Key;
    void cancel(java.util.concurrent.CancellationException);
}

-keep,includedescriptorclasses class kotlinx.coroutines.Job$DefaultImpls {
    kotlinx.coroutines.DisposableHandle invokeOnCompletion$default(kotlinx.coroutines.Job,boolean,boolean,kotlin.jvm.functions.Function1,int,java.lang.Object);
}

-keep,includedescriptorclasses class kotlinx.coroutines.JobImpl {
    <init>(kotlinx.coroutines.Job);
}

-keep,includedescriptorclasses class kotlinx.coroutines.JobKt {
    java.lang.Object cancelAndJoin(kotlinx.coroutines.Job,kotlin.coroutines.Continuation);
    kotlinx.coroutines.CompletableJob Job$default(kotlinx.coroutines.Job,int,java.lang.Object);
    kotlinx.coroutines.Job getJob(kotlin.coroutines.CoroutineContext);
}

-keep,includedescriptorclasses class kotlinx.coroutines.JobSupport {
    boolean childCancelled(java.lang.Throwable);
    java.lang.Object join(kotlin.coroutines.Continuation);
    java.lang.String toString();
    java.lang.Throwable getCompletionCause();
    java.lang.Throwable getCompletionExceptionOrNull();
    kotlin.sequences.Sequence getChildren();
}

-keep,includedescriptorclasses class kotlinx.coroutines.MainCoroutineDispatcher {
    <init>();
    kotlinx.coroutines.MainCoroutineDispatcher getImmediate();
}

-keep class kotlinx.coroutines.ParentJob

-keep class kotlinx.coroutines.TimeoutCancellationException

-keep,includedescriptorclasses class kotlinx.coroutines.TimeoutKt {
    java.lang.Object withTimeout(long,kotlin.jvm.functions.Function2,kotlin.coroutines.Continuation);
    java.lang.Object withTimeout-KLykuaI(long,kotlin.jvm.functions.Function2,kotlin.coroutines.Continuation);
}

-keep,includedescriptorclasses class kotlinx.coroutines.YieldContext {
    boolean dispatcherWasUnconfined;
    kotlinx.coroutines.YieldContext$Key Key;
}

-keep,includedescriptorclasses class kotlinx.coroutines.YieldKt {
    java.lang.Object yield(kotlin.coroutines.Continuation);
}

-keep class kotlinx.coroutines.channels.Channel

-keep,includedescriptorclasses class kotlinx.coroutines.channels.ChannelKt {
    kotlinx.coroutines.channels.Channel Channel$default(int,kotlinx.coroutines.channels.BufferOverflow,kotlin.jvm.functions.Function1,int,java.lang.Object);
}

-keep,includedescriptorclasses class kotlinx.coroutines.channels.ReceiveChannel {
    java.lang.Object receive(kotlin.coroutines.Continuation);
    kotlinx.coroutines.selects.SelectClause1 getOnReceive();
}

-keep,includedescriptorclasses class kotlinx.coroutines.channels.SendChannel {
    java.lang.Object trySend-JP2dKIU(java.lang.Object);
}

-keep,includedescriptorclasses class kotlinx.coroutines.debug.internal.DebugProbesImpl {
    boolean isInstalled$kotlinx_coroutines_debug();
    kotlinx.coroutines.debug.internal.DebugProbesImpl INSTANCE;
    void dumpCoroutines(java.io.PrintStream);
    void install$kotlinx_coroutines_core();
    void uninstall$kotlinx_coroutines_core();
}

-keep,includedescriptorclasses class kotlinx.coroutines.internal.CoroutineExceptionHandlerImplKt {
    void ensurePlatformExceptionHandlerLoaded(kotlinx.coroutines.CoroutineExceptionHandler);
}

-keep,includedescriptorclasses class kotlinx.coroutines.internal.ExceptionSuccessfullyProcessed {
    kotlinx.coroutines.internal.ExceptionSuccessfullyProcessed INSTANCE;
}

-keep,includedescriptorclasses class kotlinx.coroutines.internal.StackTraceRecoveryKt {
    java.lang.Throwable unwrapImpl(java.lang.Throwable);
}

-keep,includedescriptorclasses class kotlinx.coroutines.internal.ThreadSafeHeap {
    <init>();
    boolean isEmpty();
    boolean remove(kotlinx.coroutines.internal.ThreadSafeHeapNode);
    kotlinx.coroutines.internal.ThreadSafeHeapNode find(kotlin.jvm.functions.Function1);
    kotlinx.coroutines.internal.ThreadSafeHeapNode firstImpl();
    kotlinx.coroutines.internal.ThreadSafeHeapNode removeAtImpl(int);
    kotlinx.coroutines.internal.ThreadSafeHeapNode removeFirstOrNull();
    void addLast(kotlinx.coroutines.internal.ThreadSafeHeapNode);
}

-keep,includedescriptorclasses class kotlinx.coroutines.internal.ThreadSafeHeapNode {
    int getIndex();
    kotlinx.coroutines.internal.ThreadSafeHeap getHeap();
    void setHeap(kotlinx.coroutines.internal.ThreadSafeHeap);
    void setIndex(int);
}

-keep,includedescriptorclasses class com.plasticbuild.ripple.AssistantActivity {
    com.plasticbuild.ripple.AssistantActivity$Companion Companion;
}

-keep,includedescriptorclasses class com.plasticbuild.ripple.AssistantActivity$Companion {
    android.content.Intent intent$app_debug(android.content.Context,java.lang.String);
}

-keep,includedescriptorclasses class com.plasticbuild.ripple.AssistantLaunchCapture {
    java.lang.String begin();
    com.plasticbuild.ripple.AssistantLaunchCapture INSTANCE;
    void close(java.lang.String);
    void completeWithoutScreenshot(java.lang.String);
}

-keep,includedescriptorclasses class com.plasticbuild.ripple.AssistantPreferences {
    boolean phoneActionsEnabled(android.content.Context);
    com.plasticbuild.ripple.AssistantPreferences INSTANCE;
}

-keep,includedescriptorclasses class com.plasticbuild.ripple.ChatCompletionBackend {
    java.lang.Object complete(android.content.Context,java.util.List,java.lang.String,boolean,kotlin.jvm.functions.Function1,kotlin.coroutines.Continuation);
}

-keep,includedescriptorclasses class com.plasticbuild.ripple.ChatProvider {
    com.plasticbuild.ripple.ChatProvider LOCAL;
}

-keep,includedescriptorclasses class com.plasticbuild.ripple.CopyOcr {
    float score(java.lang.String,float,int);
}

-keep,includedescriptorclasses class com.plasticbuild.ripple.LocalObjectDetector {
    int getActiveSessions$app_debug();
    java.lang.Object detect(android.content.Context,android.graphics.Bitmap,kotlin.coroutines.Continuation);
    com.plasticbuild.ripple.LocalObjectDetector INSTANCE;
}

-keep,includedescriptorclasses class com.plasticbuild.ripple.LumoAttachment {
    java.lang.String getName();
    com.plasticbuild.ripple.LumoPdf getPdf();
}

-keep,includedescriptorclasses class com.plasticbuild.ripple.LumoChatKt {
    void LumoChatContent(java.lang.String,androidx.compose.ui.Modifier,kotlin.jvm.functions.Function0,boolean,kotlin.jvm.functions.Function0,kotlin.jvm.functions.Function0,kotlin.jvm.functions.Function2,kotlin.jvm.functions.Function0,kotlin.jvm.functions.Function1,kotlin.jvm.functions.Function0,com.plasticbuild.ripple.LumoConversation,kotlin.jvm.functions.Function2,boolean,java.lang.Boolean,boolean,androidx.compose.runtime.Composer,int,int,int);
}

-keep,includedescriptorclasses class com.plasticbuild.ripple.LumoConversation {
    <init>(android.content.Context,java.lang.String,android.graphics.Bitmap,java.lang.String,boolean,com.plasticbuild.ripple.ChatProvider,java.lang.String,java.lang.String,boolean,com.plasticbuild.ripple.ChatCompletionBackend,kotlin.jvm.functions.Function1,boolean,kotlin.jvm.functions.Function3,kotlin.jvm.functions.Function3,boolean,java.lang.String,com.plasticbuild.ripple.WorkspaceId,boolean,boolean,int,kotlin.jvm.internal.DefaultConstructorMarker);
    androidx.compose.runtime.snapshots.SnapshotStateList getMessages();
    androidx.compose.runtime.snapshots.SnapshotStateList getStagedAttachments();
    boolean getBusy();
    int $stable;
    java.lang.Object stageFile(android.content.Context,android.net.Uri,kotlin.coroutines.Continuation);
    java.lang.String getError();
    void close();
}

-keep,includedescriptorclasses class com.plasticbuild.ripple.LumoMessage {
    java.lang.String getId();
    java.lang.String getRole();
    java.lang.String getText();
    java.util.List getAttachments();
    java.util.List getTools();
}

-keep,includedescriptorclasses class com.plasticbuild.ripple.LumoPdf {
    byte[] getBytes();
}

-keep,includedescriptorclasses class com.plasticbuild.ripple.LumoSupport {
    com.plasticbuild.ripple.LumoConversation conversation$app_debug(java.lang.String);
    com.plasticbuild.ripple.LumoSupport INSTANCE;
    void closeAssistant(java.lang.String);
}

-keep,includedescriptorclasses class com.plasticbuild.ripple.ObjectDetectionBox {
    float getBottom();
    float getConfidence();
    float getLeft();
    float getRight();
    float getTop();
    java.lang.String getLabel();
}

-keep,includedescriptorclasses class com.plasticbuild.ripple.ObjectDetectionResult {
    int getHeight();
    int getWidth();
    java.util.List getBoxes();
    long getElapsedMs();
    long getInferenceMs();
}

-keep,includedescriptorclasses class com.plasticbuild.ripple.ObjectDetectionSettings {
    boolean enabled(android.content.Context);
    com.plasticbuild.ripple.ObjectDetectionSettings INSTANCE;
    void setEnabled(android.content.Context,boolean);
}

-keep,includedescriptorclasses class com.plasticbuild.ripple.OcrAcceptance {
    android.graphics.Rect bounds(android.graphics.Rect,int,int);
    boolean word(java.lang.String,float,float,int,int);
    float confidence(float,float);
}

-keep,includedescriptorclasses class com.plasticbuild.ripple.WhisperModel {
    java.io.File ensureBundled(android.content.Context);
    com.plasticbuild.ripple.WhisperModel INSTANCE;
}

-keep,includedescriptorclasses class com.plasticbuild.ripple.WhisperModelCatalog {
    com.plasticbuild.ripple.WhisperModelCatalog INSTANCE;
    com.plasticbuild.ripple.WhisperModelProfile getBundled();
}

-keep,includedescriptorclasses class com.plasticbuild.ripple.WhisperModelProfile {
    java.lang.String getLanguage();
}

-keep,includedescriptorclasses class com.plasticbuild.ripple.WhisperNative {
    java.lang.String transcribe(long,float[],java.lang.String);
    long load(java.lang.String);
    com.plasticbuild.ripple.WhisperNative INSTANCE;
    void cancel(long);
    void release(long);
}
