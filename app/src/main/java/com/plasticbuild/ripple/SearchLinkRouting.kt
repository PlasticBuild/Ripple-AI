package com.plasticbuild.ripple

import java.net.URI
import java.util.Locale
import android.content.Intent
import android.net.Uri

/** Keep provider controls in place and open user-selected destinations in a retained child panel. */
internal object SearchLinkRouting {
    enum class Action { EMBED, OPEN_RESULT, BLOCK }
    private val googleCountryHost=Regex("(?:www\\.)?google\\.(?:[a-z]{2}|co\\.[a-z]{2}|com\\.[a-z]{2})")
    private fun uri(url:String?):URI?=try{URI(url?:"")}catch(_:Exception){null}
    fun browserDestination(raw:String):String {
        fun web(value:String?):String? = value?.takeIf {
            val parsed=Uri.parse(it)
            parsed.scheme in setOf("https","http")&&!parsed.host.isNullOrEmpty()&&parsed.userInfo==null
        }
        var value=raw
        if(raw.startsWith("intent:",true)){
            value=try{val intent=Intent.parseUri(raw,Intent.URI_INTENT_SCHEME)
                web(intent.getStringExtra("browser_fallback_url"))?:web(intent.dataString)?:return raw
            }catch(_:Exception){return raw}
        }
        val parsed=Uri.parse(value)
        val host=parsed.host.orEmpty().lowercase(Locale.ROOT)
        if((host in setOf("google.com","www.google.com")||host.matches(googleCountryHost))&&parsed.path=="/url"){
            return web(parsed.getQueryParameter("url"))?:web(parsed.getQueryParameter("q"))?:value
        }
        return value
    }
    fun opensResult(engine:String,url:String):Boolean {
        if(engine !in setOf("Google","Bing"))return false
        val target=uri(url)?:return false
        if(target.scheme?.lowercase(Locale.ROOT) !in setOf("http","https"))return false
        // URI.host can be null for an internationalized host; it is not an internal search host.
        val host=target.host?.lowercase(Locale.ROOT)?:return true
        val path=target.path.orEmpty().lowercase(Locale.ROOT)
        if(target.userInfo!=null)return true
        return when(engine){
            "Google" -> {
                val google=host in setOf("google.com","www.google.com","lens.google.com")||host.matches(googleCountryHost)
                if(google)path=="/url"||path.startsWith("/aclk") else host !in setOf("accounts.google.com","consent.google.com","recaptcha.google.com","recaptcha.net","www.recaptcha.net")
            }
            "Bing" -> if(host in setOf("bing.com","www.bing.com","cn.bing.com"))path.startsWith("/ck/")||path.startsWith("/aclick") else host!="login.live.com"
            else -> false
        }
    }
    fun action(engine:String,url:String,mainFrame:Boolean,visible:Boolean,gesture:Boolean,popupAuthorized:Boolean,method:String,child:Boolean=false):Action {
        // Once opened, a destination owns its ordinary redirects, forms and history.
        if(child)return Action.EMBED
        if(!mainFrame||!opensResult(engine,url))return Action.EMBED
        return if(visible&&(gesture||popupAuthorized)&&method.equals("GET",ignoreCase=true))Action.OPEN_RESULT else Action.BLOCK
    }
}
