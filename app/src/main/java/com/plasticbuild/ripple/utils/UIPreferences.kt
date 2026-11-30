package com.plasticbuild.ripple.utils
import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import com.plasticbuild.ripple.ThemeSupport
class UIPreferences(context: Context) {
 private val app=context.applicationContext
 private val prefs=app.getSharedPreferences("ui_prefs",Context.MODE_PRIVATE)
 fun observeUseGoogleLensOnly(): Flow<Boolean> = callbackFlow {
  val listener=SharedPreferences.OnSharedPreferenceChangeListener{_,key->if(key=="use_google_lens_only")trySend(isUseGoogleLensOnly())}
  prefs.registerOnSharedPreferenceChangeListener(listener)
  trySend(isUseGoogleLensOnly())
  awaitClose{prefs.unregisterOnSharedPreferenceChangeListener(listener)}
 }.distinctUntilChanged()
 fun isUseGoogleLensOnly()=prefs.getBoolean("use_google_lens_only",false)
 fun setUseGoogleLensOnly(enabled: Boolean){prefs.edit().putBoolean("use_google_lens_only",enabled).apply()}
 fun getSearchEngineOrder(): String?=prefs.getString("search_engine_order",null)
 fun setSearchEngineOrder(order: String){prefs.edit().putString("search_engine_order",order).apply()}
 fun isDarkMode()=ThemeSupport.isDark(app)
 fun isDesktopMode()=false
 fun isShowGradientBorder()=false
 fun isShowFriendlyMessages()=false
 fun setDarkMode(@Suppress("UNUSED_PARAMETER") enabled:Boolean){}
 fun setDesktopMode(@Suppress("UNUSED_PARAMETER") enabled:Boolean){}
 fun setShowGradientBorder(@Suppress("UNUSED_PARAMETER") enabled:Boolean){}
 fun setShowFriendlyMessages(@Suppress("UNUSED_PARAMETER") enabled:Boolean){}
}
