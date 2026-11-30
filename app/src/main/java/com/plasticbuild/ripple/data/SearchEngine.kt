package com.plasticbuild.ripple.data

import com.plasticbuild.ripple.AskBraveBrowser
import android.content.Context
import com.plasticbuild.ripple.R
import com.plasticbuild.ripple.EngineSupport
/** Display names resolve legacy aliases; EngineSupport preserves stable preference keys. */
sealed class SearchEngine(val name: String,val displayNameRes: Int) {
 object Google : SearchEngine("Google",R.string.engine_google)
 // Retained for legacy serialized/test identities only; never offered or resolved as a new destination.
 object TinEye : SearchEngine("TinEye",R.string.engine_tineye)
 object Bing : SearchEngine("Bing",R.string.engine_bing)
 object AskBrave : SearchEngine(AskBraveBrowser.NAME,0)
 object Lumo : SearchEngine("Lumo",0)
 object DuckAi : SearchEngine("Duck.ai",0)
 object LocalAI : SearchEngine("Local AI",0)
 data class Custom(val providerId: String) : SearchEngine(providerId,0) {
  init { require(com.plasticbuild.ripple.CaptureProviderRoutes.isCustomId(providerId)) }
 }
 data class CustomBrowser(val engineId: String) : SearchEngine(engineId,0) {
  init { require(com.plasticbuild.ripple.CustomBrowserEngines.isId(engineId)) }
 }
 fun getDisplayName(context: Context): String = if(this is CustomBrowser) com.plasticbuild.ripple.CustomBrowserEngines.label(engineId)
  else if(this is Custom) com.plasticbuild.ripple.CaptureProviderRoutes.label(providerId)
  else if(this==Google) EngineSupport.label(name)
  else if(displayNameRes==0) name else context.getString(displayNameRes)
 companion object {
  // An engine object may initialize its superclass before its own INSTANCE is
  // assigned. Building this list in the superclass initializer caches that null
  // permanently when, for example, the assistant touches LocalAI first.
  private val all: List<SearchEngine> by lazy { listOf(LocalAI,AskBrave,Lumo,Google,DuckAi) }
  fun values(): List<SearchEngine> = all
  fun fromName(name: String): SearchEngine? = all.firstOrNull{it.name==EngineSupport.displayName(name)}
   ?: name.takeIf(com.plasticbuild.ripple.CaptureProviderRoutes::isCustomId)?.let(::Custom)
   ?: name.takeIf { com.plasticbuild.ripple.CustomBrowserEngines.find(it) != null }?.let(::CustomBrowser)
  fun ordered(context: Context,enabledOnly: Boolean=true): List<SearchEngine> {
   val ordered=EngineSupport.orderedNames(context).mapNotNull{fromName(it)}
   return if(enabledOnly) ordered.filter{EngineSupport.enabled(context,it.name)} else ordered
  }
 }
}
val SearchEngine.isDirectUpload: Boolean get() = isNativeChat || this==SearchEngine.DuckAi || this is SearchEngine.Custom || this is SearchEngine.CustomBrowser
/** Native image assistants never require a public image-host upload. */
val SearchEngine.isNativeChat: Boolean get() = this==SearchEngine.Lumo || this==SearchEngine.LocalAI
/** Website agents share Ripple's native transcript and retain their own upload/consent rules. */
val SearchEngine.isNativeTextChat: Boolean get() = isNativeChat || this==SearchEngine.AskBrave || this==SearchEngine.DuckAi || this is SearchEngine.Custom
