package com.plasticbuild.ripple

import org.json.JSONObject

/** Optional app-owned document marker; default callers retain the exact existing public reader script. */
internal object BraveWebsiteDocumentGuard {
    fun script(expected: String, purpose: BraveWebsitePurpose, marker: String? = null): String {
        val base = BraveWebsiteContract.readerScript(expected, purpose)
        return if (marker == null) base else "(()=>{const key=${JSONObject.quote(marker)};" +
            "if(!Object.prototype.hasOwnProperty.call(document,key)||document[key]!==true)return {state:'refused',reason:'page_origin'};" +
            "return " + base + ";})()"
    }
}
