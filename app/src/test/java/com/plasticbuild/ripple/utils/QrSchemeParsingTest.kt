package com.plasticbuild.ripple.utils

import android.content.Intent
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class QrSchemeParsingTest {
    @Test fun uppercaseAndMixedCasePhonePrefixesAreRemovedBeforeDialAndSms() {
        listOf("tel:", "TEL:", "TeL:").forEach { prefix ->
            val phone = QrScanner.parseResult("$prefix +12025550123 ") as QrResult.Phone
            assertEquals("+12025550123", phone.number)
            val dial = requireNotNull(QrActions.createIntent("tel:${phone.number}"))
            val sms = requireNotNull(QrActions.createIntent("sms:${phone.number}"))
            assertEquals(Intent.ACTION_DIAL, dial.action)
            assertEquals("tel:+12025550123", dial.dataString)
            assertEquals(Intent.ACTION_SENDTO, sms.action)
            assertEquals("sms:+12025550123", sms.dataString)
        }
    }

    @Test fun uppercaseGeoCoordinatesStillBecomeTheSameMapResult() {
        val expected = QrResult.GeoPoint(41.0082, 28.9784)
        listOf("geo:", "GEO:", "GeO:").forEach { prefix ->
            assertEquals(expected, QrScanner.parseResult("${prefix}41.0082,28.9784?q=Istanbul"))
        }
    }

    @Test fun webDisplayRemovesOnlyTheRecognizedPrefixAndPreservesCaseAndRawAddress() {
        listOf("http://", "HTTP://", "hTtPs://").forEach { prefix ->
            val raw = "${prefix}Example.COM/Case?x=%2B/"
            val parsed = QrScanner.parseResult(raw) as QrResult.Url
            assertEquals(raw, parsed.url)
            assertEquals("Example.COM/Case?x=%2B", parsed.displayUrl)
        }
    }

    @Test fun unrelatedQrTypesAndMalformedGeoKeepTheirPriorParsing() {
        assertEquals(QrResult.PlainText("GEO:not,coordinates"), QrScanner.parseResult("GEO:not,coordinates"))
        assertEquals(QrResult.PlainText("ordinary text"), QrScanner.parseResult("ordinary text"))
        assertEquals(QrResult.Product("1234567890123"), QrScanner.parseResult("1234567890123"))
        assertEquals(QrResult.WiFi("Network", "secret", "WPA"), QrScanner.parseResult("WIFI:S:Network;P:secret;T:WPA;;"))
    }
}
