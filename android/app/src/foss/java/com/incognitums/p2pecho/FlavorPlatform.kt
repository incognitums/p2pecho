package com.incognitums.p2pecho

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings

object FlavorPlatform {
    const val IS_PLAY_FLAVOR: Boolean = false

    fun distributionLabel(): String = AppLang.tr(
        "ช่องทางติดตั้ง: GitHub APK (FOSS)",
        "Channel: GitHub APK (FOSS)",
    )

    fun tryDirectBatteryOptimizationPrompt(activity: Activity): Boolean {
        return try {
            val directPrompt = Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:${activity.packageName}"),
            )
            activity.startActivity(directPrompt)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun openStoreListing(context: Context): Boolean = false
}
