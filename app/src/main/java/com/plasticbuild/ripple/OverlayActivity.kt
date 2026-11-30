package com.plasticbuild.ripple
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.core.view.doOnPreDraw
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.compose.runtime.mutableStateOf
import com.plasticbuild.ripple.data.BitmapRepository
import com.plasticbuild.ripple.ui.RippleCaptureScreen
import com.plasticbuild.ripple.ui.components.CopyTextOverlayManager
import com.plasticbuild.ripple.ui.theme.RippleTheme
import com.plasticbuild.ripple.LumoSupport
import com.plasticbuild.ripple.ThemeSupport
import com.plasticbuild.ripple.FeedbackHaptics
import com.plasticbuild.ripple.OverlayNavigation
class OverlayActivity : ComponentActivity() {
 companion object {
  private var visibleOwner=java.lang.ref.WeakReference<OverlayActivity>(null)
  val visible:Boolean get()=visibleOwner.get()?.let{!it.isFinishing&&!it.isDestroyed}==true
 }
 private fun clearVisibility(){if(visibleOwner.get()===this)visibleOwner.clear()}
 private val screenshot=mutableStateOf<Bitmap?>(null)
 private val manager=mutableStateOf<CopyTextOverlayManager?>(null)
 private val modeOverride=mutableStateOf<Boolean?>(null)
 private val homeLumoTarget=mutableStateOf<String?>(null)
 private val captureAlreadyVisible=mutableStateOf(false)
 private var screenDismissal:com.plasticbuild.ripple.ScreenSessionDismissal?=null
 private var imeHandoff:com.plasticbuild.ripple.CaptureImeHandoff?=null
 private var ownsCapture=false
 private var captureLaunchToken:String?=null
 private var ownedCaptureBitmap:Bitmap?=null
 private fun claimCapture(intent:Intent):Boolean {
  val capture=BitmapRepository.getScreenshot()?:return false
  val token=intent.getStringExtra(CaptureLaunchAcknowledgement.EXTRA_TOKEN)
  if(token!=null&&!RippleAccessibilityService.acknowledgeCaptureLaunch(token))return false
  if(token==null)RippleAccessibilityService.retireReplacedCaptureLaunch(capture)
  captureLaunchToken=token;ownedCaptureBitmap=capture;ownsCapture=true;return true
 }
 private fun currentCaptureOwner()=ownsCapture&&ownedCaptureBitmap!=null&&ownedCaptureBitmap===BitmapRepository.getScreenshot()
 private fun armImeHandoff(){
  imeHandoff?.close()
  imeHandoff=com.plasticbuild.ripple.CaptureImeHandoff(window,
   onReady={if(currentCaptureOwner())RippleAccessibilityService.dismissCapturePreview(captureLaunchToken,ownedCaptureBitmap)},
   onBlocked={
    android.widget.Toast.makeText(this,"The keyboard could not close. Try opening Circle to Search again.",android.widget.Toast.LENGTH_LONG).show()
    closeLockedSession()
   }).also{it.start();it.onWindowFocusChanged(window.decorView.hasWindowFocus())}
 }
 override fun onCreate(savedInstanceState:Bundle?){
  super.onCreate(savedInstanceState)
  // A delayed/denied launch must not take a newer capture's bitmap or preview.
  if(!claimCapture(intent)){finish();return}
  armImeHandoff();enableEdgeToEdge()
  // The frozen capture already contains its status bar. Avoid a second live
  // clock and an opaque cover strip above it.
  WindowCompat.getInsetsController(window,window.decorView).apply {
   systemBarsBehavior=WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
   hide(WindowInsetsCompat.Type.statusBars())
  }
  screenDismissal=com.plasticbuild.ripple.ScreenSessionDismissal(this,Runnable{closeLockedSession()})
  if(screenDismissal?.check()==false)return
  com.plasticbuild.ripple.OverlayNavigation.opened(this)
  RippleAccessibilityService.setCaptureVisible(true)
  window.setBackgroundDrawableResource(android.R.color.transparent)
  window.addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN)
  ThemeSupport.initialize(this);loadCapture(intent)
  if(isFinishing)return
  setContent{RippleTheme{RippleCaptureScreen(screenshot=screenshot.value,onClose={OverlayNavigation.close(this)},searchModeOverride=modeOverride.value,copyTextManager=manager.value,homeLumoTarget=homeLumoTarget.value,captureAlreadyVisible=captureAlreadyVisible.value,
   captureEffectStartUptime=BitmapRepository.getCaptureStartedAt(screenshot.value),onCaptureGhostChange=::changeCaptureGhost,
   onCaptureFreshChat=::freshCaptureChat)}}
  handoverHeldPreview()
  if(savedInstanceState==null&&!captureAlreadyVisible.value)FeedbackHaptics.onActivation(this)
 }
 private fun loadCapture(intent:Intent){
  captureAlreadyVisible.value=intent.getBooleanExtra(OverlayNavigation.EXTRA_VISIBLE_HOLD,false)
  manager.value?.release()
  screenshot.value=BitmapRepository.getScreenshot()
  modeOverride.value=if(intent.hasExtra("EXTRA_SEARCH_MODE_OVERRIDE"))intent.getBooleanExtra("EXTRA_SEARCH_MODE_OVERRIDE",false) else null
  homeLumoTarget.value=com.plasticbuild.ripple.HomeScreenSelection.target(intent)
  if(intent.hasExtra(com.plasticbuild.ripple.HomeScreenSelection.EXTRA_HOME_LUMO) && homeLumoTarget.value==null){
   // A canceled/replaced/process-dead attachment must never become a normal
   // capture session, where online processing could be enabled.
   manager.value=null;screenshot.value=null
   RippleAccessibilityService.setCopyTextManager(null)
   finish();return
  }
  manager.value=if(homeLumoTarget.value!=null)null else CopyTextOverlayManager(this,screenshot.value,
   localOnly=BitmapRepository.captureGhost(screenshot.value)?:com.plasticbuild.ripple.GhostPreferences.keepOn(this),
   passivePreparation=!BitmapRepository.passivePreparationSuppressed(screenshot.value)).apply { prepareText() }
  RippleAccessibilityService.setCopyTextManager(manager.value)
 }
 private fun handoverHeldPreview(){
  // CaptureImeHandoff releases the above-IME cover after the source keyboard's
  // real visibility and animation have both settled, rather than first layout.
  imeHandoff?.onWindowFocusChanged(window.decorView.hasWindowFocus())
 }
 private fun changeCaptureGhost(enabled:Boolean){
  if(!currentCaptureOwner())return
  BitmapRepository.setGhost(screenshot.value,enabled)
  // Revoke the old screen-processing owner before the new privacy UI appears.
  manager.value?.release()
  com.plasticbuild.ripple.ScreenTranslator.releasePrepared()
  manager.value=CopyTextOverlayManager(this,screenshot.value,localOnly=enabled,
   passivePreparation=!BitmapRepository.passivePreparationSuppressed(screenshot.value)).apply{prepareText()}
  RippleAccessibilityService.setCopyTextManager(manager.value)
 }
 private fun freshCaptureChat(expected:Bitmap?,ghost:Boolean):Boolean {
  if(!currentCaptureOwner()||expected==null||expected!==screenshot.value)return false
  // Suppression belongs to this bitmap across privacy keys and Activity reloads.
  // A normal fresh chat is not permission to process its previous private screen.
  if(!BitmapRepository.suppressPassivePreparation(expected))return false
  BitmapRepository.setGhost(expected,ghost)
  manager.value?.release()
  com.plasticbuild.ripple.ScreenTranslator.releasePrepared()
  manager.value=CopyTextOverlayManager(this,expected,localOnly=ghost,passivePreparation=false).apply{prepareText()}
  RippleAccessibilityService.setCopyTextManager(manager.value)
  return true
 }
 private fun closeLockedSession(){
  if(!currentCaptureOwner()){finish();return}
  clearVisibility()
  // Keep the native cover until this failed/locked capture is destroyed.
  // Removing it here could expose controls while the keyboard is still closing.
  manager.value?.release();manager.value=null
  RippleAccessibilityService.setCopyTextManager(null)
  com.plasticbuild.ripple.HomeScreenSelection.cancelSelection(homeLumoTarget.value)
  if(captureLaunchToken==null)RippleAccessibilityService.dismissCapturePreview(null,ownedCaptureBitmap)
  LumoSupport.endSession();com.plasticbuild.ripple.ScreenTranslator.releasePrepared();BitmapRepository.clear();screenshot.value=null
  OverlayNavigation.closed(this);RippleAccessibilityService.setCaptureVisible(false)
  OverlayNavigation.close(this)
 }
 override fun onNewIntent(intent:Intent){
  super.onNewIntent(intent)
  if(screenDismissal?.check()==false||!claimCapture(intent))return
  // A held preview temporarily owns navigation without an Activity. singleTask
  // reuse skips onCreate, so adopt the accepted capture before loading it.
  OverlayNavigation.opened(this)
  RippleAccessibilityService.setCaptureVisible(true)
  setIntent(intent);armImeHandoff();LumoSupport.endSession();loadCapture(intent);handoverHeldPreview()
  if(!captureAlreadyVisible.value)FeedbackHaptics.onActivation(this)
 }
 override fun onWindowFocusChanged(hasFocus:Boolean){super.onWindowFocusChanged(hasFocus);imeHandoff?.onWindowFocusChanged(hasFocus)}
 override fun onResume(){super.onResume();if(screenDismissal?.check()==false||isFinishing||!currentCaptureOwner())return;visibleOwner=java.lang.ref.WeakReference(this);OverlayNavigation.resumed(this);RippleAccessibilityService.setCaptureVisible(true);manager.value?.processing?.refreshNetwork()}
 override fun onPause(){screenDismissal?.check();clearVisibility();if(currentCaptureOwner())RippleAccessibilityService.setCaptureVisible(false);super.onPause()}
 override fun onStop(){super.onStop();if(currentCaptureOwner())RippleAccessibilityService.setCaptureVisible(false)}
 override fun onDestroy(){
  if(!ownsCapture){super.onDestroy();return}
  imeHandoff?.close();imeHandoff=null
  clearVisibility()
  screenDismissal?.close();screenDismissal=null
  // Bitmap identity owns global state. A token alone must not clear a saved
  // snapshot that replaced it. Locked close may release only its exact cover.
  val currentOwner=currentCaptureOwner()
  if(isFinishing)RippleAccessibilityService.dismissCapturePreview(captureLaunchToken,ownedCaptureBitmap)
  if(currentOwner){com.plasticbuild.ripple.OverlayNavigation.closed(this);RippleAccessibilityService.setCaptureVisible(false)}
  manager.value?.release();manager.value=null
  if(currentOwner)RippleAccessibilityService.setCopyTextManager(null)
  if(isFinishing&&currentOwner){com.plasticbuild.ripple.HomeScreenSelection.cancelSelection(homeLumoTarget.value);LumoSupport.endSession();BitmapRepository.finishCapture(screenshot.value);BitmapRepository.clear()}
  if(isFinishing)captureLaunchToken?.let{RippleAccessibilityService.releaseCaptureLaunch(it)}
  screenshot.value=null;ownedCaptureBitmap=null
  super.onDestroy()
 }
}
