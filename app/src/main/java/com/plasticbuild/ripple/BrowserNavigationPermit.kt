package com.plasticbuild.ripple

import android.os.SystemClock

/** One user interaction can authorize one delayed/scripted result navigation, for at most five seconds. */
internal class BrowserNavigationPermit(private val clock:()->Long={SystemClock.elapsedRealtime()}) {
    private var until=Long.MIN_VALUE
    private var lastUrl:String?=null
    private var lastClaim=Long.MIN_VALUE
    @Synchronized fun arm(){until=clock()+5000}
    @Synchronized fun clear(){until=Long.MIN_VALUE}
    @Synchronized fun available():Boolean=clock()<=until
    @Synchronized fun claim(url:String,gesture:Boolean):Boolean {
        val now=clock()
        if(lastUrl==url&&now-lastClaim in 0..1200)return false
        if(!gesture&&now>until)return false
        until=Long.MIN_VALUE;lastUrl=url;lastClaim=now;return true
    }
}
