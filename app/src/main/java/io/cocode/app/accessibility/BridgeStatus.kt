package io.cocode.app.accessibility

import android.app.KeyguardManager
import android.content.Context
import android.os.Build
import android.os.PowerManager
import org.json.JSONArray
import org.json.JSONObject

/**
 * What the agent can do on this phone right now and, for what it cannot, what the user must do.
 * Answered by the bridge itself, so it works while the accessibility service is off.
 */
internal fun bridgeStatus(context: Context, state: BridgeState, service: CoCodeAccessibilityService?): JSONObject {
    val sdk = Build.VERSION.SDK_INT
    val connected = service != null
    val screenOn = context.getSystemService(PowerManager::class.java).isInteractive
    val locked = context.getSystemService(KeyguardManager::class.java).isKeyguardLocked
    val hints = JSONArray()
    if (!connected) {
        hints.put("The accessibility service is off: ask the user to turn on \"CoCode Android accessibility bridge\" in Android Settings > Accessibility (the CoCode home card opens it).")
    }
    if (!state.enabled) hints.put("The user turned off \"Let local agents control this phone\" on the CoCode home card.")
    if (!screenOn || locked) {
        hints.put("The screen is off or locked: ask the user to unlock the phone, or hand it over with android_handoff.")
    }
    vendorHint(Build.MANUFACTURER)?.let(hints::put)
    val ready = connected && state.enabled
    return JSONObject().put("ok", true)
        .put("accessibility_service", connected)
        .put("bridge_enabled", state.enabled)
        .put("overlay", state.overlay)
        .put("android", JSONObject().put("sdk", sdk).put("release", Build.VERSION.RELEASE)
            .put("manufacturer", Build.MANUFACTURER).put("model", Build.MODEL))
        .put("screen", JSONObject().put("on", screenOn).put("locked", locked))
        .put("can", JSONObject()
            .put("read_screen", ready)
            .put("gestures", ready)
            .put("screenshot", ready && sdk >= Build.VERSION_CODES.R)
            .put("keyboard_input", ready && service?.keyboardAvailable == true)
            .put("ime_enter", ready && sdk >= Build.VERSION_CODES.R)
            .put("lock_screen", ready && sdk >= Build.VERSION_CODES.P)
            .put("open_apps_and_links", ready)
            .put("clipboard_write", ready)
            .put("clipboard_read_in_background", sdk < Build.VERSION_CODES.Q))
        .apply {
            if (service != null) {
                service.foregroundPackage()?.let { put("foreground", it) }
                put("handoff_waiting", service.handoffWaiting)
            }
        }
        .put("hints", hints)
}

private fun vendorHint(manufacturer: String): String? = when (manufacturer.lowercase()) {
    "xiaomi", "redmi", "poco" ->
        "On MIUI/HyperOS, allow CoCode \"Display pop-up windows while running in the background\" and Autostart in App info, or launches from the background fail with launch_not_foreground."
    "vivo", "iqoo", "oppo", "realme", "oneplus", "huawei", "honor" ->
        "This system may stop or restrict CoCode in the background: allow Autostart/background activity for CoCode in its App info or battery settings."
    else -> null
}
