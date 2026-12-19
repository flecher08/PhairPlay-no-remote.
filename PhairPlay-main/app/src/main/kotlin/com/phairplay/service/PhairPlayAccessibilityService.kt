package com.phairplay.service

/**
 * Compatibility shim for builds that intentionally omit system-wide accessibility control.
 * This class is not an Android AccessibilityService and is not declared in the manifest.
 * AirPlay, DLNA, and in-app playback controls do not depend on it.
 */
class PhairPlayAccessibilityService {
    companion object {
        @Volatile var onForegroundApp: ((String) -> Unit)? = null
        val isConnected: Boolean get() = false
        fun sendKey(keyCode: Int): Boolean = false
        fun resetRemoteState() = Unit
    }
}
