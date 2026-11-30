package com.plasticbuild.ripple

import android.net.Uri

/** Reimport the crop in the browser's own cookie jar instead of exporting a WebView session ID. */
internal object GoogleBrowserHandoff {
    fun portableUrl(startUrl:String,currentUrl:String):String {
        if(SearchPageStyle.provider(currentUrl)!="google")return currentUrl
        val current=Uri.parse(currentUrl)
        val resultPage=if(current.host=="lens.google.com")current.path in setOf("/","/search","/uploadbyurl")||current.path.orEmpty().startsWith("/v3/") else current.path in setOf("/search","/searchbyimage")
        if(!resultPage)return currentUrl
        if(SearchPageStyle.isChallenge(currentUrl))return currentUrl
        return if(GoogleImageRoute.imageUrl(startUrl)!=null)startUrl else currentUrl
    }
}
