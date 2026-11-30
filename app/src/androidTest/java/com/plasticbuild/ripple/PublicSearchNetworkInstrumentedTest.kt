package com.plasticbuild.ripple

import android.util.Log
import android.content.Context
import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/** Explicitly opt in with -e ripplePublicSearchNetwork true. These public,
 * synthetic questions use no accounts or user data. A blocked service is a
 * recorded external failure, never evidence that source retrieval succeeded.
 */
@RunWith(AndroidJUnit4::class)
class PublicSearchNetworkInstrumentedTest {
    @Test fun braveSearchAndPageReadingUsesActualDeviceNetwork() = checkSource(OnlineSource.BRAVE)
    @Test fun duckDuckGoSearchAndPageReadingUsesActualDeviceNetwork() = checkSource(OnlineSource.DUCKDUCKGO)

    private fun checkSource(source: OnlineSource) = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("ripplePublicSearchNetwork") == "true")
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val prefix = "public-search-test-${UUID.randomUUID()}-"
        val names = mutableSetOf<String>()
        val app = object : ContextWrapper(base) {
            override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences {
                val isolated = prefix + name; names += isolated
                return base.getSharedPreferences(isolated, Context.MODE_PRIVATE)
            }
        }
        try {
            ChatRoutingSettings.setLocalOnly(app, false)
            OnlineSourceSettings.setEnabled(app, OnlineSource.BRAVE, true)
            OnlineSourceSettings.setEnabled(app, OnlineSource.DUCKDUCKGO, true)
                val report = OnlineSourceSearch.lookup(app, "Android official documentation", source)
                val observed = "${source.title}: ${report.summary()}; ${report.pages.map { it.url + ": " + (it.failure ?: "read ${it.text.length} chars") }}"
                Log.i("RipplePublicSearch", observed)
                InstrumentationRegistry.getInstrumentation().sendStatus(0, android.os.Bundle().apply { putString("stream", "PUBLIC_SEARCH $observed\n") })
                assertEquals(listOf(source), report.attempts.map { it.source })
                assertTrue("${source.title} actual search was unavailable: ${report.summary()}", report.results.isNotEmpty())
                assertTrue(report.pages.size <= OnlineSourceSearch.MAX_PAGES)
                assertTrue("${source.title} returned leads but no readable page: ${report.summary()}", report.pages.any { it.text.isNotBlank() })
        } finally { names.forEach { base.deleteSharedPreferences(it) } }
    }
}
