package com.phairplay.util

import android.content.Context
import android.content.Intent
import android.provider.Settings

/** Permission helpers for the reduced build: no system-wide remote or device-admin access. */
object SystemPermissions {
    fun isAccessibilityGranted(context: Context): Boolean = false
    fun isDeviceAdminGranted(context: Context): Boolean = false
    fun requestDeviceAdmin(context: Context, explanation: String): Boolean = false
    fun revokeDeviceAdmin(context: Context): Boolean = false
    fun deviceAdminAdbCommand(context: Context): String = "Device-admin control is not included in this build."
    fun accessibilityAdbCommand(context: Context): String = "System-wide accessibility remote is not included in this build."
    fun openAccessibilitySettings(context: Context): Boolean = false

    fun isOverlayGranted(context: Context): Boolean =
        android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.M || Settings.canDrawOverlays(context)

    fun openOverlaySettings(context: Context): Boolean {
        val scoped = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            android.net.Uri.parse("package:${context.packageName}"),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching {
            context.startActivity(scoped)
            true
        }.getOrElse {
            runCatching {
                context.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                true
            }.getOrDefault(false)
        }
    }
}
