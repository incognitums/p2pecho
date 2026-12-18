package com.incognitums.p2pecho

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri

object FlavorPlatform {
    const val IS_PLAY_FLAVOR: Boolean = true

    fun distributionLabel(): String = AppLang.tr(
        "ช่องทางติดตั้ง: Google Play",
        "Channel: Google Play",
    )

    fun tryDirectBatteryOptimizationPrompt(activity: Activity): Boolean = false

    fun openStoreListing(context: Context): Boolean {
        val pkg = context.packageName
        return try {
            val marketIntent = Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$pkg")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(marketIntent)
            true
        } catch (_: Exception) {
            try {
                val webIntent = Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("https://play.google.com/store/apps/details?id=$pkg"),
                ).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(webIntent)
                true
            } catch (_: Exception) {
                false
            }
        }
    }
}
