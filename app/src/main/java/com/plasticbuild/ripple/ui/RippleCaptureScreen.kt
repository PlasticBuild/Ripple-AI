package com.plasticbuild.ripple.ui
import androidx.lifecycle.compose.collectAsStateWithLifecycle

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.net.Uri
import android.view.View
import android.webkit.WebView
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.zIndex
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.plasticbuild.ripple.MainActivity
import com.plasticbuild.ripple.data.SearchEngine
import com.plasticbuild.ripple.data.isNativeChat
import com.plasticbuild.ripple.data.isNativeTextChat
import com.plasticbuild.ripple.ocr.TesseractEngine
import com.plasticbuild.ripple.ui.components.CopyTextOverlayManager
import com.plasticbuild.ripple.utils.ImageUtils
import com.plasticbuild.ripple.utils.QrResultWithBounds
import com.plasticbuild.ripple.utils.QrScanner
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import java.lang.ref.WeakReference
import com.plasticbuild.ripple.*
import com.plasticbuild.ripple.ui.theme.InterfaceProminence
import com.plasticbuild.ripple.ui.theme.interfaceShape
import com.plasticbuild.ripple.ui.theme.interfaceSurface

private data class FreshScreenChatLaunch(val previousUrl:String,val url:String,val engine:SearchEngine,
 val provider:ChatProvider,val sourceGhost:Boolean,val ghost:Boolean,val reprocessSelection:Boolean=false)

// Keep the typed fresh-owner lookup outside the large Compose result lambda.
private fun freshScreenChatUrl(launch:FreshScreenChatLaunch?,engine:SearchEngine,ghost:Boolean):String? {
 if(launch==null)return null
 if(launch.engine!=engine||launch.ghost!=ghost)return null
 return launch.url
}

/** Contains no chat/input state: one explicit keyboard intent for one fresh privacy owner. */
internal class CaptureComposerKeyboardPresentation {
 internal data class Request(val token:Long,val url:String,val ghost:Boolean)
 var request:Request? by mutableStateOf(null);private set
 private var sequence=0L
 fun arm(url:String,ghost:Boolean){request=Request(++sequence,url,ghost)}
 fun token(url:String,ghost:Boolean)=request?.takeIf{it.url==url&&it.ghost==ghost}?.token
 fun consume(token:Long){if(request?.token==token)request=null}
 fun clear(){request=null}
}

/** Carries presentation only across privacy-owned content replacement. */
@OptIn(ExperimentalMaterial3Api::class)
internal class CaptureSheetPresentation {
 var settled:SheetValue? by mutableStateOf(null);private set
 fun record(current:SheetValue,target:SheetValue,animating:Boolean){
  if(!animating&&current==target)settled=current
 }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RippleCaptureScreen(screenshot:Bitmap?,onClose:()->Unit,searchModeOverride:Boolean?=null,copyTextManager:CopyTextOverlayManager?=null,onCopyText:()->Unit={},onExitCopyMode:()->Unit={},homeLumoTarget:String?=null,
 assistantUrl:String?=null,assistantControls:(@Composable ()->Unit)?=null,onAssistantCrop:((Bitmap)->Boolean)?=null,onAssistantCropCancel:(()->Unit)?=null,onAssistantSubmit:((String)->Boolean)?=null,assistantSearchNavigation:AssistantSearchNavigation?=null,onAssistantSelectScreen:(()->Unit)?=null,assistantMicrophone:(@Composable ()->Unit)?=null,captureAlreadyVisible:Boolean=false,assistantHeader:(@Composable ()->Unit)?=null,assistantSubmissionEnabled:Boolean=true,initialText:String?=null,initialTextEngine:String?=null,initialTextContext:String?=null,
 assistantGhost:Boolean?=null,onAssistantGhostChange:((Boolean)->Unit)?=null,captureEffectStartUptime:Long=0L,onCaptureGhostChange:((Boolean)->Unit)?=null,assistantComposerHeader:(@Composable (@Composable ()->Unit)->Unit)?=null,onAssistantNewChat:(()->Unit)?=null,onCaptureFreshChat:((Bitmap?,Boolean)->Boolean)?=null,privateTextHandoff:Boolean=false) {
 val context=LocalContext.current
 val freshChat=remember(screenshot,initialText){mutableStateOf<FreshScreenChatLaunch?>(null)}
 val composerKeyboard=remember(screenshot,initialText){CaptureComposerKeyboardPresentation()}
 val presentationLifecycle=LocalLifecycleOwner.current.lifecycle
 DisposableEffect(presentationLifecycle,composerKeyboard){
  val observer=LifecycleEventObserver{_,event->if(event==Lifecycle.Event.ON_PAUSE)composerKeyboard.clear()}
  presentationLifecycle.addObserver(observer)
  onDispose{presentationLifecycle.removeObserver(observer);composerKeyboard.clear()}
 }
 LaunchedEffect(composerKeyboard.request){
  val request=composerKeyboard.request?:return@LaunchedEffect
  delay(1500);composerKeyboard.consume(request.token)
 }
 val passiveCaptureAllowed=remember(screenshot,initialText){mutableStateOf(!com.plasticbuild.ripple.data.BitmapRepository.passivePreparationSuppressed(screenshot))}
 DisposableEffect(freshChat){onDispose{freshChat.value?.url?.let(LumoSupport::closeSearchConversation)}}
 var captureGhost by remember(screenshot,initialText){mutableStateOf(com.plasticbuild.ripple.data.BitmapRepository.captureGhost(screenshot)?:GhostPreferences.keepOn(context))}
 val attachedGhost=homeLumoTarget?.let{LumoSupport.conversation(it)?.ghost}
 // A private text result opened over Translate has no bitmap owner. It
 // must never replay the same selection into a public chat on recomposition.
 val ghost=privateTextHandoff || (assistantGhost?:attachedGhost?:captureGhost)
 val changeGhost:((Boolean)->Unit)?=when {
  privateTextHandoff->null
  assistantUrl!=null->onAssistantGhostChange
  homeLumoTarget!=null->null
  else->{ enabled->
   if(enabled)com.plasticbuild.ripple.data.BitmapRepository.makePrivate(screenshot)
   onCaptureGhostChange?.invoke(enabled)
   captureGhost=enabled
  }
 }
 val effectStart=remember(screenshot,captureEffectStartUptime){if(captureEffectStartUptime>0)captureEffectStartUptime else android.os.SystemClock.uptimeMillis()}
 val effectSession=remember(effectStart){CaptureEffectSession(effectStart)}
 // Keep one clock outside the privacy-owned content key. Toggling Ghost or
 // replacing its chat/browser owners must never replay the entrance wave.
 val effectFrame=rememberCaptureEffectFrame(effectSession,screenshot!=null||assistantUrl!=null,assistantUrl!=null)
 // Only a settled sheet position survives a privacy/provider replacement. A new
 // frozen capture or invocation still gets its ordinary first-open entrance.
 val sheetPresentation=remember(screenshot,searchModeOverride,homeLumoTarget,initialText,assistantUrl!=null,effectStart){CaptureSheetPresentation()}
 // Privacy changes retire every old result, browser and in-flight owner before
 // the replacement composer can prepare a request under the new policy.
 val modelReadiness=if(SearchEngine.LocalAI in CaptureGhostPolicy.allowedEngines(SearchEngine.ordered(context),ghost))
  rememberCaptureModelReadinessPresentation()else null
 CompositionLocalProvider(LocalCaptureEffectFrame provides effectFrame,LocalCaptureModelReadiness provides modelReadiness){
  key(screenshot,searchModeOverride,homeLumoTarget,initialText,assistantUrl,ghost){CaptureScreen(screenshot,onClose,copyTextManager,onCopyText,onExitCopyMode,searchModeOverride,homeLumoTarget,assistantUrl,assistantControls,onAssistantCrop,onAssistantCropCancel,onAssistantSubmit,assistantSearchNavigation,onAssistantSelectScreen,assistantMicrophone,captureAlreadyVisible,assistantHeader,assistantSubmissionEnabled,initialText,initialTextEngine,initialTextContext,ghost,changeGhost,effectStart,sheetPresentation,assistantComposerHeader,onAssistantNewChat,freshChat.value,passiveCaptureAllowed.value,composerKeyboard, onFreshChatCreated={launch->
   if(assistantUrl!=null||homeLumoTarget!=null||captureGhost!=launch.sourceGhost)false
   else if(launch.reprocessSelection){
    // This explicit toolbar reset keeps the same selection/privacy owner. Do not
    // invoke the blank-chat callback which deliberately retires screen processing.
    if(launch.ghost!=captureGhost)false else {freshChat.value=launch;true}
   }else if(onCaptureFreshChat?.invoke(screenshot,launch.ghost)==false)false else {
    // New chat resets its privacy preference, not processing permission for the
    // frozen screen. The parent uses a dormant owner; never call changeGhost here.
    passiveCaptureAllowed.value=false
    com.plasticbuild.ripple.data.BitmapRepository.suppressPassivePreparation(screenshot)
    com.plasticbuild.ripple.data.BitmapRepository.setGhost(screenshot,launch.ghost)
    copyTextManager?.release()
    captureGhost=launch.ghost
    freshChat.value=launch
    true
   }
  },onPrivacyChatCreated={launch,restoreKeyboard->
   if(assistantUrl!=null||homeLumoTarget!=null||captureGhost!=launch.sourceGhost||
    presentationLifecycle.currentState!=Lifecycle.State.RESUMED)false else {
    // Suppress processing BEFORE the parent's privacy-owned manager is rebuilt.
    // A blank successor never replays selected text or the old frozen crop.
    passiveCaptureAllowed.value=false
    com.plasticbuild.ripple.data.BitmapRepository.suppressPassivePreparation(screenshot)
    if(launch.ghost)com.plasticbuild.ripple.data.BitmapRepository.makePrivate(screenshot)
    onCaptureGhostChange?.invoke(launch.ghost)
    com.plasticbuild.ripple.data.BitmapRepository.setGhost(screenshot,launch.ghost)
    copyTextManager?.release()
    if(restoreKeyboard)composerKeyboard.arm(launch.url,launch.ghost)else composerKeyboard.clear()
    captureGhost=launch.ghost
    freshChat.value=launch
    true
   }
  },onFreshChatAdopted={url->if(freshChat.value?.url==url)freshChat.value=null})}
 }
}

// Each pane has a non-inline Compose boundary outside the visited-engine loop.
// Keep the keyed capture/session ownership and live callback closures at the call site.
@Composable
private fun CaptureEngineResult(engine:SearchEngine,url:String,
 nativePane:@Composable ()->Unit,
 googlePane:@Composable ()->Unit,webPane:@Composable ()->Unit){
 // A retired or saving native owner must never fall through to a website.
 if(engine.isNativeTextChat||LumoSupport.conversation(url)!=null)nativePane()
 else if(engine==SearchEngine.Google)googlePane()
 else webPane()
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun CaptureScreen(screenshot:Bitmap?,onClose:()->Unit,copyManager:CopyTextOverlayManager?,onCopyText:()->Unit,onExitCopyMode:()->Unit,searchModeOverride:Boolean?,homeLumoTarget:String?,assistantUrl:String?,assistantControls:(@Composable ()->Unit)?,onAssistantCrop:((Bitmap)->Boolean)?,onAssistantCropCancel:(()->Unit)?,onAssistantSubmit:((String)->Boolean)?,assistantSearchNavigation:AssistantSearchNavigation?,onAssistantSelectScreen:(()->Unit)?,assistantMicrophone:(@Composable ()->Unit)?,captureAlreadyVisible:Boolean,assistantHeader:(@Composable ()->Unit)?,assistantSubmissionEnabled:Boolean,initialText:String?,initialTextEngine:String?,initialTextContext:String?,ghost:Boolean,onGhostChange:((Boolean)->Unit)?,effectStart:Long,sheetPresentation:CaptureSheetPresentation,assistantComposerHeader:(@Composable (@Composable ()->Unit)->Unit)?,onAssistantNewChat:(()->Unit)?,freshChat:FreshScreenChatLaunch?,passiveCaptureAllowed:Boolean,composerKeyboard:CaptureComposerKeyboardPresentation,onFreshChatCreated:(FreshScreenChatLaunch)->Boolean,onPrivacyChatCreated:(FreshScreenChatLaunch,Boolean)->Boolean,onFreshChatAdopted:(String)->Unit){
 val context=LocalContext.current
 val studioCapture=assistantUrl==null&&LocalInterfaceTheme.current==ThemeStyle.STUDIO
 val toolbarPosition=remember(screenshot){CaptureToolbarPosition.forCapture(screenshot)}
 val headerPosition=remember(screenshot){CaptureToolbarPosition.forHeader(screenshot)}
 val passiveCaptureReady by rememberUpdatedState(passiveCaptureAllowed&&!com.plasticbuild.ripple.data.BitmapRepository.passivePreparationSuppressed(screenshot))
 val focus=LocalFocusManager.current
 val keyboard=LocalSoftwareKeyboardController.current
 val configuration=LocalConfiguration.current
 val scope=rememberCoroutineScope()
 // Capture controls must be available on the first frame, including cold launches.
 val entrance=remember{Animatable(1f)}
 var menuOpen by remember{mutableStateOf(false)}
 var locusOpen by remember(screenshot){mutableStateOf(false)}
 var locusAssistantOwner by remember(screenshot){mutableStateOf<WeakReference<LumoConversation>?>(null)}
 val processor=copyManager?.processing
 val processing=processor?.state?.collectAsState()?.value ?: ProcessingState()
 val routingRevision by ChatRoutingSettings.revision.collectAsState()
 val manualOnline=remember(routingRevision){ChatRoutingSettings.localOnly(context)}
 val onlineConsent=remember{ScreenSearchConsent()}
 val photoConsent=remember{ScreenPhotoConsent()}
 val descriptionRoutes=remember{mutableStateMapOf<SearchEngine,Pair<Int,String>>()}
 val preparedTextRoutes=remember{mutableStateMapOf<SearchEngine,String>()}
 var textSession by remember{mutableStateOf<SelectedTextSearchSession?>(null)}
 var nativeTextGoogleSent by remember{mutableStateOf(false)}
 val lifecycle=LocalLifecycleOwner.current.lifecycle
 val lifecycleState by lifecycle.currentStateFlow.collectAsState()
 val preparationOwner=remember(lifecycle){CapturePreparationOwner(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))}
 val animations=LocalInterfaceAnimations.current
 val windowFocused=androidx.compose.ui.platform.LocalWindowInfo.current.isWindowFocused
 LaunchedEffect(animations,lifecycleState,windowFocused){
  if(entrance.value>=1f)return@LaunchedEffect
  if(!InterfaceAnimations.enabled(context))entrance.snapTo(1f)
  else if(lifecycleState.isAtLeast(Lifecycle.State.RESUMED)&&windowFocused){
   if(animations)entrance.animateTo(1f,tween(durationMillis=280,easing=FastOutSlowInEasing)) else entrance.snapTo(1f)
  }
 }
 val effectiveLensOnly=searchModeOverride ?: com.plasticbuild.ripple.utils.UIPreferences(context).isUseGoogleLensOnly()
 val assistantProvider=assistantUrl?.let{LumoSupport.conversation(it)?.provider}
 val assistantEngine=assistantProvider?.let(CaptureProviderRoutes::engine)?:SearchEngine.Lumo
 val backgroundOptions=remember{LumoBackgroundSettings.options(context)}
 val backgroundRecords by ProviderRegistry.records.collectAsStateWithLifecycle()
 val customBrowserRecords by CustomBrowserEngines.records.collectAsStateWithLifecycle()
 val customBrowserConfigurations=remember{mutableMapOf<String,String>()}
 var lastCustomBrowser by remember{mutableStateOf<SearchEngine.CustomBrowser?>(null)}
 LaunchedEffect(Unit){CustomBrowserEngines.initialize(context)}
 val engineOrderPreferences=remember(context){context.getSharedPreferences("ui_prefs",0)}
 var engineOrderRevision by remember{mutableIntStateOf(0)}
 var providerRoutesLoaded by remember{mutableStateOf(false)}
 var providerRoutesSettled by remember{mutableStateOf(false)}
 LaunchedEffect(Unit){
  try{ProviderRegistry.refresh(context);providerRoutesLoaded=true;providerRoutesSettled=true}
  catch(cancelled:CancellationException){throw cancelled}
  catch(_:Exception){providerRoutesSettled=true;Toast.makeText(context,"Custom connections could not be loaded. Your saved chats are kept.",Toast.LENGTH_LONG).show()}
 }
 val backgroundProvider=remember(backgroundOptions.providerId){ChatProvider.fromKey(backgroundOptions.providerId)}
 val backgroundEngine=CaptureProviderRoutes.engine(backgroundProvider)
 val engines=remember(assistantUrl,assistantEngine,ghost,backgroundOptions,backgroundEngine,backgroundRecords,customBrowserRecords,engineOrderRevision,providerRoutesLoaded){CaptureGhostPolicy.allowedEngines(SearchEngine.ordered(context).let{
  if(assistantUrl!=null&&assistantEngine !in it)listOf(assistantEngine)+it
  else if(!ghost&&backgroundOptions.enabled&&backgroundEngine !in it)it+backgroundEngine else it},ghost)}
 var handledAssistantSearch by androidx.compose.runtime.saveable.rememberSaveable{mutableStateOf<String?>(null)}
 val initialFreshChat=remember{freshChat?.takeIf{it.ghost==ghost&&LumoSupport.conversation(it.url)?.provider==it.provider}}
 var selectedEngine by remember{mutableStateOf(initialFreshChat?.engine?:if(assistantUrl!=null)assistantEngine else engines.first())}
 val initialEngineOrder=remember{
  (engineOrderPreferences.getString("search_engine_order","").orEmpty().split(",").map{EngineSupport.displayName(it.trim())}
   .filter{it.isNotBlank()}+engines.map{it.name}).distinct()
 }
 var initialEngineState by remember{mutableStateOf(if(assistantUrl==null&&homeLumoTarget==null&&initialFreshChat==null&&
  initialTextEngine==null&&!ghost&&EngineSupport.preferredDefaultNeedsProviderRecords(context))
   CaptureInitialEngineSelection.State.WAITING else CaptureInitialEngineSelection.State.READY)}
 DisposableEffect(engineOrderPreferences){
  val listener=android.content.SharedPreferences.OnSharedPreferenceChangeListener{_,key->
   if(key==null||key=="search_engine_order"){
    // Editing the default applies to a new capture, never the current chat.
    // Keep this capture's original desired order while its metadata loads.
    // A future-default edit must not release a temporary destination.
    engineOrderRevision++
   }
  }
  engineOrderPreferences.registerOnSharedPreferenceChangeListener(listener)
  onDispose{engineOrderPreferences.unregisterOnSharedPreferenceChangeListener(listener)}
 }
 // Seed only the newly supplied assistant or fresh privacy owner. Waiting for its launch
 // effect would leave an already-expanded replacement blank for one frame.
 val urls=remember{mutableStateMapOf<SearchEngine,String>().apply{assistantUrl?.let{put(assistantEngine,it)};initialFreshChat?.let{put(it.engine,it.url)}}}
 val ownedNativeUrls=remember{mutableSetOf<String>()}
 val onlinePreloads=remember{mutableStateMapOf<SearchEngine,String>()}
 var protectedNativeUrl by remember { mutableStateOf<String?>(null) }
 val onlinePreloadAttempts=remember{mutableSetOf<Triple<Int,SearchEngine,SearchPreloadMode>>()}
 SideEffect{urls.values.filter{LumoSupport.conversation(it)!=null}.forEach(ownedNativeUrls::add)}
 val visited=remember{mutableStateListOf<SearchEngine>().apply{if(assistantUrl!=null)add(assistantEngine);initialFreshChat?.engine?.let{if(it !in this)add(it)}}}
 val browsers=remember{mutableMapOf<SearchEngine,WebView>()}
 val googleBrowserOwners=remember{java.util.IdentityHashMap<WebView,Pair<GoogleQuerySession,String>>()}
 val directUploads=remember{mutableStateMapOf<SearchEngine,DirectImageUpload>()}
 var preparingDirect by remember{mutableStateOf<SearchEngine?>(null)}
 var directRevision by remember{mutableIntStateOf(-1)}
 var directJob by remember{mutableStateOf<Job?>(null)}
 var directGeneration by remember{mutableIntStateOf(0)}
 val restoredSheetValue=remember{sheetPresentation.settled}
 val sheet=rememberBottomSheetScaffoldState(bottomSheetState=rememberStandardBottomSheetState(initialValue=restoredSheetValue?:SheetValue.Hidden,skipHiddenState=false))
 LaunchedEffect(sheet.bottomSheetState,sheetPresentation){
  snapshotFlow{Triple(sheet.bottomSheetState.currentValue,sheet.bottomSheetState.targetValue,sheet.bottomSheetState.isAnimationRunning)}
   .collect{(current,target,animating)->sheetPresentation.record(current,target,animating)}
 }
 val resultsExpanded=sheet.bottomSheetState.currentValue==SheetValue.Expanded && sheet.bottomSheetState.targetValue==SheetValue.Expanded
 var selectedBitmap by remember{mutableStateOf<Bitmap?>(null)}
 var selection by remember{mutableStateOf(com.plasticbuild.ripple.data.BitmapRepository.captureRegion(screenshot)?.rectangle())}
 var imageSearchActive by remember{mutableStateOf(false)}
 var uploading by remember{mutableStateOf(false)}
 var uploadError by remember{mutableStateOf<String?>(null)}
 var retirementError by remember{mutableStateOf<String?>(null)}
 var retiringChats by remember{mutableStateOf(false)}
 var uploadAttempt by remember{mutableIntStateOf(0)}
 var imageRevision by remember{mutableIntStateOf(0)}
 var googleQuery by remember{mutableStateOf(GoogleQuerySession())}
 val googleRequestPolicy=remember{GoogleRequestPolicy.shared()}
 var googleAiState by remember{mutableStateOf(GoogleAiSearchState(googleRequestPolicy))}
 var googleQueryOpen by remember{mutableStateOf(true)}
 fun replaceGoogleQuery(nextOwner:GoogleAiSearchState?=null){googleQuery.close();googleAiState.reset();googleAiState=nextOwner?:GoogleAiSearchState(googleRequestPolicy);googleQuery=GoogleQuerySession();googleQueryOpen=true}
 fun closeGoogleQuery(){replaceGoogleQuery();googleQueryOpen=false}
 var preparedImageRevision by remember{mutableIntStateOf(-1)}
 val retiredSearchOwners=remember{mutableListOf<RetiredLocalSearch>()}
 var localPreloadAttempt by remember{mutableIntStateOf(-1)}
 var localPreloadUrl by remember{mutableStateOf<String?>(null)}
 val preloadRevision by SearchPreloadSettings.revision.collectAsState()
 val preloadEnabled=remember(preloadRevision){SearchPreloadSettings.enabled(context)}
 val preloadMode=remember(preloadRevision){SearchPreloadSettings.mode(context)}
 val firstPreloadEngine=SearchPreloadSettings.firstEnabledEngine(context)
 val localStopped by LocalVisionRuntime.paused.collectAsState()
 val typing=WindowInsets.ime.getBottom(LocalDensity.current)>0
 var copyMode by remember{mutableStateOf(false)}
 var reopenResultsAfterCopy by remember{mutableStateOf(false)}
 var qrMode by remember{mutableStateOf(false)}
 var smartMode by remember{mutableStateOf(false)}
 var textTool by remember{mutableStateOf<CaptureToolRequest?>(null)}
 var selectingTextTool by remember{mutableStateOf<CaptureAction?>(null)}
 var actionSettingsOpen by remember{mutableStateOf(false)}
 val actionPreferences=remember(context){context.getSharedPreferences("circle_custom",0)}
 fun readActions()=CaptureToolPreferences.read(context)
 var actionState by remember(actionPreferences){mutableStateOf(readActions())}
 var mediaPolicyRevision by remember(actionPreferences){mutableLongStateOf(0L)}
 val actionConfiguration=actionState.configuration
 val toolbar=actionState.toolbar
 DisposableEffect(actionPreferences){
  val listener=android.content.SharedPreferences.OnSharedPreferenceChangeListener{_,key->
   if(key==null||key in OnlineMediaSettings.keys)mediaPolicyRevision++
   if(key==null||key in CaptureToolPreferences.observedKeys){
    actionState=readActions()
    if(!actionState.manualControlsEnabled)actionSettingsOpen=false
   }
  }
  actionPreferences.registerOnSharedPreferenceChangeListener(listener)
  onDispose{actionPreferences.unregisterOnSharedPreferenceChangeListener(listener)}
 }
 var smartBusy by remember{mutableStateOf(false)}
 var smartError by remember{mutableStateOf<String?>(null)}
 var smartRevision by remember{mutableIntStateOf(0)}
 var entities by remember{mutableStateOf<List<SmartHit>>(emptyList())}
 var qrResults by remember{mutableStateOf<List<QrResultWithBounds>>(emptyList())}
 val accent=Color(ThemeSupport.accent(context))
 val text=Color(ThemeSupport.text(context))
 val barWidth=remember(configuration){OverlayBar.frameWidth(context).dp}
 var searchJob by remember{mutableStateOf<Job?>(null)}
 var backgroundLumoUrl by remember{mutableStateOf<String?>(null)}
 suspend fun captureText() = copyManager?.recognizedText() ?: TesseractEngine.extractText(context,screenshot!!)
 fun cancelSmartScan(paused:Boolean=false){
  val interrupted=smartBusy && searchJob!=null
  smartRevision++;searchJob?.cancel();searchJob=null;smartBusy=false
  if(paused&&interrupted)smartError="SmartScan paused. Tap Retry to continue."
 }
 fun hideLocalScans(){cancelSmartScan();smartMode=false;qrMode=false;textTool=null;selectingTextTool=null}
 fun startSmartScan(){
  if(screenshot==null)return
  hideLocalScans();smartMode=true;smartError=null
  if(!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)){smartError="SmartScan paused. Tap Retry to continue.";return}
  val revision=smartRevision
  smartBusy=true
  searchJob=scope.launch{
   try{
    val recognized=captureText();ensureActive()
    val foundEntities=SmartScan.read(recognized)
    // QR pixels need their own buffer; avoid overlapping that allocation with active OCR.
    val foundQr=withContext(Dispatchers.Default){
     val owner=currentCoroutineContext()
     QrScanner.scanBitmapAll(screenshot){owner.ensureActive()}
    }
    ensureActive()
    if(revision==smartRevision&&smartMode&&lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)){
     entities=foundEntities;qrResults=foundQr
    }
   }catch(cancelled:CancellationException){
    // Shared OCR can be paused by its separate capture owner. An interrupted waiter is not an empty scan.
    if(revision==smartRevision&&smartMode)smartError="SmartScan paused. Tap Retry to continue."
    throw cancelled
   }
   catch(_:Exception){if(revision==smartRevision)smartError="Smart Scan couldn't finish. Tap Retry."}
   catch(_:OutOfMemoryError){if(revision==smartRevision)smartError="Not enough memory for this scan. Close Ripple and try again."}
   finally{if(revision==smartRevision){smartBusy=false;searchJob=null}}
  }
 }
 var attachToLumo by remember{mutableStateOf(homeLumoTarget)}
 val assistantChromeHidden=assistantUrl!=null&&attachToLumo==null
 var sharing by remember{mutableStateOf(false)}
 var savingCapture by remember{mutableStateOf(false)}
 var linkedDestination by remember{mutableStateOf<Pair<String,String?>?>(null)}
 val linkedUrl=linkedDestination?.first
 var linkedBrowser by remember{mutableStateOf<WebView?>(null)}
 var freshChatOwner by remember{mutableStateOf<String?>(null)}
 var pendingAgentSwitch by remember{mutableStateOf<CaptureAgentSwitch?>(null)}
 var agentSwitchBusy by remember{mutableStateOf(false)}
 fun releaseAgentChoice(request:CaptureAgentSwitch,resume:Boolean){
  request.nativeHold?.let{it.owner.releaseAgentSwitch(it,resume)}
  request.googleHold?.let{it.owner.releaseSwitch(it,resume)}
 }
 fun dismissAgentChoice(resume:Boolean){pendingAgentSwitch?.let{releaseAgentChoice(it,resume)};pendingAgentSwitch=null}
 fun blockedAgentChoice(request:CaptureAgentSwitch):String?=
  request.nativeHold?.let{it.owner.agentSwitchBlocked(it)}?:request.googleHold?.let{it.owner.switchBlockedReason(it)}
 fun photoMode(engine:SearchEngine)=photoConsent.resolve(engine.name,imageRevision,mediaPolicyRevision,
  OnlineMediaSettings.mode(context),OnlineMediaSettings.askEveryTime(context))
 fun pixelSharingAllowed(engine:SearchEngine)=photoMode(engine)==OnlineMediaMode.ERASE_METADATA&&
  (engine !is SearchEngine.CustomBrowser||OnlineMediaSettings.mode(context)==OnlineMediaMode.ERASE_METADATA)
 fun descriptionRouteCurrent(engine:SearchEngine)=photoMode(engine)==OnlineMediaMode.LOCAL_DESCRIPTION&&
  descriptionRoutes[engine]?.let{it.first==imageRevision&&it.second==urls[engine]}==true
 fun passivePhotoSharingAllowed()=OnlineMediaSettings.mode(context)==OnlineMediaMode.ERASE_METADATA&&
  !OnlineMediaSettings.askEveryTime(context)
 fun permitsGoogleLocalPreparation():Boolean=googleAiState.providerMayRequest()&&
  googleAiState.error!=GoogleWebsitePageFailure.VERIFICATION.message&&GoogleSearchPreparationPolicy.allowsBackground(GoogleSearchPreparationPolicy.State(
  enabled=SearchPreloadSettings.enabled(context),localOnly=ChatRoutingSettings.localOnly(context),ghost=ghost,
  passiveAllowed=passiveCaptureReady&&CaptureGhostPolicy.permitsPassivePreparation(ghost,screenshot)&&
   (!imageSearchActive||SearchPreloadSettings.mode(context)==SearchPreloadMode.LOCAL||passivePhotoSharingAllowed())&&
   (screenshot==null||com.plasticbuild.ripple.data.BitmapRepository.captureIsPublic(screenshot))&&textSession?.ghost!=true,
  resumed=lifecycle.currentState==Lifecycle.State.RESUMED,expanded=resultsExpanded,typing=typing,linkedPage=linkedUrl!=null,
  settling=uploading||preparingDirect!=null||uploadError!=null||retiringChats||agentSwitchBusy||pendingAgentSwitch!=null||freshChatOwner!=null,
  selectionCurrent=textSession!=null||imageSearchActive&&preparedImageRevision==imageRevision,
  googleEnabled=EngineSupport.enabled(context,SearchEngine.Google.name),
  consented=onlineConsent.permits(ChatRoutingSettings.localOnly(context),SearchEngine.Google.name,imageRevision)))
 fun permitsGooglePreparation():Boolean=SearchPreloadSettings.directBackground(context)&&permitsGoogleLocalPreparation()&&
  (!imageSearchActive||passivePhotoSharingAllowed())
 fun ownsGoogleBrowser(view:WebView):Boolean=googleQueryOpen&&browsers[SearchEngine.Google]===view&&
  googleBrowserOwners[view]?.let{(owner,token)->owner===googleQuery&&BrowserPrivacy.isSessionActive(token)}==true
 val googlePreparationAllowed=permitsGooglePreparation()
 val currentBrowserTimerPolicy by rememberUpdatedState<(SearchEngine,WebView)->Boolean>({engine,view->
  resultsExpanded&&linkedUrl==null&&lifecycle.currentState==Lifecycle.State.RESUMED&&
   GoogleSearchPreparationPolicy.mayUseView(selectedEngine==engine,engine==SearchEngine.Google,
    engine!=SearchEngine.Google||ownsGoogleBrowser(view),permitsGooglePreparation())})
 val captureSelectionEnabled=CaptureSelectionPolicy.canSelect(
  resultsHidden=sheet.bottomSheetState.currentValue==SheetValue.Hidden&&sheet.bottomSheetState.targetValue==SheetValue.Hidden,
  sheetAnimating=sheet.bottomSheetState.isAnimationRunning,sharing=sharing,menuOpen=menuOpen||textTool!=null||actionSettingsOpen||locusOpen,
  changingOwner=freshChatOwner!=null||agentSwitchBusy||pendingAgentSwitch!=null,copyMode=copyMode,smartMode=smartMode,qrMode=qrMode)
 var focusedComposerUrl by remember{mutableStateOf<String?>(null)}
 var privacyTransitionRevision by remember{mutableIntStateOf(0)}
 val currentTyping by rememberUpdatedState(typing)
 fun changeScreenGhost(enabled:Boolean){
  if(enabled==ghost||freshChatOwner!=null||agentSwitchBusy||pendingAgentSwitch!=null)return
  val engine=selectedEngine
  if(engine is SearchEngine.Custom){
   Toast.makeText(context,"Choose Local AI or Lumo before starting a Ghost screen chat. Your current chat and draft are kept.",Toast.LENGTH_LONG).show();return
  }
  if(engine==SearchEngine.Google&&googleAiState.canReplaceForSwitch()!=null){
   Toast.makeText(context,"Finish or review Google's accepted messages before changing Ghost mode. Your messages are kept.",Toast.LENGTH_LONG).show();return
  }
  val candidateUrl=urls[engine]
  val previous=candidateUrl?.let(LumoSupport::conversation)
  if(assistantUrl!=null||homeLumoTarget!=null||candidateUrl==null||
   previous==null&&engine!=SearchEngine.Google||!engine.isNativeTextChat&&engine!=SearchEngine.Google||linkedUrl!=null){
   composerKeyboard.clear();onGhostChange?.invoke(enabled);return
  }
  val url=requireNotNull(candidateUrl)
  val operationRevision=privacyTransitionRevision
  val selectionRevision=imageRevision
  val destination=CaptureGhostPolicy.destination(engine,engines,enabled)?:return
  val targetProvider=CaptureProviderRoutes.nativeProvider(destination.name)?:return
  val retainedGoogleDraft=googleAiState.draft
  fun current()=urls[engine]==url&&selectedEngine==engine&&(previous==null||previous.ghost==ghost)&&
   (engine!=SearchEngine.Google||googleAiState.draft==retainedGoogleDraft)&&
   privacyTransitionRevision==operationRevision&&imageRevision==selectionRevision&&
   lifecycle.currentState==Lifecycle.State.RESUMED&&freshChatOwner==url&&linkedDestination==null
  if(lifecycle.currentState!=Lifecycle.State.RESUMED)return
  val restoreKeyboard=focusedComposerUrl==url&&currentTyping
  freshChatOwner=url
  scope.launch{
   var unused:String?=null
   try{
    val next=if(previous!=null)LumoSupport.setSearchGhost(context,url,enabled,targetProvider,::current)
     else LumoSupport.prepareSearchDraft(context,targetProvider,ghost=enabled).also{next->
      requireNotNull(LumoSupport.conversation(next)).restore(emptyList(),retainedGoogleDraft)
     }
    unused=next
    ensureActive()
    val successor=LumoSupport.conversation(next)
    if(current()&&successor!=null&&successor.provider==targetProvider&&successor.ghost==enabled&&
     onPrivacyChatCreated(FreshScreenChatLaunch(url,next,destination,targetProvider,ghost,enabled),
      restoreKeyboard&&focusedComposerUrl==url&&currentTyping))unused=null
   }catch(cancelled:CancellationException){composerKeyboard.clear();throw cancelled}
   catch(_:Exception){
    composerKeyboard.clear()
    if(current())Toast.makeText(context,"Ghost mode could not change. Your current chat is kept. Finish pending edits or attachments and try again.",Toast.LENGTH_LONG).show()
   }finally{unused?.let(LumoSupport::closeSearchConversation);if(freshChatOwner==url)freshChatOwner=null}
  }
 }
 fun startFreshScreenChat(engine:SearchEngine,url:String){
  val previous=LumoSupport.conversation(url)?:return
  val originalText=textSession
  val originalImage=selectedBitmap?.takeIf{imageSearchActive&&preparedImageRevision==imageRevision&&!it.isRecycled}
  val originalRevision=imageRevision
  fun selectionCurrent()=textSession===originalText&&imageRevision==originalRevision&&
   (if(originalText!=null)originalText.ghost==ghost else originalImage!=null&&selectedBitmap===originalImage&&
    imageSearchActive&&preparedImageRevision==originalRevision&&!originalImage.isRecycled&&
    (ghost||com.plasticbuild.ripple.data.BitmapRepository.captureIsPublic(screenshot)))
  fun current()=assistantUrl==null&&homeLumoTarget==null&&urls[engine]==url&&selectedEngine==engine&&
   lifecycle.currentState==Lifecycle.State.RESUMED&&previous.ghost==ghost&&freshChatOwner==url&&selectionCurrent()
  if(freshChatOwner!=null||assistantUrl!=null||homeLumoTarget!=null||urls[engine]!=url||selectedEngine!=engine||
   lifecycle.currentState!=Lifecycle.State.RESUMED)return
  if(!selectionCurrent()){
   Toast.makeText(context,"The original screen selection is unavailable. Your chat and draft are kept.",Toast.LENGTH_LONG).show();return
  }
  freshChatOwner=url;focus.clearFocus();keyboard?.hide()
  scope.launch{
   var unused:String?=null
   try{
    val next=LumoSupport.startFreshCaptureSearch(context,url,previous.provider,text=originalText?.text,
     bitmap=originalImage.takeIf{originalText==null},quietContext=originalText?.surroundingContext(),stillCurrent=::current);unused=next
    ensureActive()
    val successor=LumoSupport.conversation(next)
    if(current()&&successor!=null&&successor.provider==previous.provider){
     // Update the selection cache before Compose can mount/start the fresh owner.
     originalText?.replacePreparedChat(engine.name,url,next,retainedDraft=successor.draft)
     if(onFreshChatCreated(FreshScreenChatLaunch(url,next,engine,previous.provider,ghost,successor.ghost,reprocessSelection=true)))unused=null
    }
   }catch(cancelled:CancellationException){throw cancelled}
   catch(failure:Exception){if(current())Toast.makeText(context,failure.message?:"A new chat could not open. Your current chat is kept.",Toast.LENGTH_LONG).show()}
   finally{unused?.let(LumoSupport::closeSearchConversation);if(freshChatOwner==url)freshChatOwner=null}
  }
 }
 LaunchedEffect(freshChat){
  val launch=freshChat?:return@LaunchedEffect
  val owner=LumoSupport.conversation(launch.url)
  if(assistantUrl!=null||homeLumoTarget!=null||owner==null||owner.provider!=launch.provider||owner.ghost!=ghost||launch.ghost!=ghost){
   LumoSupport.closeSearchConversation(launch.url);onFreshChatAdopted(launch.url);return@LaunchedEffect
  }
  // A selected-text session must not later restore its retired conversation URL.
  textSession?.replacePreparedChat(launch.engine.name,launch.previousUrl,launch.url,
   retainedDraft=if(launch.reprocessSelection)owner.draft else "")
  preparedTextRoutes.remove(launch.engine)
  ownedNativeUrls.remove(launch.previousUrl);ownedNativeUrls.add(launch.url)
  initialEngineState=CaptureInitialEngineSelection.State.READY
  urls[launch.engine]=launch.url;protectedNativeUrl=launch.url;selectedEngine=launch.engine;linkedDestination=null
  if(!launch.reprocessSelection){imageSearchActive=false;selectedBitmap=null;selection=null;imageRevision++}
  onlineConsent.clear();photoConsent.clear();descriptionRoutes.clear()
  preparationOwner.cancelBackground()
  if(backgroundLumoUrl==launch.previousUrl){preparationOwner.cancelBackground();backgroundLumoUrl=null}
  if(localPreloadUrl==launch.previousUrl)localPreloadUrl=null
  if(launch.engine !in visited)visited.add(launch.engine)
  // Switching privacy recreates the owner, but the sheet already restored its prior position.
  // Only the explicit New chat action should open a hidden result sheet.
  if(launch.reprocessSelection)sheet.bottomSheetState.expand()
  onFreshChatAdopted(launch.url)
 }
 val screenTint=remember(accent){listOf(.50f,.85f,.20f,.65f,.50f).map{Color(ThemeSupport.mix(ThemeSupport.accent(context),android.graphics.Color.WHITE,it)).copy(alpha=.06f)}}
 fun returnToHomeChat(){context.startActivity(MainActivity.homeIntent(context));onClose()}
 val completedHomeTarget by HomeScreenSelection.completedTarget.collectAsStateWithLifecycle(minActiveState=androidx.lifecycle.Lifecycle.State.RESUMED)
 LaunchedEffect(completedHomeTarget,homeLumoTarget){
  if(homeLumoTarget!=null&&completedHomeTarget==homeLumoTarget&&HomeScreenSelection.consumeCompleted(homeLumoTarget))returnToHomeChat()
 }
 fun cancelAttachment(){if(homeLumoTarget!=null){HomeScreenSelection.cancelSelection(homeLumoTarget);returnToHomeChat()} else {if(assistantUrl!=null)onAssistantCropCancel?.invoke();attachToLumo=null;scope.launch{sheet.bottomSheetState.expand()}}}
 fun hideCopy(){
  if(!copyMode)return
  copyMode=false
  val reopen=reopenResultsAfterCopy
  reopenResultsAfterCopy=false
  copyManager?.dismiss()
  onExitCopyMode()
  if(reopen)scope.launch{sheet.bottomSheetState.expand()}
 }
 fun openCopyText(returnToResults:Boolean=false){
  val image=screenshot?:return
  if(copyMode)return
  hideLocalScans()
  copyManager?.setOcrOnlyMode()
  reopenResultsAfterCopy=returnToResults
  copyMode=true
  onCopyText()
  com.plasticbuild.ripple.data.BitmapRepository.acceptCopyText(image)
 }
 fun findOnScreenAllowed(expectedAssistant:LumoConversation?=null,acceptingResult:Boolean=false):Boolean{
  val recipient=assistantUrl?.let(LumoSupport::conversation)
  val recipientUrl=assistantUrl?.takeIf{recipient!=null&&(expectedAssistant==null||recipient===expectedAssistant)}
  val resultsHidden=sheet.bottomSheetState.currentValue==SheetValue.Hidden&&sheet.bottomSheetState.targetValue==SheetValue.Hidden
  // Opening closes this menu plus Copy/Smart Scan/QR below. Other overlays stay blocking.
  val settled=CaptureSelectionPolicy.canSelect(resultsHidden=resultsHidden,
   sheetAnimating=sheet.bottomSheetState.isAnimationRunning,sharing=sharing,
   menuOpen=textTool!=null||actionSettingsOpen||(locusOpen&&!acceptingResult),
   changingOwner=freshChatOwner!=null||agentSwitchBusy||pendingAgentSwitch!=null,
   copyMode=acceptingResult&&copyMode,smartMode=acceptingResult&&smartMode,qrMode=acceptingResult&&qrMode)
  return CaptureSelectionPolicy.canFindOnScreen(hasImage=screenshot!=null,resultsHidden=resultsHidden,
   assistantUrl=assistantUrl,attachmentTarget=attachToLumo,recipientUrl=recipientUrl,
   hasCropCallback=onAssistantCrop!=null,submissionEnabled=assistantSubmissionEnabled,
   resumed=lifecycle.currentState==Lifecycle.State.RESUMED,imageAlive=screenshot?.isRecycled==false,
   recipientBusy=recipient?.busy!=false,settledSelection=settled)
 }
 fun closeFindOnScreen(){locusOpen=false;locusAssistantOwner=null}
 fun openFindOnScreen(){
  val recipient=assistantUrl?.let(LumoSupport::conversation)
  if(assistantUrl!=null&&recipient==null)return
  if(!findOnScreenAllowed(recipient))return
  menuOpen=false;hideLocalScans();if(copyMode)hideCopy()
  if(assistantUrl!=null&&!findOnScreenAllowed(recipient))return
  locusAssistantOwner=recipient?.let{WeakReference(it)};locusOpen=true
 }
 fun openTextTool(action:CaptureAction){
  val image=screenshot?:return
  hideLocalScans();if(copyMode)hideCopy()
  val area=selection?.let(::Rect)
  if(area!=null||action==CaptureAction.INSPECT_TEXT)textTool=CaptureToolRequest(action,area?:Rect(0,0,image.width,image.height))
  else {selectingTextTool=action;scope.launch{sheet.bottomSheetState.hide()}}
 }
 fun selectToolArea(rect:Rect){
  val image=screenshot?:return
  val action=selectingTextTool?:return
  if(rect.width()<2||rect.height()<2)return
  val region=CaptureSaveRegion.from(rect,image.width,image.height)
  // An intentional local selection qualifies its geometry for the existing save policy,
  // but never replaces an AI image owner, increments its revision or starts an upload.
  com.plasticbuild.ripple.data.BitmapRepository.selectCaptureRegion(image,region)
  textTool=CaptureToolRequest(action,region.rectangle());selectingTextTool=null
 }
 fun cancelDirectPreparation(paused:Boolean=false){
  // Only the pending selection loses its landing page. Completed direct tokens survive pause.
  val interrupted=paused&&preparingDirect==selectedEngine&&directRevision==imageRevision&&imageSearchActive
  directGeneration++;directJob?.cancel();directJob=null;preparingDirect=null;directRevision=-1
  if(interrupted){uploading=false;uploadError="Image preparation paused. Tap Retry to continue."}
 }
 fun uploadDirectly(engine:SearchEngine){
  if(!CaptureGhostPolicy.permitsExternalContent(ghost)||!pixelSharingAllowed(engine))return
  if(!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))return
  val image=selectedBitmap?:return
  if(!imageSearchActive||engine.isNativeChat||preparingDirect!=null||image.isRecycled||
   !EngineSupport.enabled(context,engine.name)||DirectUploadPolicy.landingUrl(engine.name)==null)return
  val revision=imageRevision
  val generation=++directGeneration
  val mediaOwner=mediaPolicyRevision
  fun currentDirectRequest()=directGeneration==generation&&imageSearchActive&&imageRevision==revision&&selectedEngine==engine&&
   mediaPolicyRevision==mediaOwner&&pixelSharingAllowed(engine)
  preparingDirect=engine;directRevision=revision;uploadError=null
  directJob=scope.launch{
   var pending:DirectImageUpload?=null
   try{
    val prepared=DirectImageUpload.prepare(context,image,engine.name,revision);pending=prepared
    ensureActive()
    if(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)&&currentDirectRequest()&&
     onlineConsent.permits(ChatRoutingSettings.localOnly(context),engine.name,revision)){
     directUploads.remove(engine)?.close();directUploads[engine]=prepared
     urls[engine]=prepared.landingUrl;pending=null;selectedEngine=engine;linkedDestination=null
     if(engine !in visited)visited.add(engine)
     sheet.bottomSheetState.expand()
    }
   }catch(cancelled:CancellationException){throw cancelled}
   catch(_:Exception){if(currentDirectRequest()){uploadError="The selected area couldn't be prepared. Select it again and retry.";Toast.makeText(context,uploadError,Toast.LENGTH_LONG).show()}}
   catch(_:OutOfMemoryError){if(currentDirectRequest()){uploadError="Not enough memory. Select a smaller area.";Toast.makeText(context,uploadError,Toast.LENGTH_LONG).show()}}
   finally{pending?.close();if(directGeneration==generation){preparingDirect=null;directRevision=-1;directJob=null}}
  }
 }
 LaunchedEffect(providerRoutesSettled,providerRoutesLoaded,engines,initialEngineState){
  val activeUrl=urls[selectedEngine]
  val active=activeUrl?.let(LumoSupport::conversation)
  val unpromotedBackground=activeUrl!=null&&(activeUrl==backgroundLumoUrl||activeUrl==localPreloadUrl||onlinePreloads.containsValue(activeUrl))
  val work=active?.hasScreenFollowupIntent()==true||active?.draft?.isNotBlank()==true||
   active?.stagedAttachments?.isNotEmpty()==true||(active?.submitted?:0)>0||
   selectedEngine==SearchEngine.Google&&(googleAiState.hasExplicitFollowupIntent||googleAiState.draft.isNotBlank())
  val choice=CaptureInitialEngineSelection.resolve(initialEngineState,providerRoutesSettled,providerRoutesLoaded,
   assistantUrl!=null||homeLumoTarget!=null||initialFreshChat!=null||freshChat!=null||initialTextEngine!=null||
    attachToLumo!=null||textSession!=null||freshChatOwner!=null||agentSwitchBusy||pendingAgentSwitch!=null||linkedDestination!=null,
   work,initialEngineOrder,engines.map{CaptureInitialEngineSelection.Candidate(it.name,EngineSupport.enabled(context,it.name))},
   unpromotedBackgroundOwner=unpromotedBackground)
  initialEngineState=choice.state
  choice.engineName?.let{name->engines.firstOrNull{it.name==name}?.let{selectedEngine=it}}
 }
 LaunchedEffect(selectedEngine){
  lastCustomBrowser?.takeIf{it!=selectedEngine}?.let{previous->
   if(preparingDirect==previous)cancelDirectPreparation()
   directUploads.remove(previous)?.close();browsers.remove(previous)?.stopLoading()
   urls.remove(previous);preparedTextRoutes.remove(previous);visited.remove(previous)
  }
  lastCustomBrowser=selectedEngine as? SearchEngine.CustomBrowser
 }
 // Edited/removed website settings never inherit an old crop or browser owner.
 LaunchedEffect(customBrowserRecords){
  val current=customBrowserRecords.filter{it.enabled}.associate{it.id to it.revision}
  val retired=(urls.keys+directUploads.keys+preparedTextRoutes.keys+browsers.keys+listOfNotNull(preparingDirect)).filterIsInstance<SearchEngine.CustomBrowser>()
   .filter{customBrowserConfigurations[it.engineId]!=current[it.engineId]}
  for(engine in retired){
   if(preparingDirect==engine)cancelDirectPreparation()
   directUploads.remove(engine)?.close()
   browsers.remove(engine)?.stopLoading()
   urls.remove(engine);preparedTextRoutes.remove(engine);visited.remove(engine)
  }
  if(selectedEngine in retired||selectedEngine is SearchEngine.CustomBrowser&&selectedEngine !in engines){
   selectedEngine=engines.firstOrNull{it !in retired&&it !is SearchEngine.CustomBrowser}?:SearchEngine.LocalAI
   linkedDestination=null;uploadError=null;uploadAttempt++
  }
  customBrowserConfigurations.clear();customBrowserConfigurations.putAll(current)
 }
 fun saveCapture(){
  val owner=screenshot?:return
  val image=selectedBitmap?:owner
  if(savingCapture||image.isRecycled)return
  savingCapture=true;menuOpen=false
  val pending=ScreenImageSave.saveCapture(context,image,owner)
  scope.launch{
   try{val result=pending.await();Toast.makeText(context,result.message(),Toast.LENGTH_LONG).show()}
   catch(cancelled:CancellationException){throw cancelled}
   catch(_:Exception){Toast.makeText(context,"The capture could not be saved. Check free space and try again.",Toast.LENGTH_LONG).show()}
   finally{savingCapture=false}
  }
 }
 fun shareCapture(){
  if(!CaptureGhostPolicy.permitsExternalContent(ghost)){Toast.makeText(context,"Original screen images stay on this device in Ghost mode.",Toast.LENGTH_SHORT).show();return}
  val image=selectedBitmap?:screenshot?:return
  if(sharing)return
  sharing=true
  scope.launch{
   try{
    val uri=ScreenImageShare.prepare(context,image)
    if(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))context.startActivity(ScreenImageShare.intent(uri))
   }catch(cancelled:CancellationException){throw cancelled}
   catch(error:Exception){Toast.makeText(context,error.message?:"The capture could not be shared.",Toast.LENGTH_LONG).show()}
   catch(_:OutOfMemoryError){Toast.makeText(context,"Not enough memory. Select a smaller area to share.",Toast.LENGTH_LONG).show()}
   finally{sharing=false}
  }
 }
 fun crop(rect:Rect){
  val image=screenshot?:return
  if(rect.width()<2||rect.height()<2)return
  hideLocalScans()
  try{
   val region=CaptureSaveRegion.from(rect,image.width,image.height)
   // Retain geometry only after both crop preparation and this route's admission
   // succeed. A rejected/failed Fullscreen must not widen the last accepted save area.
   com.plasticbuild.ripple.data.BitmapRepository.selectCaptureRegionAfterAcceptance(image,region){
    val crop=region.crop(image)
    val target=attachToLumo
    if(assistantUrl!=null&&(target==null||target==assistantUrl)){
    // The assistant owns an explicit local-first request. Never send a crop to
    // another provider upload or start a second Lumo request through ordinary search.
    val ownedCrop=if(crop===image)image.copy(Bitmap.Config.ARGB_8888,false)?:throw OutOfMemoryError("Could not copy selection") else crop
    if(onAssistantCrop?.invoke(ownedCrop)==true){
     attachToLumo=null;selection=rect;selectedEngine=assistantEngine
     urls[assistantEngine]=assistantUrl;scope.launch{sheet.bottomSheetState.expand()};true
    }else{ownedCrop.recycle();Toast.makeText(context,"Wait for the response to finish, then select the area again.",Toast.LENGTH_SHORT).show();false}
   }else if(target!=null&&target==homeLumoTarget){
    HomeScreenSelection.stageSelection(context,target,crop,ownsBitmap=crop!==image)
   }else if(target!=null){
    val conversation=LumoSupport.conversation(target)
    if(conversation!=null&&conversation.attachImage(crop)){
     val engine=CaptureProviderRoutes.engine(conversation.provider)
     attachToLumo=null;selection=rect;selectedEngine=engine;urls[engine]=target;scope.launch{sheet.bottomSheetState.expand()};true
    }else {
     if(crop!==image)crop.recycle()
     Toast.makeText(context,if(conversation==null)"This chat is no longer available. Start a new chat." else "Wait for the response to finish, then select the area again.",Toast.LENGTH_SHORT).show()
     if(conversation==null&&homeLumoTarget!=null)returnToHomeChat()
     false
    }
   }else{replaceGoogleQuery();textSession?.close();textSession=null;nativeTextGoogleSent=false;preparationOwner.cancelBackground();linkedDestination=null;selection=rect;selectedBitmap=crop;imageSearchActive=true;imageRevision++;onlineConsent.clear();photoConsent.clear();descriptionRoutes.clear();preparedTextRoutes.clear();uploadAttempt++;true}
   }
  }
  catch(_:OutOfMemoryError){Toast.makeText(context,"Not enough memory. Try a smaller selection.",Toast.LENGTH_LONG).show()}
  catch(_:IllegalArgumentException){Toast.makeText(context,"Select an area inside the captured screen.",Toast.LENGTH_LONG).show()}
 }
 fun forgetRetiredNativeRoutes(){
  urls.entries.filter{it.key.isNativeTextChat&&LumoSupport.conversation(it.value)==null}.map{it.key}.forEach{urls.remove(it)}
  onlinePreloads.entries.filter{LumoSupport.conversation(it.value)==null}.map{it.key}.forEach{onlinePreloads.remove(it)}
  ownedNativeUrls.removeAll{LumoSupport.conversation(it)==null}
 }
 fun prepareTextDestination(engine:SearchEngine,passive:Boolean=false){
  if(engine !in engines||initialEngineState!=CaptureInitialEngineSelection.State.READY)return
  // Duck starts in its selected foreground page. A fourth passive native owner
  // would evict a visible chat from the bounded three-conversation registry.
  if(passive&&(engine is SearchEngine.CustomBrowser||!CaptureProviderRoutes.permitsPassive(engine.name)||engine.isNativeTextChat&&selectedEngine==SearchEngine.DuckAi))return
  // A continued conversation replaces the prepared seed for this destination.
  // Re-selecting its menu item must not restore the seed over those follow-ups.
  if(engine.isNativeTextChat&&urls[engine]?.let{LumoSupport.conversation(it)}!=null)return
  val owner=textSession?:return
  fun adopt(url:String){
   if(textSession!==owner||engine !in engines||url==LumoSupport.PENDING_ARCHIVE_URL)return
   forgetRetiredNativeRoutes()
   if((!engine.isNativeTextChat&&(ChatRoutingSettings.localOnly(context)||passive&&selectedEngine!=engine&&!SearchPreloadSettings.directBackground(context)))||(engine==SearchEngine.Google&&nativeTextGoogleSent)){urls.remove(engine);preparedTextRoutes[engine]=url}
   else {preparedTextRoutes.remove(engine);urls[engine]=url}
   if(engine==selectedEngine&&engine.isNativeTextChat)protectedNativeUrl=url
  }
  if(engine.isNativeTextChat)scope.launch{
   fun current()=textSession===owner&&engine in engines&&lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)&&
    (passive&&SearchPreloadSettings.enabled(context)&&selectedEngine!=SearchEngine.DuckAi||!passive&&selectedEngine==engine)
   if(!passive){retirementError=null;retiringChats=true}
   try{ScreenChatPreparation.prepare(::current){owner.prepare(context,engine.name,protectingUrl=protectedNativeUrl,passive=passive)}?.let(::adopt)}
   catch(cancelled:CancellationException){throw cancelled}
   catch(failure:Exception){if(current())retirementError=failure.message?:"The previous screen chat could not be saved. Tap Retry."}
   finally{if(!passive&&current())retiringChats=false}
  }else owner.prepare(context,engine.name)?.let(::adopt)
 }
 fun activateEngine(engine:SearchEngine){
  if(engine !in engines)return
  initialEngineState=CaptureInitialEngineSelection.State.READY
  urls[selectedEngine]?.takeIf{LumoSupport.conversation(it)!=null}?.let{protectedNativeUrl=it}
  onlinePreloads[engine]?.let{LumoSupport.recordVisibleChat(context,it)}
  if(engine==SearchEngine.Google)googleQueryOpen=true
  hideLocalScans();linkedDestination=null;selectedEngine=engine
  urls[engine]?.takeIf{LumoSupport.conversation(it)!=null}?.let{protectedNativeUrl=it}
  if(textSession!=null)prepareTextDestination(engine)
  if(engine !in visited)visited.add(engine)
  if(!resultsExpanded)scope.launch{sheet.bottomSheetState.expand()}
 }
  fun resetGoogleDestination(nextOwner:GoogleAiSearchState?=null){
  replaceGoogleQuery(nextOwner);directUploads.remove(SearchEngine.Google)?.close();urls.remove(SearchEngine.Google);uploadAttempt++
  textSession?.let{session->
   val original=SearchSupport.textUrl(SearchEngine.Google.name,session.text)
   session.replacePreparedGoogle(original)
   if(manualOnline)preparedTextRoutes[SearchEngine.Google]=original else urls[SearchEngine.Google]=original
  }
 }
  fun publicSelectionAvailable():Boolean=!ghost&&passiveCaptureReady&&(
   textSession?.ghost==false||imageSearchActive&&selectedBitmap!=null&&preparedImageRevision==imageRevision&&
    com.plasticbuild.ripple.data.BitmapRepository.captureIsPublic(screenshot))
 fun startFreshGoogleChat(url:String){
  if(freshChatOwner!=null||assistantUrl!=null||homeLumoTarget!=null||selectedEngine!=SearchEngine.Google||
   urls[SearchEngine.Google]!=url||agentSwitchBusy||pendingAgentSwitch!=null||lifecycle.currentState!=Lifecycle.State.RESUMED)return
  if(!publicSelectionAvailable()){
   Toast.makeText(context,"The original public selection is unavailable. Your Google chat and draft are kept.",Toast.LENGTH_LONG).show();return
  }
  val next=googleAiState.newChatOwner()?:return
  focus.clearFocus();keyboard?.hide()
  // Same explicit capture-owned reset used by the existing New chat agent choice.
  // The original text/crop and preprompt initialize once; the unsent draft stays unsent.
  resetGoogleDestination(next);linkedDestination=null
 }
 fun chooseAgent(engine:SearchEngine){
  if(engine !in engines||agentSwitchBusy||pendingAgentSwitch!=null||freshChatOwner!=null)return
  initialEngineState=CaptureInitialEngineSelection.State.READY
  val sourceUrl=urls[selectedEngine]
  val source=sourceUrl?.let(LumoSupport::conversation)
  val followup=assistantUrl==null&&homeLumoTarget==null&&if(selectedEngine==SearchEngine.Google)googleAiState.hasExplicitFollowupIntent
   else source?.hasScreenFollowupIntent()==true
  if(CaptureAgentSwitchPolicy.requiresChoice(selectedEngine.name,engine.name,followup))
   pendingAgentSwitch=CaptureAgentSwitch(sourceUrl,selectedEngine.name,engine.name,imageRevision,
    nativeHold=source?.holdAgentSwitch(),googleHold=if(selectedEngine==SearchEngine.Google)googleAiState.holdForSwitch() else null)
   else if(engine==SearchEngine.Google&&!publicSelectionAvailable())
    Toast.makeText(context,"Start a new public selection to use Google. Your current chat and draft are kept.",Toast.LENGTH_LONG).show()
   else activateEngine(engine)
 }
 fun applyAgentSwitch(keepContext:Boolean,review:AgentTransferReview?=null){
  val request=pendingAgentSwitch?:return
  val target=SearchEngine.fromName(request.targetEngine)?:return
  val googleSource=request.googleHold?.owner
  val targetRecord=(target as? SearchEngine.Custom)?.let{route->ProviderRegistry.records.value.firstOrNull{it.id==route.providerId}}
  fun current()=request.current(urls[selectedEngine],selectedEngine.name,imageRevision)&&
   lifecycle.currentState==Lifecycle.State.RESUMED&&target in engines&&freshChatOwner==null&&
   (target !is SearchEngine.Custom||targetRecord?.enabled==true&&EngineSupport.enabled(context,target.name)&&
    ProviderRegistry.records.value.firstOrNull{it.id==target.providerId}==targetRecord)&&
   (googleSource==null||googleAiState===googleSource)
  if(agentSwitchBusy||!current()||blockedAgentChoice(request)!=null)return
   if(!keepContext&&target==SearchEngine.Google&&!publicSelectionAvailable()){
    Toast.makeText(context,"The original public selection is unavailable. Start a new selection for Google. Your messages are kept in this chat.",Toast.LENGTH_LONG).show();return
   }
  val source=request.sourceUrl?.let(LumoSupport::conversation)
  pendingAgentSwitch=null;agentSwitchBusy=true
  focus.clearFocus();keyboard?.hide()
  scope.launch{
   var unused:String?=null
   var continuedOwner:String?=null
   var adoptedOwner:String?=null
   var committed=false
   try{
    if(keepContext){
     val provider=CaptureProviderRoutes.nativeProvider(target.name)
     if(target==SearchEngine.Google){
      val hold=request.nativeHold?:return@launch
      if(source==null)return@launch
       val sourceEngine=SearchEngine.fromName(request.sourceEngine)?:return@launch
       val selectionOwner=textSession
       val cropOwner=selectedBitmap
       fun dispatchPolicy()=listOf(ChatRoutingSettings.localOnly(context),PrivacyProcessingSettings.enabled(context),
        EngineSupport.enabled(context,target.name),OnlineSourceSettings.fingerprint(context),
        OnlineMediaSettings.mode(context),OnlineMediaSettings.askEveryTime(context)).joinToString("|")
       val policy=dispatchPolicy()
       fun validateSelection(){
        ensureActive()
        val publicText=selectionOwner!=null&&textSession===selectionOwner&&!selectionOwner.ghost
        val publicImage=selectionOwner==null&&cropOwner!=null&&selectedBitmap===cropOwner&&imageSearchActive&&
         preparedImageRevision==request.captureRevision&&com.plasticbuild.ripple.data.BitmapRepository.captureIsPublic(screenshot)
        if(ghost||!passiveCaptureReady||(!publicText&&!publicImage)||nativeTextGoogleSent)
         throw java.io.IOException("The original public selection is unavailable in Ripple. Start a new selection for Google. Your messages are kept in this chat.")
        if(imageRevision!=request.captureRevision||lifecycle.currentState!=Lifecycle.State.RESUMED||freshChatOwner!=null||
         target !in engines||!EngineSupport.enabled(context,target.name)||PrivacyProcessingSettings.enabled(context)||
         dispatchPolicy()!=policy||urls[sourceEngine]!=request.sourceUrl||LumoSupport.conversation(requireNotNull(request.sourceUrl))!==source)
         throw java.io.IOException("The selection or privacy settings changed. Your messages are kept in the original chat.")
        source.agentSwitchBlocked(hold)?.let{throw java.io.IOException(it)}
       }
       var mountedQuery:GoogleQuerySession?=null
       var mountedToken:String?=null
       var mountedRoute:String?=null
       var mountedView:WebView?=null
       var mountedState:GoogleAiSearchState?=null
       fun routeMatchesSelection(route:String):Boolean=if(selectionOwner!=null)
        route==SearchSupport.textUrl(target.name,selectionOwner.text)
        else directUploads[target]?.let{it.revision==request.captureRevision&&it.landingUrl==route}==true
       fun mounted(destination:GoogleAiSearchState):Boolean{
        val query=mountedQuery?:return false;val token=mountedToken?:return false
        val route=mountedRoute?:return false;val view=mountedView?:return false
        return selectedEngine==target&&googleAiState===destination&&mountedState===destination&&googleQuery===query&&
         googleQueryOpen&&urls[target]==route&&
         GoogleAgentHandoff.mountedRouteReady(route,routeMatchesSelection(route),view.url)&&browsers[target]===view&&
         googleBrowserOwners[view]?.let{it.first===query&&it.second==token}==true&&BrowserPrivacy.isSessionActive(token)&&
         view.isAttachedToWindow&&view.parent!=null&&view.tag==(route to directUploads[target]?.identity)
       }
       try{
        committed=GoogleAgentHandoff.transfer(::validateSelection,{source.previewAgentSwitch(hold).history},openDestination={
         validateSelection()
         googleAiState.canReplaceForSwitch()?.let{throw java.io.IOException(it)}
         if(selectionOwner==null&&effectiveLensOnly&&(urls[target]==null||googleAiState.hasFollowup))
          throw java.io.IOException("Google is configured to open another app. Open this selection in Ripple's Google interface before continuing. Your messages are kept.")
         // Continue authorizes only this live public selection. Never reconstruct it from
         // a follow-up, initialText, an archived owner or a Ghost-retired capture.
         if(googleAiState.hasFollowup)resetGoogleDestination()
         val destination=googleAiState;val query=googleQuery;val token=query.browserToken()
         val textRoute=selectionOwner?.prepare(context,target.name)
         if(selectionOwner!=null&&(textRoute==null||!routeMatchesSelection(textRoute)))
          throw java.io.IOException("Google's route no longer belongs to this selection. Your messages are kept.")
         if(selectionOwner==null)onlineConsent.approve(target.name,request.captureRevision)
         activateEngine(target)
         // Ordinary tab selection still stages LocalOnly routes. Only this explicit
         // Continue promotes the exact selected-text route into its owned browser.
         if(textRoute!=null){preparedTextRoutes.remove(target);urls[target]=textRoute}
         val opened=withTimeoutOrNull(GoogleAgentHandoff.OPEN_TIMEOUT_MILLIS){
          while(true){
           validateSelection()
           if(selectedEngine!=target||googleQuery!==query||googleAiState!==destination||!BrowserPrivacy.isSessionActive(token))
            throw java.io.IOException("Google changed while opening. Your messages are kept in the original chat.")
           val route=urls[target];val view=browsers[target]
           if(route!=null&&view!=null&&GoogleAgentHandoff.mountedRouteReady(route,routeMatchesSelection(route),view.url)&&
            googleBrowserOwners[view]?.let{it.first===query&&it.second==token}==true&&
            view.isAttachedToWindow&&view.parent!=null&&view.tag==(route to directUploads[target]?.identity)){
            mountedQuery=query;mountedToken=token;mountedRoute=route;mountedView=view;mountedState=destination
            break
           }
           withFrameNanos { }
          }
          true
         }==true
         if(!opened)throw java.io.IOException("Google did not open in time. Your messages are kept in the original chat. Try again when Google is available.")
         destination
        },mounted=::mounted,prepareSource={source.prepareAgentSwitch(hold)},commitSource={payload->source.commitAgentSwitch(hold,payload)},
         originalSeedId=source.screenSeedMessageId,review=review)
        if(!committed)throw java.io.IOException(googleAiState.error?:"The accepted message was not transferred. It is kept in the original chat.")
       }finally{
        if(!committed&&imageRevision==request.captureRevision&&selectedEngine==target)activateEngine(sourceEngine)
       }
      return@launch
     }
     if(provider==null)return@launch
     // Continuing replaces this exact destination, never an unrelated prepared
     // agent selected by insertion order when the three-owner registry is full.
     ScreenChatTargetRetirement.retire(context,urls[target],request.sourceUrl){replacedTarget->
      urls.remove(target);onlinePreloads.remove(target);ownedNativeUrls.remove(replacedTarget)
      if(localPreloadUrl==replacedTarget)localPreloadUrl=null
      if(backgroundLumoUrl==replacedTarget){preparationOwner.cancelBackground();backgroundLumoUrl=null}
     }
     ensureActive();if(!current())return@launch
     val next=if(source!=null)LumoSupport.continueSearchWith(context,requireNotNull(request.sourceUrl),provider,request.nativeHold,review,::current)
      else if(request.sourceEngine==SearchEngine.Google.name){
       val hold=request.googleHold?:return@launch
       val payload=requireNotNull(googleSource).snapshotForSwitch(hold)
       val reviewed=review?.apply(payload.history)?:payload.history
       var originalAttachment:LumoAttachment?=null
       try{
       val original=if(textSession!=null)LumoMessage("user",SelectedTextSearch.task(textSession!!.text),
        displayText=textSession!!.text,selectedTextReference=true)
        else {
         val capture=selectedBitmap?:throw IllegalStateException("The original screen selection is unavailable. Start a new selection.")
         withContext(Dispatchers.Default){originalAttachment=LumoAttachments.fromBitmap(capture)}
         LumoMessage("user",LumoConversation.INITIAL_IMAGE_PROMPT,attachments=listOf(requireNotNull(originalAttachment)),displayText=null)
        }
       ensureActive();if(!current())return@launch
       LumoSupport.continueSearchFromHistory(context,listOf(original)+reviewed,provider,ghost,::current,
        draft=payload.draft,quietContext=textSession?.surroundingContext(),intentPayload=payload,
        commitIntent={googleAiState===googleSource&&googleSource.finishSwitch(hold,payload)}).also{originalAttachment=null}
       }finally{originalAttachment?.discard()}
      }else return@launch
     unused=next;ensureActive();if(!current())return@launch
     urls[target]=next;ownedNativeUrls.add(next);onlinePreloads.remove(target);continuedOwner=next;unused=null
    }else{
     if(target==SearchEngine.Google){
      googleAiState.canReplaceForSwitch()?.let{throw IllegalStateException(it)}
      if(googleAiState.hasFollowup)resetGoogleDestination()
     }
     val targetUrl=urls[target]
     if(targetUrl?.let(LumoSupport::conversation)?.hasScreenFollowupIntent()==true){
      ScreenChatTargetRetirement.retire(context,targetUrl,request.sourceUrl){replacedTarget->
       urls.remove(target);onlinePreloads.remove(target);ownedNativeUrls.remove(replacedTarget)
       if(localPreloadUrl==replacedTarget)localPreloadUrl=null
       if(backgroundLumoUrl==replacedTarget){preparationOwner.cancelBackground();backgroundLumoUrl=null}
      }
      ensureActive();if(!current())return@launch
     }
    }
    if(current()){
     if(!keepContext){
      request.nativeHold?.let{LumoSupport.parkSearchAgentSwitch(context,requireNotNull(request.sourceUrl),it,::current)}
      request.googleHold?.let{it.owner.releaseSwitch(it,resume=false)}
      ensureActive();if(!current())return@launch
     }
     activateEngine(target)
     val adopted=continuedOwner?.takeIf{urls[target]==it&&selectedEngine==target&&lifecycle.currentState==Lifecycle.State.RESUMED}
     if(adopted!=null){
      adoptedOwner=adopted
      val accepted=LumoSupport.commitSearchAgentTransfer(context,adopted){imageRevision==request.captureRevision&&
       urls[target]==adopted&&selectedEngine==target&&lifecycle.currentState==Lifecycle.State.RESUMED&&target in engines}
      if(!accepted)throw IllegalStateException("The source or destination changed. Your accepted message is kept; nothing was sent.")
      committed=true;LumoSupport.conversation(adopted)?.retry(explicitOnline=true)
     }else if(!keepContext)committed=true
    }
   }catch(cancelled:CancellationException){throw cancelled}
   catch(failure:Exception){if(imageRevision==request.captureRevision)Toast.makeText(context,failure.message?:"The agent could not change. Your current chat is kept.",Toast.LENGTH_LONG).show()}
   finally{
    if(!committed){
     adoptedOwner?.takeIf{imageRevision==request.captureRevision&&urls[target]==it}?.let{failed->
      urls.remove(target);ownedNativeUrls.remove(failed);LumoSupport.closeSearchConversation(failed)
      SearchEngine.fromName(request.sourceEngine)?.takeIf{it in engines}?.let(::activateEngine)
     }
     releaseAgentChoice(request,resume=false)
    }
    unused?.let(LumoSupport::closeSearchConversation);agentSwitchBusy=false
   }
  }
 }
 val route=remember(engines){
  object:SearchBridge.Target {
   override fun isActive()=lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
   override fun ghostSelection()=ghost
    override fun openText(value:String,name:String,quietContext:String?):Boolean{
     val requested=SearchEngine.fromName(name)?:return false
     if(ghost&&requested is SearchEngine.Custom){
      Toast.makeText(context,"Choose Local AI or Lumo for a Ghost screen selection. Nothing was sent.",Toast.LENGTH_LONG).show();return true
     }
     val engine=CaptureGhostPolicy.destination(requested,engines,ghost)?:return false
     if(!SelectedTextSearch.valid(value)||(!ghost&&name !in SearchSupport.destinations(context)))return false
     val surrounding=quietContext?:copyManager?.cachedTextContext()
     initialEngineState=CaptureInitialEngineSelection.State.READY
     preparationOwner.cancelBackground();hideCopy();hideLocalScans()
     localPreloadUrl?.let{LumoSupport.cancelLocalPreload(it,discardCompleted=true)};localPreloadUrl=null
     cancelDirectPreparation();directUploads.values.forEach{it.close()};directUploads.clear()
     replaceGoogleQuery();textSession?.close();textSession=SelectedTextSearchSession(value,surrounding,ghost=ghost);nativeTextGoogleSent=false
     imageSearchActive=false;selectedBitmap=null;selection=null;uploading=false;uploadError=null
     imageRevision++;onlineConsent.clear();photoConsent.clear();descriptionRoutes.clear();preparedTextRoutes.clear();urls.clear();visited.clear();protectedNativeUrl=null
     browsers.values.forEach{it.stopLoading();it.tag=null;it.loadUrl("about:blank");it.clearHistory()}
     val nativeGoogle=!ghost&&engine==SearchEngine.Google&&!ChatRoutingSettings.localOnly(context)&&com.plasticbuild.ripple.utils.UIPreferences(context).isUseGoogleLensOnly()
     if(nativeGoogle)nativeTextGoogleSent=textSession!!.launchNativeGoogle(context)
     selectedEngine=engine
     prepareTextDestination(engine)
    if(passiveCaptureReady&&SearchPreloadSettings.enabled(context))SearchSupport.destinations(context).mapNotNull { SearchEngine.fromName(it) }.forEach{prepareTextDestination(it,passive=true)}
     linkedDestination=null;visited.add(engine)
     scope.launch{sheet.bottomSheetState.expand()}
     return true
    }
   override fun open(url:String,name:String){
   val engine=SearchEngine.fromName(name)?:return
   if(engine is SearchEngine.Custom&&LumoSupport.conversation(url)?.provider!=CaptureProviderRoutes.nativeProvider(engine.name))return
   if(engine==SearchEngine.Google){replaceGoogleQuery();textSession?.replacePreparedGoogle(url)}
   if(ghost&&(!engine.isNativeTextChat||LumoSupport.conversation(url)?.ghost!=true))return
   initialEngineState=CaptureInitialEngineSelection.State.READY
   preparationOwner.cancelBackground()
   hideCopy();hideLocalScans()
   imageSearchActive=false;uploading=false;uploadError=null
   cancelDirectPreparation();directUploads.remove(engine)?.close()
   if(ChatRoutingSettings.localOnly(context)&&!engine.isNativeTextChat){
    urls.remove(engine);preparedTextRoutes[engine]=url
   }else{preparedTextRoutes.remove(engine);urls[engine]=url}
   selectedEngine=engine
   linkedDestination=null
   if(engine !in visited)visited.add(engine)
   scope.launch{sheet.bottomSheetState.expand()}
   }
   override fun openResult(url:String):Boolean {
    if(ghost)return false
    hideLocalScans();linkedDestination=url to null;scope.launch{sheet.bottomSheetState.expand()};return true
   }
   override fun openChatResult(url:String,chatSessionId:String):Boolean {
    if(!BrowserPrivacy.isSessionActive(chatSessionId))return false
    if(ghost&&!BrowserPrivacy.isGhostSession(chatSessionId))return false
    hideLocalScans();linkedDestination=url to chatSessionId;scope.launch{sheet.bottomSheetState.expand()};return true
   }
  }
 }
 DisposableEffect(route){SearchBridge.register(route);onDispose{SearchBridge.unregister(route)}}
 LaunchedEffect(initialText,initialTextEngine,providerRoutesLoaded){
  if(providerRoutesLoaded&&passiveCaptureReady&&initialText!=null&&initialTextEngine!=null&&freshChat==null)route.openText(initialText,initialTextEngine,initialTextContext)
 }
 LaunchedEffect(textSession,preloadEnabled,manualOnline,lifecycleState,passiveCaptureAllowed){
  if(passiveCaptureReady&&textSession!=null&&preloadEnabled&&lifecycleState==Lifecycle.State.RESUMED)
   SearchSupport.destinations(context).mapNotNull { SearchEngine.fromName(it) }.forEach{prepareTextDestination(it,passive=true)}
 }
 LaunchedEffect(textSession,selectedEngine,lifecycleState,uploadAttempt,initialEngineState){
  if(textSession!=null&&lifecycleState==Lifecycle.State.RESUMED)prepareTextDestination(selectedEngine)
 }
 DisposableEffect(Unit){onDispose{googleQuery.close();textSession?.close();cancelSmartScan();preparationOwner.close();cancelDirectPreparation();directUploads.values.forEach{it.close()};localPreloadUrl?.let{LumoSupport.cancelLocalPreload(it,discardCompleted=true)};(ownedNativeUrls+urls.values).forEach(LumoSupport::closeSearchConversation)}}
 LaunchedEffect(assistantUrl){
  // A provider switch closes the previous assistant session. Do not leave its
  // dead URL in the old engine slot, or replace separate web/search sessions.
  urls.entries.filter{it.key.isNativeTextChat&&it.value!=assistantUrl&&LumoSupport.conversation(it.value)==null}
   .map{it.key}.forEach{urls.remove(it);visited.remove(it)}
  assistantUrl?.let{url->
   urls[assistantEngine]=url;selectedEngine=assistantEngine;linkedDestination=null
   if(assistantEngine !in visited)visited.add(assistantEngine)
   if(restoredSheetValue==null)sheet.bottomSheetState.expand()
  }
 }
 LaunchedEffect(assistantSearchNavigation?.id,lifecycleState){
  val request=assistantSearchNavigation?:return@LaunchedEffect
  if(assistantUrl==null||handledAssistantSearch==request.id||lifecycleState!=Lifecycle.State.RESUMED)return@LaunchedEffect
  handledAssistantSearch=request.id
  if(!EngineSupport.enabled(context,request.engine)){
   Toast.makeText(context,"This online search is no longer enabled. Nothing else was sent.",Toast.LENGTH_SHORT).show()
   return@LaunchedEffect
  }
  // A named Google web search already owns a complete query URL.
  // The Google AI capture route constructs its own input and would lose that query.
  if(request.engine=="Google"){
   if(!ChatRoutingSettings.localOnly(context))route.openResult(request.url)
  }else route.open(request.url,request.engine)
 }
 LaunchedEffect(screenshot,processing.online,assistantUrl,manualOnline,lifecycleState,textSession,backgroundOptions,backgroundRecords,passiveCaptureAllowed){
  if(!(passiveCaptureReady&&CaptureGhostPolicy.permitsPassivePreparation(ghost,screenshot))){preparationOwner.cancelBackground();return@LaunchedEffect}
  if(homeLumoTarget!=null||assistantUrl!=null||textSession!=null){preparationOwner.cancelBackground();return@LaunchedEffect}
  val capture=screenshot?:return@LaunchedEffect
  if(!backgroundOptions.enabled)return@LaunchedEffect
  val providerRecord=ProviderRegistry.resolve(context,backgroundOptions.providerId)?:return@LaunchedEffect
  if(CaptureProviderRoutes.isCustomId(providerRecord.id)){preparationOwner.cancelBackground();return@LaunchedEffect}
  if(providerRecord.kind!=ProviderKind.LOCAL&&(manualOnline||!processing.online||ChatRoutingSettings.localOnly(context))){preparationOwner.cancelBackground();return@LaunchedEffect}
  if(!LumoBackgroundSettings.supports(providerRecord,backgroundOptions.mode)||!LumoBackgroundSettings.enabled(context))return@LaunchedEffect
  if(!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)||
   !preparationOwner.claimBackground(currentCoroutineContext().job))return@LaunchedEffect
  try{
   val recognized=if(backgroundOptions.mode.usesImage)null else captureText().joinToString("\n\n"){it.fullText}
   ensureActive()
   // A manual selection takes priority if it happened while the cached OCR was finishing.
   if((providerRecord.kind!=ProviderKind.LOCAL&&ChatRoutingSettings.localOnly(context))||selectedBitmap!=null||urls[backgroundEngine]!=null||(!backgroundOptions.mode.usesImage&&recognized.isNullOrBlank()))return@LaunchedEffect
   if(!passiveCaptureReady)return@LaunchedEffect
   val url=CaptureGhostPolicy.preparePassively(ghost,capture){LumoSupport.prepareBackground(context,capture,recognized,backgroundOptions.mode,providerRecord.provider)}?:return@LaunchedEffect
   backgroundLumoUrl=url;urls[backgroundEngine]=url
   preparationOwner.ownBackground{LumoSupport.conversation(url)?.pausePassivePreparation()}
  }catch(cancelled:CancellationException){throw cancelled}
   catch(_:Exception){ /* Optional AI failure must not interrupt the local screen tools. */ }
   catch(_:OutOfMemoryError){ /* Leave the local tools available on memory-constrained captures. */ }
 }
 // Merely opening CTS leaves this sheet hidden; that is still foreground preparation.
 // Once this exact result has actually been shown it follows normal explicit chat semantics.
 val passiveResultVisible by rememberUpdatedState(resultsExpanded&&linkedUrl==null&&selectedEngine==backgroundEngine&&
  backgroundEngine in visited&&backgroundLumoUrl!=null&&urls[backgroundEngine]==backgroundLumoUrl)
 SideEffect{if(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)&&passiveResultVisible)preparationOwner.promoteBackground()}
 DisposableEffect(lifecycle){
  val observer=LifecycleEventObserver{_,event->
   if(event==Lifecycle.Event.ON_PAUSE){
    privacyTransitionRevision++;composerKeyboard.clear()
    cancelSmartScan(paused=true)
    textTool=null;selectingTextTool=null;actionSettingsOpen=false
    if(passiveResultVisible)preparationOwner.promoteBackground()
    preparationOwner.pause()
    cancelDirectPreparation(paused=true)
   }
   // Build 60: only Ask Brave work cancelled by this host's own pause may restart on resume.
   if(event==Lifecycle.Event.ON_RESUME){preparationOwner.resume();processor?.hostResumed()}
   if(event==Lifecycle.Event.ON_PAUSE){browsers.values.forEach{com.plasticbuild.ripple.BrowserPageTimers.setRunning(it,false)};linkedBrowser?.let{com.plasticbuild.ripple.BrowserPageTimers.setRunning(it,false)}}
   if(event==Lifecycle.Event.ON_RESUME&&sheet.bottomSheetState.currentValue==SheetValue.Expanded){linkedBrowser?.let{com.plasticbuild.ripple.BrowserPageTimers.setRunning(it,linkedUrl!=null)};browsers.forEach{(engine,view)->com.plasticbuild.ripple.BrowserPageTimers.setRunning(view,currentBrowserTimerPolicy(engine,view))}}
  }
  lifecycle.addObserver(observer)
  onDispose{lifecycle.removeObserver(observer);browsers.clear();googleBrowserOwners.clear()}
 }
 LaunchedEffect(selectedEngine,configuration.uiMode,resultsExpanded,linkedUrl,linkedBrowser,googlePreparationAllowed,googleQuery,googleQueryOpen){
  linkedBrowser?.let{com.plasticbuild.ripple.BrowserPageTimers.setRunning(it,resultsExpanded&&linkedUrl!=null&&lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))}
  browsers.forEach{(engine,view)->com.plasticbuild.ripple.BrowserPageTimers.setRunning(view,currentBrowserTimerPolicy(engine,view))}
  if(urls.containsKey(selectedEngine)&&selectedEngine !in visited)visited.add(selectedEngine)
 }
 LaunchedEffect(imageRevision,selectedEngine,urls[selectedEngine],lifecycleState){
  val pending=pendingAgentSwitch
  if(pending!=null&&(!pending.current(urls[selectedEngine],selectedEngine.name,imageRevision)||lifecycleState!=Lifecycle.State.RESUMED))dismissAgentChoice(resume=false)
 }
 LaunchedEffect(selectedBitmap,uploadAttempt,imageSearchActive,selectedEngine,manualOnline,lifecycleState,mediaPolicyRevision,initialEngineState){
  if(initialEngineState!=CaptureInitialEngineSelection.State.READY||!imageSearchActive||lifecycleState!=Lifecycle.State.RESUMED)return@LaunchedEffect
  val image=selectedBitmap?:return@LaunchedEffect
  val revision=imageRevision
  val attempt=uploadAttempt
  val requestedEngine=selectedEngine
  val foregroundEpoch=preparationOwner.epoch
  fun currentImageRequest()=imageSearchActive&&imageRevision==revision&&uploadAttempt==attempt&&selectedEngine==requestedEngine
  fun canSendWeb()=CaptureGhostPolicy.permitsExternalContent(ghost)&&onlineConsent.permits(ChatRoutingSettings.localOnly(context),requestedEngine.name,revision)
  uploadError=null;uploading=false;retirementError=null;retiringChats=false
  val newSelection=preparedImageRevision!=imageRevision
  if(newSelection){
   val previousLocalPreload=localPreloadUrl;localPreloadUrl=null
   cancelDirectPreparation();directUploads.values.forEach{it.close()};directUploads.clear()
   // A new crop retires every chat owned by the previous selection. Keeping only
   // its URL out of the map leaves an old local generation holding the worker,
   // and the new photo waits behind it or evicts another prepared tab at capacity.
   val retiredUrls=(urls.values+onlinePreloads.values+ownedNativeUrls+listOfNotNull(previousLocalPreload)).toSet().filter{it!=assistantUrl&&it!=homeLumoTarget}
   retiredSearchOwners+=LumoSupport.retireSearchConversations(retiredUrls)
   retiredUrls.forEach{url->
    ownedNativeUrls.remove(url)
    if(backgroundLumoUrl==url)backgroundLumoUrl=null
   }
   urls.clear();protectedNativeUrl=null
   onlinePreloads.clear();onlinePreloadAttempts.clear()
   try{
    retiringChats=true;sheet.bottomSheetState.expand();ensureActive()
    val owners=retiredSearchOwners.toList()
    LumoSupport.awaitRetiredSearchConversations(context,owners)
    ensureActive();if(!currentImageRequest())return@LaunchedEffect
    retiredSearchOwners.removeAll(owners.toSet())
    LumoSupport.awaitRetiredSearchArchives()
   }
   catch(cancelled:CancellationException){throw cancelled}
   catch(failure:Exception){if(currentImageRequest())retirementError=failure.message?:"The previous screen chat could not be saved. Tap Retry.";return@LaunchedEffect}
   finally{if(currentImageRequest())retiringChats=false}
   ensureActive();if(!currentImageRequest())return@LaunchedEffect
   preparedImageRevision=revision
   visited.clear()
   browsers.values.forEach{it.stopLoading();it.tag=null;it.loadUrl("about:blank");it.clearHistory()}
  }
  if(requestedEngine !in visited)visited.add(requestedEngine)
  sheet.bottomSheetState.expand()
  ensureActive();if(!currentImageRequest())return@LaunchedEffect
  // Without the explicit preparation setting, a crop belongs only to the selected destination.
  if(requestedEngine.isNativeTextChat){
   if(urls[requestedEngine]?.let(LumoSupport::conversation)==null){
    val privateOwner=ghost
    fun currentNativeRequest()=currentImageRequest()&&selectedBitmap===image&&ghost==privateOwner&&
     lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
    try{
     retiringChats=true
     val provider=requireNotNull(CaptureProviderRoutes.nativeProvider(requestedEngine.name))
     val prepared=ScreenChatPreparation.prepare(::currentNativeRequest){LumoSupport.prepareCaptureNative(context,provider,
      bitmap=image,ghost=privateOwner,protectingUrl=protectedNativeUrl)}
     ensureActive();if(currentNativeRequest()&&prepared!=null){forgetRetiredNativeRoutes();urls[requestedEngine]=prepared;protectedNativeUrl=prepared}
    }catch(cancelled:CancellationException){throw cancelled}
    catch(failure:Exception){if(currentNativeRequest())retirementError=failure.message?:"The previous screen chat could not be saved. Tap Retry."}
    finally{if(currentImageRequest())retiringChats=false}
   }
   return@LaunchedEffect
  }
  if(!canSendWeb())return@LaunchedEffect
  val media=photoMode(requestedEngine)
  if(media==null)return@LaunchedEffect
  if(media==OnlineMediaMode.LOCAL_DESCRIPTION){
   if(requestedEngine!=SearchEngine.Google){
    uploadError="This website cannot use a local description automatically. The image stays on this device. Choose Local AI or change Photo sharing in Settings."
    return@LaunchedEffect
   }
   if(descriptionRouteCurrent(requestedEngine))return@LaunchedEffect
   directUploads.remove(requestedEngine)?.close();urls.remove(requestedEngine)
   val mediaOwner=mediaPolicyRevision
   fun currentDescription()=currentImageRequest()&&canSendWeb()&&selectedBitmap===image&&!image.isRecycled&&
    lifecycle.currentState==Lifecycle.State.RESUMED&&mediaPolicyRevision==mediaOwner&&photoMode(requestedEngine)==OnlineMediaMode.LOCAL_DESCRIPTION
   uploading=true
   try{
    val query=CapturePhotoDescription.googleQuery(context,image,::currentDescription)
    ensureActive()
    if(currentDescription()){
     val textUrl=SearchSupport.textUrl(requestedEngine.name,query)?:throw java.io.IOException("Google could not open this local description.")
     descriptionRoutes[requestedEngine]=revision to textUrl;urls[requestedEngine]=textUrl
    }
   }catch(cancelled:CancellationException){throw cancelled}
    catch(failure:Exception){if(currentImageRequest())uploadError=failure.message?:"The local description could not finish. Nothing was uploaded."}
    finally{if(currentImageRequest())uploading=false}
   return@LaunchedEffect
  }
  if(!pixelSharingAllowed(requestedEngine))return@LaunchedEffect
  if(urls[requestedEngine]!=null||requestedEngine in directUploads)return@LaunchedEffect
  val uploadJob=currentCoroutineContext().job
  val uploadKey=CapturePreparationOwner.UploadKey(revision,requestedEngine.name,attempt)
  if(!preparationOwner.claimUpload(uploadKey,uploadJob,foregroundEpoch){
   if(currentImageRequest()){uploading=false;uploadError="Image preparation paused. Tap Retry to continue."}
  })return@LaunchedEffect
  uploadError=null;uploading=true
  try{
  if(effectiveLensOnly && requestedEngine==SearchEngine.Google){
   try{
    val path=withContext(Dispatchers.IO){ImageUtils.saveBitmap(context,image)}
    ensureActive();if(!currentImageRequest()||!canSendWeb())return@LaunchedEffect
    when(com.plasticbuild.ripple.ui.components.searchWithGoogleLens(Uri.fromFile(java.io.File(path)),context)){
     com.plasticbuild.ripple.ui.components.LensLaunchResult.LAUNCHED_DIRECTLY->{uploading=false;onClose();return@LaunchedEffect}
     com.plasticbuild.ripple.ui.components.LensLaunchResult.LAUNCHED_VIA_CHOOSER->{uploading=false;return@LaunchedEffect}
     com.plasticbuild.ripple.ui.components.LensLaunchResult.FAILED->Unit
    }
   }catch(cancelled:CancellationException){throw cancelled}
   catch(_:Exception){ /* Keep the in-app engine fallback if Lens cannot launch. */ }
  }
  // Every supported web engine receives its own private JPEG through its upload form.
  // No public image URL, hosting retry or third-party upload fallback exists.
  if(DirectUploadPolicy.landingUrl(requestedEngine.name)!=null){
   if(currentImageRequest()&&canSendWeb())uploadDirectly(requestedEngine)
  }else if(currentImageRequest())uploadError="This search engine does not support direct image upload. Choose another engine."
  }finally{preparationOwner.finishUpload(uploadJob);if(currentImageRequest())uploading=false}
 }
 // Google can prepare through its own owned upload form; no shared hosting is used.
 // Brave/Lumo retain their separate native conversation preparation below.
 LaunchedEffect(selectedBitmap,imageRevision,preparedImageRevision,imageSearchActive,selectedEngine,resultsExpanded,lifecycleState,
  preloadEnabled,manualOnline,typing,linkedUrl,uploading,uploadError,preparingDirect,passiveCaptureAllowed,mediaPolicyRevision,preloadMode,googleQuery){
  val image=selectedBitmap?:return@LaunchedEffect
  val revision=imageRevision
  val queryOwner=googleQuery
  val foregroundEpoch=preparationOwner.epoch
  fun current()=DirectImagePreload.canPrepareGoogle(
   backgroundAllowed=permitsGoogleLocalPreparation(),selectedGoogle=selectedEngine==SearchEngine.Google,
   alreadyPrepared=urls[SearchEngine.Google]!=null||SearchEngine.Google in directUploads,
   ownerCurrent=googleQuery===queryOwner&&googleQueryOpen&&preparationOwner.epoch==foregroundEpoch&&
    selectedBitmap===image&&!image.isRecycled&&imageSearchActive&&imageRevision==revision&&preparedImageRevision==revision&&
    SearchEngine.Google in engines&&EngineSupport.enabled(context,selectedEngine.name))
  if(!current())return@LaunchedEffect
  delay(750)
  try{
   DirectImagePreload.prepare(::current,{DirectImageUpload.prepare(context,image,SearchEngine.Google.name,revision)}){prepared->
    directUploads[SearchEngine.Google]=prepared
    urls[SearchEngine.Google]=prepared.landingUrl
    // Keep an unselected Local preparation entirely local; page admission is separate below.
   }
  }catch(cancelled:CancellationException){throw cancelled}
   catch(_:Exception){ /* Optional preparation never interrupts the current chat. */ }
   catch(_:OutOfMemoryError){ /* Keep the foreground conversation available. */ }
 }
 // Reuse the private JPEG when Local changes to Direct; do not encode or upload twice.
 LaunchedEffect(directUploads[SearchEngine.Google],urls[SearchEngine.Google],googlePreparationAllowed,
  selectedEngine,googleQuery,googleQueryOpen,imageRevision,preparedImageRevision){
  val prepared=directUploads[SearchEngine.Google]?:return@LaunchedEffect
  val currentRoute=googleQueryOpen&&imageSearchActive&&selectedBitmap!=null&&imageRevision==preparedImageRevision&&
   prepared.revision==imageRevision&&urls[SearchEngine.Google]==prepared.landingUrl&&
   EngineSupport.enabled(context,SearchEngine.Google.name)
  if(DirectImagePreload.mayMountGoogle(selectedEngine==SearchEngine.Google,permitsGooglePreparation(),
    browsers[SearchEngine.Google]?.let(::ownsGoogleBrowser)==true,currentRoute)&&SearchEngine.Google !in visited)
   visited.add(SearchEngine.Google)
 }
 LaunchedEffect(selectedBitmap,imageRevision,preparedImageRevision,imageSearchActive,resultsExpanded,lifecycleState,
  preloadEnabled,preloadMode,manualOnline,typing,linkedUrl,passiveCaptureAllowed,mediaPolicyRevision){
  val image=selectedBitmap?:return@LaunchedEffect
  val revision=imageRevision
  val mode=preloadMode
  val foregroundEpoch=preparationOwner.epoch
  fun eligible()=passiveCaptureReady&&CaptureGhostPolicy.permitsPassivePreparation(ghost,screenshot)&&
   assistantUrl==null&&homeLumoTarget==null&&selectedBitmap===image&&!image.isRecycled&&imageSearchActive&&
   imageRevision==revision&&preparedImageRevision==revision&&SearchPreloadSettings.enabled(context)&&
   SearchPreloadSettings.mode(context)==mode&&preparationOwner.epoch==foregroundEpoch&&
   !ChatRoutingSettings.localOnly(context)&&!typing&&resultsExpanded&&lifecycle.currentState==Lifecycle.State.RESUMED&&linkedUrl==null&&
   (mode==SearchPreloadMode.LOCAL||passivePhotoSharingAllowed())
  if(!eligible())return@LaunchedEffect
  val started=mutableListOf<Pair<SearchEngine,String>>()
  try{
   delay(750);ensureActive()
   if(!eligible())return@LaunchedEffect
   for(engine in engines.filter{it==SearchEngine.AskBrave||it==SearchEngine.Lumo}){
    if(!eligible())break
    if(engine==selectedEngine||urls[engine]!=null||!EngineSupport.enabled(context,engine.name)||
     Triple(revision,engine,mode) in onlinePreloadAttempts)continue
    onlinePreloadAttempts+=Triple(revision,engine,mode)
    val provider=if(engine==SearchEngine.AskBrave)ChatProvider.BRAVE else ChatProvider.LUMO
    val url=LumoSupport.prepareOnlinePreload(context,image,provider,localPreparationOnly=mode==SearchPreloadMode.LOCAL)?:continue
    onlinePreloads[engine]=url;urls[engine]=url;ownedNativeUrls.add(url);started+=engine to url
    if(mode==SearchPreloadMode.DIRECT&&eligible())LumoSupport.conversation(url)?.start()
   }
   awaitCancellation()
  }finally{
   for((engine,url) in started){
    LumoSupport.cancelLocalPreload(url,discardCompleted=imageRevision!=revision||!imageSearchActive)
    if(LumoSupport.conversation(url)==null){if(urls[engine]==url)urls.remove(engine);if(onlinePreloads[engine]==url)onlinePreloads.remove(engine)}
   }
  }
 }
 LaunchedEffect(selectedBitmap,imageRevision,preparedImageRevision,imageSearchActive,selectedEngine==SearchEngine.LocalAI,
  resultsExpanded,lifecycleState,preloadEnabled,typing,localStopped,linkedUrl,passiveCaptureAllowed){
  if(!(passiveCaptureReady&&CaptureGhostPolicy.permitsPassivePreparation(ghost,screenshot))||assistantUrl!=null||homeLumoTarget!=null||!imageSearchActive||preparedImageRevision!=imageRevision||
   !preloadEnabled||localStopped||typing||!resultsExpanded||lifecycleState!=Lifecycle.State.RESUMED||linkedUrl!=null||
   selectedEngine==SearchEngine.LocalAI||SearchEngine.LocalAI !in engines||!EngineSupport.enabled(context,SearchEngine.LocalAI.name)||
   localPreloadAttempt==imageRevision||urls[SearchEngine.LocalAI]!=null)return@LaunchedEffect
  if(!LocalModelManager.hasUsableInstalledModel(context))return@LaunchedEffect
  val image=selectedBitmap?:return@LaunchedEffect
  val revision=imageRevision
  delay(1_000)
  ensureActive()
  if(!(passiveCaptureReady&&CaptureGhostPolicy.permitsPassivePreparation(ghost,screenshot)))return@LaunchedEffect
  localPreloadAttempt=revision
  if(!SearchLocalPreloadPolicy.permits(LocalDeviceResources.read(context)))return@LaunchedEffect
  val url=LumoSupport.preloadLocalImage(context,image)?:return@LaunchedEffect
  localPreloadUrl=url
  try{awaitCancellation()}finally{
   // A tab click promotes synchronously before cancelling this effect. Cleanup
   // never creates a replacement session while this capture is being disposed.
   LumoSupport.cancelLocalPreload(url,discardCompleted=imageRevision!=revision||!imageSearchActive)
   if(localPreloadUrl==url&&LumoSupport.conversation(url)==null)localPreloadUrl=null
  }
 }
 BackHandler{
  when{
   textTool!=null->textTool=null
   selectingTextTool!=null->selectingTextTool=null
   actionSettingsOpen->actionSettingsOpen=false
   attachToLumo!=null->cancelAttachment()
   copyMode->hideCopy()
   qrMode->qrMode=false
   smartMode->{smartMode=false;cancelSmartScan()}
   linkedUrl!=null->{linkedDestination=null}
   browsers[selectedEngine]?.canGoBack()==true->browsers[selectedEngine]?.goBack()
   assistantChromeHidden->onClose()
   sheet.bottomSheetState.currentValue!=SheetValue.Hidden->{closeGoogleQuery();scope.launch{sheet.bottomSheetState.hide()}}
   else->onClose()
  }
 }
 CaptureBackdrop(screenshot){
 BoxWithConstraints(Modifier.fillMaxSize().captureBackdropViewport()){
 // IME changes content padding, never sheet anchors: keep the composer expanded.
 val safePadding=WindowInsets.systemBars.asPaddingValues()
 val safeHeight=(maxHeight-safePadding.calculateTopPadding()-safePadding.calculateBottomPadding()).coerceAtLeast(1.dp)
 val resultGripHeight=if(studioCapture)CaptureResultsGripHeight else 0.dp
 val resultHeaderHeight=64.dp+resultGripHeight
 val resultsHeight=(safeHeight*(if(studioCapture&&safeHeight>=560.dp).86f else .90f))
  .coerceAtLeast(minOf(resultHeaderHeight,safeHeight))
 val studioDim by animateFloatAsState(
  targetValue=if(studioCapture&&sheet.bottomSheetState.targetValue==SheetValue.Expanded).19f else .11f,
  animationSpec=if(studioCapture&&animations)tween(180,easing=FastOutSlowInEasing) else snap(),
  label="Capture dimming")
 val smartHeight=(safeHeight-40.dp).coerceAtLeast(1.dp)
 // Capture and result controls share the same horizontal system/cutout inset grid.
 // The held native preview reserves system bars even when CTS hides them.
 val headerInsets=if(assistantUrl==null)WindowInsets.systemBarsIgnoringVisibility.union(WindowInsets.displayCutout)
  else WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal).union(WindowInsets.statusBars.only(WindowInsetsSides.Top))
 // Results occupy the bottom of this viewport. Keep controls reachable above them,
 // then restore the user's chosen edge when the sheet closes without resetting it.
 val captureHeaderConstrained=sheet.bottomSheetState.currentValue!=SheetValue.Hidden||sheet.bottomSheetState.targetValue!=SheetValue.Hidden
 val outerCaptureShareAvailable=!assistantChromeHidden&&attachToLumo==null&&screenshot!=null
 fun setResultsExpanded(expand:Boolean){
  if(expand){
   if(selectedEngine==SearchEngine.Google)googleQueryOpen=true
   hideLocalScans()
  }else{
   focus.clearFocus()
   keyboard?.hide()
   browsers.values.forEach{it.clearFocus()}
   linkedBrowser?.clearFocus()
  }
  scope.launch{if(expand)sheet.bottomSheetState.expand() else sheet.bottomSheetState.partialExpand()}
 }
 BottomSheetScaffold(scaffoldState=sheet,sheetSwipeEnabled=false,sheetPeekHeight=resultHeaderHeight,containerColor=Color.Transparent,sheetContainerColor=Color.Transparent,sheetDragHandle={},sheetContent={
  Column(Modifier.fillMaxWidth().height(resultsHeight).glass(28.dp,readingSurface=true,
   clearAssistantSurface=true)
   .windowInsetsPadding(headerInsets.only(WindowInsetsSides.Horizontal).union(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom)))){
   if(studioCapture)CaptureResultsGrip(resultsExpanded,::setResultsExpanded)
   Row(Modifier.fillMaxWidth().height(64.dp).clickable(enabled=!resultsExpanded){setResultsExpanded(true)}.padding(horizontal=16.dp),horizontalArrangement=Arrangement.spacedBy(8.dp),verticalAlignment=Alignment.CenterVertically){
    if(assistantUrl!=null&&selectedEngine==assistantEngine&&assistantHeader!=null)Box(Modifier.weight(1f)){assistantHeader()} else {
     val agentEngines=if(textSession!=null||screenshot==null&&selectedBitmap==null&&assistantUrl==null)engines.filter{EngineSupport.enabled(context,it.name)}
      else if(assistantUrl!=null)engines.filter{it==assistantEngine||urls[it]!=null||preparedTextRoutes.containsKey(it)}else engines
     val availableAgentEngines=if(providerRoutesLoaded)agentEngines else agentEngines.filterNot{it is SearchEngine.Custom&&it!=assistantEngine}
     CaptureAgentPicker(selectedEngine,availableAgentEngines,agentSwitchBusy||freshChatOwner!=null,
      ::chooseAgent,Modifier.weight(1f),initializing=initialEngineState==CaptureInitialEngineSelection.State.WAITING,
      needsSelection=initialEngineState==CaptureInitialEngineSelection.State.UNAVAILABLE)
    }
    // Keep the image Share once; attachment selection retains it here if the outer row cannot.
    if(assistantUrl==null&&selectedBitmap!=null&&!outerCaptureShareAvailable)GlassCircle(Icons.Default.Share,"Share selected image",enabled=!sharing,onClick=::shareCapture)
    if(studioCapture&&resultsExpanded&&selectedBitmap!=null&&copyManager!=null&&
     CaptureAction.COPY_TEXT in toolbar.actions&&attachToLumo==null&&linkedUrl==null){
     GlassCircle(Icons.Default.TextFields,"Select text from this capture",
      enabled=!agentSwitchBusy&&freshChatOwner==null&&pendingAgentSwitch==null&&!sharing){
      val revision=imageRevision
      focus.clearFocus()
      keyboard?.hide()
      scope.launch{
       sheet.bottomSheetState.hide()
       if(imageRevision==revision&&sheet.bottomSheetState.currentValue==SheetValue.Hidden&&
        sheet.bottomSheetState.targetValue==SheetValue.Hidden)openCopyText(returnToResults=true)
      }
     }
    }
    // Both glyphs occupy the same 14dp by 14dp area inside a 24dp viewport.
    GlassCircle(if(resultsExpanded)BrowserHeaderChevronDown else BrowserHeaderChevronUp,
     if(resultsExpanded)"Collapse results" else "Expand results"){setResultsExpanded(!resultsExpanded)}
    GlassCircle(Icons.Default.Close,if(assistantChromeHidden)"Close" else "Close results"){closeGoogleQuery();if(assistantChromeHidden)onClose() else scope.launch{sheet.bottomSheetState.hide()}}
   }
   Box(Modifier.fillMaxSize()){
    if(initialEngineState!=CaptureInitialEngineSelection.State.READY){
     Column(Modifier.align(Alignment.Center).padding(24.dp),horizontalAlignment=Alignment.CenterHorizontally){
      Text(if(initialEngineState==CaptureInitialEngineSelection.State.WAITING)"Loading saved search engine…" else "Choose a search engine",color=text)
      Text("Your selection is kept on this screen.",color=text,textAlign=TextAlign.Center)
     }
    }else{
    visited.forEach{engine->
     // A replacement is already an owned unsent native chat. Never expose the
     // retired URL as a web page during the frame before adoption completes.
     val url=freshScreenChatUrl(freshChat,engine,ghost)?:urls[engine]
     if(url!=null&&(!imageSearchActive||engine.isNativeTextChat||pixelSharingAllowed(engine)||descriptionRouteCurrent(engine))&&
      (engine!=SearchEngine.Google||DirectImagePreload.mayMountGoogle(
       selectedEngine==engine,googlePreparationAllowed,browsers[engine]?.let(::ownsGoogleBrowser)==true,
       googleQueryOpen&&(!imageSearchActive||preparedImageRevision==imageRevision))))key(engine,if(engine==SearchEngine.Google)googleQuery else null){
      CaptureEngineResult(engine,url,
       nativePane={
       if(selectedEngine==engine)Column(Modifier.fillMaxSize().graphicsLayer{alpha=if(linkedUrl==null)1f else 0f}.then(if(linkedUrl!=null||!resultsExpanded)Modifier.clearAndSetSemantics{} else Modifier).zIndex(1f)){
        if(assistantUrl!=null&&url==assistantUrl)assistantControls?.invoke()
        NativeSearchChat(url,Modifier.weight(1f).fillMaxWidth(),guardLocalModel=engine==SearchEngine.LocalAI&&url!=assistantUrl,onSelectScreen={if(url==assistantUrl)onAssistantSelectScreen?.invoke();attachToLumo=url;scope.launch{sheet.bottomSheetState.hide()}},onSubmit=if(url==assistantUrl)onAssistantSubmit else null,onComposerFocus=if(url==assistantUrl)onAssistantSelectScreen else null,beforeComposer=if(url==assistantUrl)assistantMicrophone else null,submissionEnabled=initialEngineState==CaptureInitialEngineSelection.State.READY&&(url!=assistantUrl||assistantSubmissionEnabled)&&freshChatOwner==null&&!agentSwitchBusy&&pendingAgentSwitch==null,hostBraveWebsite=url!=backgroundLumoUrl&&onlinePreloads[engine]!=url,composerHeader=if(url==assistantUrl)assistantComposerHeader else ({actions->
         CaptureModelPicker(selectedEngine,agentSwitchBusy||freshChatOwner!=null,
          LumoSupport.conversation(url)?.busy==true,actions={actions()})}),
         onNewChat=if(url==assistantUrl)onAssistantNewChat else if(assistantUrl==null&&homeLumoTarget==null)({startFreshScreenChat(engine,url)})else null,
         onGhostChange=if(url==assistantUrl)onGhostChange else null,enableChatVoice=url!=assistantUrl,
         voiceActive=resultsExpanded&&linkedUrl==null&&selectedEngine==engine&&!agentSwitchBusy&&pendingAgentSwitch==null,
          automaticVulkanVisible=engine==SearchEngine.LocalAI&&resultsExpanded&&!sheet.bottomSheetState.isAnimationRunning&&
           linkedUrl==null&&selectedEngine==engine&&lifecycleState==Lifecycle.State.RESUMED&&windowFocused&&!ghost&&
           freshChatOwner==null&&!agentSwitchBusy&&pendingAgentSwitch==null&&!sharing,
         composerEditsEnabled=freshChatOwner==null&&!agentSwitchBusy&&pendingAgentSwitch==null,
         onComposerFocusChanged={focused->if(focused)focusedComposerUrl=url else if(focusedComposerUrl==url)focusedComposerUrl=null},
         restoreComposerKeyboard=composerKeyboard.token(url,ghost),onComposerKeyboardRestored=composerKeyboard::consume)
       }
       },
       googlePane={
       val queryOwner=googleQuery
       val browserToken=queryOwner.browserToken()
       GoogleAiSearchChat(startUrl=url,state=googleAiState,
       browserSessionId=browserToken,onReturn={closeGoogleQuery()},
       visible=resultsExpanded&&linkedUrl==null&&selectedEngine==engine,
       preloadAllowed=googlePreparationAllowed,
       modifier=Modifier.fillMaxSize().zIndex(if(selectedEngine==engine)1f else 0f),
       directUpload=directUploads[engine],
       imagePreparationBusy=preparingDirect!=null,
       imagePreparationError=uploadError.takeIf{selectedEngine==engine},
        localDescriptionOnly=descriptionRouteCurrent(engine),
        selectionPreview=if(imageSearchActive&&!descriptionRouteCurrent(engine))GoogleAiSelectionPreview.capture(googleAiState,browserToken,imageRevision,selectedBitmap)else null,
       canSubmitDirectUpload={upload->CaptureGhostPolicy.permitsExternalContent(ghost)&&pixelSharingAllowed(engine)&&
        com.plasticbuild.ripple.data.BitmapRepository.captureIsPublic(screenshot)&&
        lifecycle.currentState==Lifecycle.State.RESUMED&&queryOwner===googleQuery&&BrowserPrivacy.isSessionActive(browserToken)&&
        browsers[engine]?.let{view->ownsGoogleBrowser(view)&&GoogleSearchPreparationPolicy.mayUseView(
         selectedEngine==engine,true,true,permitsGooglePreparation())}==true&&
        imageSearchActive&&selectedBitmap!=null&&imageRevision==preparedImageRevision&&imageRevision==upload.revision&&directUploads[engine]===upload&&EngineSupport.enabled(context,engine.name)&&
        onlineConsent.permits(ChatRoutingSettings.localOnly(context),engine.name,imageRevision)},
       onImageSearchUnavailable=if(imageSearchActive&&selectedBitmap!=null)({
        // A retired UI cannot write an error into a replacement selection.
        if(queryOwner===googleQuery&&selectedEngine==engine&&googleQueryOpen){
         when{
          initialEngineState!=CaptureInitialEngineSelection.State.READY->uploadError="Choose a search engine before retrying."
          lifecycle.currentState!=Lifecycle.State.RESUMED->uploadError="Return to Ripple before retrying image preparation."
          preparingDirect!=null->uploadError="Another image is being prepared. Wait for it to finish, then retry."
          !EngineSupport.enabled(context,engine.name)||!CaptureGhostPolicy.permitsExternalContent(ghost)||!pixelSharingAllowed(engine)->
           uploadError="Current photo sharing settings do not allow this selection. Check Photo sharing or choose Local AI."
          selectedBitmap==null||selectedBitmap?.isRecycled!=false->uploadError="This selection is no longer available. Select the area again."
          else->uploadDirectly(engine)
         }
        }
       })else null,
       initialPrompt=if(descriptionRouteCurrent(engine))"Answer using the local description in this search; the original image was not uploaded." else if(imageSearchActive)LumoPromptSettings.forGoogleRequest(LumoPromptSettings.get(context))else null,
        submissionEnabled=initialEngineState==CaptureInitialEngineSelection.State.READY&&freshChatOwner==null&&!agentSwitchBusy&&pendingAgentSwitch==null,
       onComposerFocusChanged={focused->if(focused)focusedComposerUrl=url else if(focusedComposerUrl==url)focusedComposerUrl=null},
       onNewChat=if(assistantUrl==null&&homeLumoTarget==null)({startFreshGoogleChat(url)})else null,
       composerHeader={actions->CaptureModelPicker(selectedEngine,agentSwitchBusy||freshChatOwner!=null,
        googleAiState.awaitingAnswer||googleAiState.responding,actions={actions()})},
       onCreated={view->googleBrowserOwners[view]=queryOwner to browserToken;browsers[engine]=view},
       onDisposed={view->googleBrowserOwners.remove(view);if(browsers[engine]===view)browsers.remove(engine)})
       },
       webPane={
        SearchBrowser(startUrl=url,engineName=engine.name,
       browserSessionId=if(engine==SearchEngine.Google)googleQuery.browserToken()else null,
       onReturn=if(engine==SearchEngine.Google)({closeGoogleQuery()})else null,
       onGoogleQuery=if(engine==SearchEngine.Google&&!imageSearchActive)({next->replaceGoogleQuery();textSession?.replacePreparedGoogle(next);urls[engine]=next;linkedDestination=null})else null,
       visible=resultsExpanded&&linkedUrl==null&&selectedEngine==engine,clearChrome=true,
       modifier=Modifier.fillMaxSize().zIndex(if(selectedEngine==engine)1f else 0f),
       directUpload=directUploads[engine],
       canSubmitDirectUpload={upload->CaptureGhostPolicy.permitsExternalContent(ghost)&&pixelSharingAllowed(engine)&&selectedEngine==engine&&
        imageSearchActive&&imageRevision==upload.revision&&directUploads[engine]===upload&&EngineSupport.enabled(context,engine.name)&&
        onlineConsent.permits(ChatRoutingSettings.localOnly(context),engine.name,imageRevision)},
        onImageSearchUnavailable=if(engine==SearchEngine.Google&&imageSearchActive&&selectedBitmap!=null)({uploadDirectly(engine)})else null,
       onCreated={view->browsers[engine]=view},
       onDisposed={view->if(browsers[engine]===view)browsers.remove(engine)})
       })
     }
    }
    linkedDestination?.let{page->key(page){
     SearchBrowser(startUrl=page.first,engineName="Linked page",visible=resultsExpanded,clearChrome=true,modifier=Modifier.fillMaxSize().zIndex(2f),
      onCreated={linkedBrowser=it},onDisposed={if(linkedBrowser===it)linkedBrowser=null},onReturn={if(linkedDestination==page)linkedDestination=null},chatSessionId=page.second)
    }}
    if(retiringChats)CircularProgressIndicator(Modifier.align(Alignment.Center),color=accent)
    if(retirementError!=null)Column(Modifier.align(Alignment.Center).padding(24.dp),horizontalAlignment=Alignment.CenterHorizontally){
     Text(retirementError!!,color=text)
     TextButton(onClick={LumoSupport.retryPendingArchives();uploadAttempt++}){Text("Retry")}
    }
    if(!selectedEngine.isNativeChat&&selectedEngine !in directUploads&&(uploading||preparingDirect==selectedEngine))CircularProgressIndicator(Modifier.align(Alignment.Center),color=accent)
    if(!selectedEngine.isNativeChat&&selectedEngine !in directUploads&&uploadError!=null)Column(Modifier.align(Alignment.Center).padding(24.dp),horizontalAlignment=Alignment.CenterHorizontally){
     Text(uploadError!!,color=text)
     TextButton(onClick={uploadAttempt++},enabled=preparingDirect==null){Text("Retry")}
     if(!pixelSharingAllowed(selectedEngine))TextButton(onClick={context.startActivity(MainActivity.settingsIntent(context))}){Text("Photo sharing settings")}
     if(selectedBitmap!=null&&DirectUploadPolicy.landingUrl(selectedEngine.name)!=null&&pixelSharingAllowed(selectedEngine)){
      OutlinedButton(onClick={uploadDirectly(selectedEngine)},enabled=preparingDirect==null){Text(if(preparingDirect==selectedEngine)"Preparing..." else "Upload directly to ${selectedEngine.getDisplayName(context)}")}
      Text("Tap the search engine's camera or upload button, then choose Use selected area.",color=text,style=MaterialTheme.typography.bodySmall,textAlign=TextAlign.Center)
     }
    }
    val needsPhotoChoice=imageSearchActive&&selectedBitmap!=null&&!selectedEngine.isNativeTextChat&&photoMode(selectedEngine)==null
    if(needsPhotoChoice&&!uploading&&preparingDirect==null&&!retiringChats)Column(Modifier.align(Alignment.Center).padding(24.dp),
     horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.spacedBy(12.dp)){
     Text("Choose how to share this selection with ${selectedEngine.getDisplayName(context)}",color=text)
     if(selectedEngine !is SearchEngine.CustomBrowser||OnlineMediaSettings.mode(context)==OnlineMediaMode.ERASE_METADATA)
      Button(onClick={
       if(lifecycle.currentState!=Lifecycle.State.RESUMED||!EngineSupport.enabled(context,selectedEngine.name))return@Button
       photoConsent.choose(selectedEngine.name,imageRevision,mediaPolicyRevision,OnlineMediaMode.ERASE_METADATA)
       onlineConsent.approve(selectedEngine.name,imageRevision);uploadAttempt++
      }){Text("Send metadata-free photo")}
     if(selectedEngine==SearchEngine.Google)OutlinedButton(onClick={
      if(lifecycle.currentState!=Lifecycle.State.RESUMED)return@OutlinedButton
      photoConsent.choose(selectedEngine.name,imageRevision,mediaPolicyRevision,OnlineMediaMode.LOCAL_DESCRIPTION)
      onlineConsent.approve(selectedEngine.name,imageRevision);uploadAttempt++
     }){Text("Send Local AI description")}
     TextButton(onClick={context.startActivity(MainActivity.settingsIntent(context))}){Text("Photo sharing settings")}
    }
    if(!needsPhotoChoice&&urls[selectedEngine]==null&&!uploading&&preparingDirect!=selectedEngine&&uploadError==null&&retirementError==null&&!retiringChats){
     val stagedRoute=preparedTextRoutes[selectedEngine]
     val awaitingSend=!selectedEngine.isNativeChat&&(stagedRoute!=null||manualOnline&&imageSearchActive&&selectedBitmap!=null)
     if(awaitingSend)Column(Modifier.align(Alignment.Center).padding(24.dp).verticalScroll(rememberScrollState()),
      horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.spacedBy(14.dp)){
      Text(if(nativeTextGoogleSent&&selectedEngine==SearchEngine.Google)"Opened in Google app" else "Ready for ${selectedEngine.getDisplayName(context)}",color=text,style=MaterialTheme.typography.titleLarge)
      if(stagedRoute!=null)Text(Uri.parse(stagedRoute).getQueryParameter("q").orEmpty(),color=text,maxLines=5,overflow=TextOverflow.Ellipsis)
      else selectedBitmap?.let{Image(it.asImageBitmap(),"Prepared screen selection",Modifier.sizeIn(maxWidth=220.dp,maxHeight=140.dp),contentScale=ContentScale.Fit)}
      Text(if(nativeTextGoogleSent&&selectedEngine==SearchEngine.Google)"Your selected text is available in the other search tabs." else if(stagedRoute!=null)"Your text stays here until you send it." else if(selectedEngine==SearchEngine.AskBrave)"Prepare the selected area for Brave AI. Tap Add image in its page, then Use selected area. No image-sharing host is used." else if(selectedEngine is SearchEngine.CustomBrowser)"Open ${selectedEngine.getDisplayName(context)}, then use its image upload control if it has one. Ripple can offer this selected area to a compatible file input. Website support and sign-in requirements vary." else "Send the selected area directly to ${selectedEngine.getDisplayName(context)}. The provider receives this selection through its upload form; no image-sharing host is used.",color=text,textAlign=TextAlign.Center)
      Button(onClick={
       if(!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)||!EngineSupport.enabled(context,selectedEngine.name))return@Button
       preparedTextRoutes.remove(selectedEngine)?.let{
         if(selectedEngine==SearchEngine.Google&&textSession?.launchNativeGoogle(context,explicitSend=true)==true){nativeTextGoogleSent=true;preparedTextRoutes[selectedEngine]=it}
         else {nativeTextGoogleSent=false;urls[selectedEngine]=it}
        }?:run{onlineConsent.approve(selectedEngine.name,imageRevision);uploadAttempt++}
      }){Text(if(nativeTextGoogleSent&&selectedEngine==SearchEngine.Google)"Open Google again" else "Send to ${selectedEngine.getDisplayName(context)}")}
     }else Text("Select an image or search text to begin",Modifier.align(Alignment.Center),color=text)
    }
    }
   }
  }
 }){
  BoxWithConstraints(Modifier.fillMaxSize()){
   val menuWindowWidth=maxWidth
   val menuWindowHeight=maxHeight
   if(screenshot!=null){
    CaptureZoomLayer(screenshot,enabled=captureSelectionEnabled&&!assistantChromeHidden){
     Image(screenshot.asImageBitmap(),null,Modifier.fillMaxSize(),contentScale=ContentScale.Fit)
     Canvas(Modifier.fillMaxSize()){
      if(studioCapture)drawRect(Color.Black.copy(alpha=studioDim))
      else{drawRect(Color.Black.copy(alpha=.05f));drawRect(Brush.verticalGradient(screenTint))}
     }
     if(!assistantChromeHidden)SelectionCanvas(screenshot,selection,accent,
      onSelected={rect->if(captureSelectionEnabled){if(selectingTextTool!=null)selectToolArea(rect)else crop(rect)}},enabled=captureSelectionEnabled)
    }
   }
   // Animate the complete padded header from a stable outer origin. Insets can
   // change when capture brings an immersive source back to visible system bars.
   if(!assistantChromeHidden)CaptureHeaderPanel(headerPosition,headerInsets.union(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom)),entrance.value,forceTop=captureHeaderConstrained){
    GlassCircle(Icons.Default.Close,if(attachToLumo!=null)"Cancel attachment" else "Close"){if(attachToLumo!=null)cancelAttachment() else onClose()}
    Spacer(Modifier.weight(1f))
    if(assistantUrl!=null)Spacer(Modifier.weight(1f))
    Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
     if(assistantUrl==null&&onGhostChange!=null)GhostOverlayControl(ghost,!sharing&&freshChatOwner==null&&!agentSwitchBusy,::changeScreenGhost)
     if(outerCaptureShareAvailable)GlassCircle(Icons.Default.Share,if(selectedBitmap==null)"Share full screen" else "Share selected image",enabled=!sharing,onClick=::shareCapture)
     Box {
     GlassCircle(Icons.Default.MoreVert,"Menu"){menuOpen=!menuOpen}
     if(menuOpen) OverlayOptionsMenu(availableWidth=menuWindowWidth,availableHeight=menuWindowHeight,
      onDismiss={menuOpen=false},onSettings={menuOpen=false;context.startActivity(MainActivity.homeIntent(context))},
      braveWebsite=urls[selectedEngine]?.let{LumoSupport.conversation(it)}?.takeIf{it.provider==ChatProvider.BRAVE}?.braveWebsite
       ?:processor?.braveWebsite?.takeIf{it.pending!=null},
      onSaveCapture=if(screenshot!=null)({saveCapture()})else null,saveCaptureEnabled=!savingCapture,
      onFindScreen=if(findOnScreenAllowed())({openFindOnScreen()})else null)
     }
    }
   }
    if(screenshot!=null&&attachToLumo==null&&!assistantChromeHidden&&toolbar.visible)CaptureToolbarPanel(toolbarPosition,headerInsets.union(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom)),entrance.value,barWidth,headerPosition,captureHeaderConstrained){
     val toolbarLayout=toolbar.layout(maxWidth.value.coerceAtLeast(0f))
     Row(Modifier.heightIn(min=CaptureActions.ACTION_HEIGHT_DP.dp),verticalAlignment=Alignment.CenterVertically){
     key(toolbar.actions,toolbar.showArrange){
     Row(Modifier.width(toolbarLayout.actionViewportDp.dp).horizontalScroll(rememberScrollState())){
      toolbar.actions.forEach{action->
      val icon=when(action){CaptureAction.SMART_SCAN->Icons.Default.Search;CaptureAction.COPY_TEXT->Icons.Default.ContentCopy
       CaptureAction.SCAN_QR->Icons.Default.QrCode;CaptureAction.TRANSLATE->Icons.Default.Translate;CaptureAction.FULLSCREEN->Icons.Default.Fullscreen
       CaptureAction.INSPECT_TEXT->Icons.Default.FindInPage;CaptureAction.COPY_TABLE->Icons.Default.TableChart;CaptureAction.FORMULA->Icons.Default.Functions}
       ActionButton(action.label,icon,toolbarLayout.actionWidthDp){
       when(action){
        CaptureAction.SMART_SCAN->startSmartScan()
        CaptureAction.COPY_TEXT->openCopyText()
        CaptureAction.SCAN_QR->{hideLocalScans();if(copyMode)hideCopy();qrMode=true}
        CaptureAction.TRANSLATE->{hideLocalScans();if(copyMode)hideCopy();if(copyManager==null||copyManager.startProcessingForExplicitTool(screenshot)){ScreenTranslator.open(context,screenshot);com.plasticbuild.ripple.data.BitmapRepository.acceptTranslation(screenshot)}}
        CaptureAction.FULLSCREEN->crop(Rect(0,0,screenshot.width,screenshot.height))
        CaptureAction.INSPECT_TEXT,CaptureAction.COPY_TABLE,CaptureAction.FORMULA->openTextTool(action)
       }
      }
     }
    }
     }
     if(toolbar.showArrange)IconButton(onClick={actionSettingsOpen=true},modifier=Modifier.width(toolbarLayout.arrangeWidthDp.dp).height(CaptureActions.ARRANGE_WIDTH_DP.dp)){Icon(Icons.Default.Tune,"Arrange capture actions",tint=text)}
     }
   }
   if(selectingTextTool!=null)Text("Circle the area for ${selectingTextTool!!.label.lowercase()}",Modifier.align(if(toolbarPosition.atTop)Alignment.BottomCenter else Alignment.TopCenter).windowInsetsPadding(headerInsets.only(WindowInsetsSides.Horizontal+(if(toolbarPosition.atTop)WindowInsetsSides.Bottom else WindowInsetsSides.Top))).padding(top=if(toolbarPosition.atTop)0.dp else if(headerPosition.atTop||captureHeaderConstrained)76.dp else 20.dp,bottom=if(!toolbarPosition.atTop)0.dp else if(!headerPosition.atTop&&!captureHeaderConstrained)84.dp else 20.dp,start=20.dp,end=20.dp).glass(24.dp).padding(16.dp),color=text)
   if(locusOpen&&screenshot!=null)LocusCaptureDialog(screenshot,onDismiss={closeFindOnScreen()},
    onSelect={rect->
     val owner=locusAssistantOwner?.get()
     val accepted=assistantUrl==null||(owner!=null&&findOnScreenAllowed(owner,acceptingResult=true))
     closeFindOnScreen()
     if(accepted)crop(rect)else Toast.makeText(context,"This assistant is not ready. Select the area again from the current chat.",Toast.LENGTH_SHORT).show()
    },onInspectText=if(copyManager==null||assistantUrl!=null)null else ({rect->
     // This path retains the original screenshot/cache. No cropped bitmap is recognized.
     val region=CaptureSaveRegion.from(rect,screenshot.width,screenshot.height)
     com.plasticbuild.ripple.data.BitmapRepository.selectCaptureRegion(screenshot,region)
     closeFindOnScreen();textTool=CaptureToolRequest(CaptureAction.INSPECT_TEXT,region.rectangle())
    }))
   textTool?.let{request->if(screenshot!=null){
    val selectAgain={textTool=null;selectingTextTool=request.action;scope.launch{sheet.bottomSheetState.hide()};Unit}
    val privateCopy=ghost || processor?.privateCapture()==true
    if(request.action==CaptureAction.FORMULA)CaptureFormulaDialog(screenshot,request.area,privateCopy,selectAgain,{textTool=null})
    else CaptureTextToolDialog(screenshot,request,copyManager,privateCopy,onSelectArea=selectAgain,onDismiss={textTool=null})
   }}
    if(actionSettingsOpen&&toolbar.showArrange)CaptureActionsDialog(actionConfiguration,onChange={updated->
    actionPreferences.edit().putString(CaptureActions.ORDER,updated.ordered.joinToString(","){it.id}).putStringSet(CaptureActions.HIDDEN,updated.hidden).apply()
   },onDismiss={actionSettingsOpen=false})
   if(attachToLumo!=null)Text("Circle an area to add to this chat",Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(20.dp).glass(24.dp).padding(16.dp),color=text)
   if(smartMode){
    Column(Modifier.align(Alignment.Center).windowInsetsPadding(WindowInsets.safeDrawing).padding(20.dp).widthIn(max=420.dp).heightIn(max=smartHeight).glass(24.dp,readingSurface=true).padding(16.dp)){
     Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.SpaceBetween){Text("SmartScan",color=text,modifier=Modifier.weight(1f));IconButton(onClick={smartMode=false;cancelSmartScan()},modifier=Modifier.size(48.dp)){Icon(Icons.Default.Close,"Close SmartScan",tint=text,modifier=Modifier.size(24.dp))}}
     Column(Modifier.weight(1f,fill=false).verticalScroll(rememberScrollState())){
     if(smartBusy)CircularProgressIndicator(color=accent)
     else if(smartError!=null){Text(smartError!!,color=text);TextButton(onClick=::startSmartScan){Text("Retry",color=text)}}
     else Column{
      if(entities.isEmpty()&&qrResults.isEmpty())Text("No links, phone numbers, email addresses or QR codes found.",color=text)
      entities.forEach { hit ->
       Row(Modifier.fillMaxWidth(), verticalAlignment=Alignment.CenterVertically) {
        TextButton(onClick={
         if(com.plasticbuild.ripple.utils.QrActions.openSmartHit(context,hit)) {
          cancelSmartScan(); smartMode=false
         } else Toast.makeText(context,"No app can open this item",Toast.LENGTH_SHORT).show()
        }, modifier=Modifier.weight(1f).heightIn(min=48.dp)) {
         Text(hit.text,modifier=Modifier.fillMaxWidth(),maxLines=2,overflow=TextOverflow.Ellipsis,color=text)
        }
        IconButton(onClick={CaptureClipboard.copyCode(context,"Text",hit.text,context.getString(com.plasticbuild.ripple.R.string.toast_copied))},
            modifier=Modifier.size(48.dp)) {
         Icon(Icons.Default.ContentCopy,"Copy "+hit.text,tint=text,modifier=Modifier.size(22.dp))
        }
       }
      }
      if(qrResults.isNotEmpty())TextButton(onClick={cancelSmartScan();smartMode=false;qrMode=true}){Text("View QR codes (${qrResults.size})",color=text)}
     }
     backgroundLumoUrl?.takeIf{urls[backgroundEngine]==it}?.let{analysisUrl->
      TextButton(onClick={cancelSmartScan();smartMode=false;initialEngineState=CaptureInitialEngineSelection.State.READY;selectedEngine=backgroundEngine;if(backgroundEngine !in visited)visited.add(backgroundEngine);scope.launch{sheet.bottomSheetState.expand()}}){Text("View ${LumoSupport.conversation(analysisUrl)?.provider?.title?:"AI"} analysis",color=text)}
     }
     }
    }
   }
   if(qrMode){
    QrCodeResultSheet(context,selectedBitmap?:screenshot,{qrMode=false},if(selectedBitmap==null)qrResults else emptyList(),modifier=Modifier.align(Alignment.Center).padding(20.dp).widthIn(max=420.dp))
   }
   if(copyMode&&copyManager!=null)AndroidView(factory={copyManager.getOverlayView{hideCopy()}},modifier=Modifier.fillMaxSize().zIndex(10f))
  }
 }
 processor?.let{BraveWebsiteHost(it.braveWebsite,Modifier.fillMaxSize())}
 onlinePreloads[SearchEngine.AskBrave]?.let{url->LumoSupport.conversation(url)?.let{chat->
  if(!chat.isUnseenPreload()||preloadEnabled&&resultsExpanded&&!typing&&lifecycleState==Lifecycle.State.RESUMED&&!manualOnline)
   BraveWebsiteHost(chat.braveWebsite,Modifier.fillMaxSize())
 }}
 backgroundLumoUrl?.let{LumoSupport.conversation(it)}?.let{BraveWebsiteHost(it.braveWebsite,Modifier.fillMaxSize())}
 OverlayHazeLayer(Modifier.fillMaxSize(),session=remember(effectStart){CaptureEffectSession(effectStart)},
  isAssistant=assistantUrl!=null,active=screenshot!=null||assistantUrl!=null)
 pendingAgentSwitch?.let{request->
  val target=SearchEngine.fromName(request.targetEngine)
  val current=request.current(urls[selectedEngine],selectedEngine.name,imageRevision)&&lifecycleState==Lifecycle.State.RESUMED&&!agentSwitchBusy&&target in engines
  val blocked=blockedAgentChoice(request)
  val preview=runCatching{request.nativeHold?.let{it.owner.previewAgentSwitch(it).history}?:request.googleHold?.let{it.owner.previewForSwitch(it).history}}.getOrNull()
  key(request){ChatTransferDialog(title="Switch to ${target?.getDisplayName(context)?:request.targetEngine}?",
   explanation=blocked?:if(target?.isNativeTextChat==true||target==SearchEngine.Google)"Slide to send this conversation and accepted queued messages to the selected agent. New chat opens only the original screen selection with that agent's usual prompt; pending messages stay in the original chat."
    else "New chat opens the original screen selection in this search engine. This engine cannot continue a chat transcript.",
   canContinue=current&&blocked==null&&(target?.isNativeTextChat==true||target==SearchEngine.Google),canStartNew=current&&blocked==null,
   onDismiss={dismissAgentChoice(resume=true)},onContinue={applyAgentSwitch(true)},onNewChat={applyAgentSwitch(false)},
   previewHistory=preview,onReviewedContinue={applyAgentSwitch(true,it)},
   requiredAttachmentMessageId=request.nativeHold?.owner?.screenSeedMessageId)}
 }
 }
 }
}

@Composable
internal fun Modifier.glass(radius:androidx.compose.ui.unit.Dp,readingSurface:Boolean=false,clearAssistantSurface:Boolean=false):Modifier {
 val context=LocalContext.current
 if(clearAssistantSurface)return clip(interfaceShape(radius)).captureChrome(radius, compact=false)
 if(LocalInterfaceTheme.current!=ThemeStyle.CLASSIC)return capturePanelBackdrop(radius).interfaceSurface(radius,
  if(readingSurface)InterfaceProminence.PANEL else InterfaceProminence.CONTROL,clearBackdrop=clearAssistantSurface)
 val shape=RoundedCornerShape(radius)
 val colors=if(readingSurface)listOf(Color(ThemeSupport.glassTop(context)).copy(alpha=.94f),Color(ThemeSupport.copyGlass(context)).copy(alpha=.92f),Color(ThemeSupport.glassBottom(context)).copy(alpha=.90f))
  else listOf(Color(ThemeSupport.glassTop(context)),Color(ThemeSupport.copyGlass(context)),Color(ThemeSupport.glassBottom(context)))
 return capturePanelBackdrop(radius).clip(shape).background(Brush.linearGradient(colors)).border(1.dp,Color(ThemeSupport.glassOutline(context)),shape)
}
@Composable
private fun GlassCircle(icon:ImageVector,label:String,enabled:Boolean=true,onClick:()->Unit){
 CaptureIconControl(icon,label,enabled=enabled,onClick=onClick)
}
@Composable
private fun RowScope.ActionButton(label:String,icon:ImageVector,widthDp:Float,onClick:()->Unit){
 val context=LocalContext.current
 val classic = LocalInterfaceTheme.current == ThemeStyle.CLASSIC
 val interaction = remember { MutableInteractionSource() }
 val pressed by interaction.collectIsPressedAsState()
 val motion = LocalInterfaceAnimations.current
 val emphasis = animateFloatAsState(
     if (pressed) 1f else 0f,
     animationSpec = if (motion) tween(if (pressed) 75 else 155, easing = FastOutSlowInEasing) else snap(),
     label = "Capture action press"
 )
 val ink = Color(ThemeSupport.text(context))
 // Keep the whole slot tappable. Animate only the icon and its tonal backing.
 Column(
     Modifier.width(widthDp.dp).heightIn(min = CaptureActions.ACTION_HEIGHT_DP.dp)
         .clip(if (classic) RoundedCornerShape(16.dp) else interfaceShape(16.dp))
         .clickable(interactionSource = interaction, indication = LocalIndication.current,
             role = androidx.compose.ui.semantics.Role.Button) {
             FeedbackHaptics.onToolbarPress(context)
             onClick()
         }.padding(vertical = 4.dp),
     horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center
 ) {
     Box(Modifier.height(30.dp).width(46.dp), contentAlignment = Alignment.Center) {
         if (!classic) Box(Modifier.matchParentSize().graphicsLayer {
             alpha = emphasis.value * .12f
         }.background(ink, interfaceShape(15.dp)))
         Icon(icon, contentDescription = null, tint = ink, modifier = Modifier.size(24.dp).graphicsLayer {
             val scale = if (motion) 1f - .10f * emphasis.value else 1f
             scaleX = scale
             scaleY = scale
         })
     }
     Spacer(Modifier.height(4.dp))
     Box(Modifier.fillMaxWidth().heightIn(min=18.dp),contentAlignment=Alignment.Center){
         Text(label,color=ink,style=TextStyle(fontSize=CaptureActions.LABEL_SIZE_SP.sp,lineHeight=14.sp,
             fontWeight = if (classic) androidx.compose.ui.text.font.FontWeight.Normal else androidx.compose.ui.text.font.FontWeight.Medium,
             platformStyle=PlatformTextStyle(includeFontPadding=false)),textAlign=TextAlign.Center,maxLines=1,overflow=TextOverflow.Ellipsis)
     }
 }
}

// The stock Material chevron is only 7.4dp tall. Keep the arrow as visibly tall
// and wide as Close (5..19 on both axes), with the same centered touch target.
private val BrowserHeaderChevronDown = browserHeaderChevron(false)
private val BrowserHeaderChevronUp = browserHeaderChevron(true)

private fun browserHeaderChevron(up: Boolean): ImageVector = ImageVector.Builder(
 name = if (up) "ExpandBrowser" else "CollapseBrowser",
 defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f
).apply {
 path(fill = null, stroke = SolidColor(Color.Black), strokeLineWidth = 2f,
      strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
  moveTo(6f, if (up) 18f else 6f)
  lineTo(12f, if (up) 6f else 18f)
  lineTo(18f, if (up) 18f else 6f)
 }
}.build()
