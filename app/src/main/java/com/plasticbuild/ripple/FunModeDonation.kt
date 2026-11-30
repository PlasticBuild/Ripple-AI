package com.plasticbuild.ripple

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent

internal object FunModeDonation {
    const val JJ_VENMO_URL = "https://venmo.com/u/James-Carmichael-55"
    /** The JJ choice applies only to its tip popup; Support Ripple keeps its owner portal. */
    fun destination(context: Context, forTip: Boolean = false) = DonationView.destination(
        if (forTip && FunModePreferences.jjVenmo(context)) JJ_VENMO_URL else context.getString(R.string.donation_url))
    fun available(context: Context, forTip: Boolean = false): Boolean = destination(context, forTip) != null

    fun open(context: Context, forTip: Boolean = false): Boolean {
        val link = destination(context, forTip) ?: return false
        val intent = Intent(Intent.ACTION_VIEW, link).addCategory(Intent.CATEGORY_BROWSABLE)
        if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try { context.startActivity(intent); true }
            catch (_: ActivityNotFoundException) { false }
            catch (_: SecurityException) { false }
    }
}
