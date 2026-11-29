package dev.omalauncher.widgets.runtime

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.util.Log

/**
 * `settings("...")`: Android's own panels and settings screens, for what a launcher may show but not switch itself
 * (Wi-Fi, Bluetooth, airplane mode, Do Not Disturb). Opening them needs no permission.
 */
class SystemPanels(
    private val context: Context,
) {
    /** [playing] is the app whose sound `settings("output")` moves; without one, the phone's. */
    fun open(
        page: String,
        playing: String? = null,
    ) {
        if (page == "output" && outputSwitcher(playing)) return
        // In this fork, settings("search:" + text): Android's settings search with the text searched for, as Settings' own
        // search box opens it (Google's settings search reads it as "query"; one that doesn't opens empty).
        val query = if (page.startsWith(SEARCH_FOR)) page.removePrefix(SEARCH_FOR) else null
        // The first the phone has: a panel (a sheet over home) where Android has one, else the settings screen.
        for (action in PAGES[if (query != null) "search" else page] ?: return) {
            try {
                context.startActivity(Intent(action).apply { if (query != null) putExtra("query", query) }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return
            } catch (e: ActivityNotFoundException) {
                continue
            } catch (e: RuntimeException) {
                // A SecurityException, or whatever else an OEM's settings throw: also called from a posted block, outside any handler's catch.
                Log.w("widgets", "settings($page): ${e.message}")
            }
        }
    }

    /**
     * Android's output switcher, the sheet its media controls open: System UI's, which takes a broadcast. Not public
     * API, so only where System UI says it has it; false where it doesn't.
     */
    private fun outputSwitcher(playing: String?): Boolean {
        val intent =
            if (playing != null) {
                Intent(ACTION_MEDIA_OUTPUT).putExtra("package_name", playing)
            } else {
                Intent(ACTION_SYSTEM_MEDIA_OUTPUT)
            }.setPackage(SYSTEM_UI)
        if (context.packageManager.queryBroadcastReceivers(intent, 0).isEmpty()) return false
        context.sendBroadcast(intent)
        return true
    }

    private companion object {
        const val SYSTEM_UI = "com.android.systemui"
        const val SEARCH_FOR = "search:"
        const val ACTION_MEDIA_OUTPUT = "com.android.systemui.action.LAUNCH_MEDIA_OUTPUT_DIALOG"
        const val ACTION_SYSTEM_MEDIA_OUTPUT = "com.android.systemui.action.LAUNCH_SYSTEM_MEDIA_OUTPUT_DIALOG"

        /** Keyed by the words in owl's SETTINGS_PAGES. The hidden actions are on every phone so far; the screen after each is where it isn't. */
        val PAGES =
            mapOf(
                "internet" to listOf(Settings.Panel.ACTION_INTERNET_CONNECTIVITY, Settings.ACTION_WIRELESS_SETTINGS),
                "wifi" to listOf(Settings.Panel.ACTION_WIFI, Settings.ACTION_WIFI_SETTINGS),
                "bluetooth" to listOf(Settings.ACTION_BLUETOOTH_SETTINGS),
                "airplane" to listOf(Settings.ACTION_AIRPLANE_MODE_SETTINGS),
                "data" to listOf(Settings.ACTION_DATA_USAGE_SETTINGS, Settings.ACTION_WIRELESS_SETTINGS),
                "location" to listOf(Settings.ACTION_LOCATION_SOURCE_SETTINGS),
                "cast" to listOf(Settings.ACTION_CAST_SETTINGS),
                "nfc" to listOf(Settings.Panel.ACTION_NFC, Settings.ACTION_NFC_SETTINGS),
                "volume" to listOf(Settings.Panel.ACTION_VOLUME, Settings.ACTION_SOUND_SETTINGS),
                // Where System UI has no output switcher (see outputSwitcher): pairing and picking a device.
                "output" to listOf(Settings.ACTION_BLUETOOTH_SETTINGS),
                "sound" to listOf(Settings.ACTION_SOUND_SETTINGS),
                "dnd" to listOf("android.settings.ZEN_MODE_SETTINGS", Settings.ACTION_SOUND_SETTINGS),
                "display" to listOf(Settings.ACTION_DISPLAY_SETTINGS),
                "dark" to listOf("android.settings.DARK_THEME_SETTINGS", Settings.ACTION_DISPLAY_SETTINGS),
                "battery" to listOf(Settings.ACTION_BATTERY_SAVER_SETTINGS),
                "notifications" to listOf("android.settings.NOTIFICATION_SETTINGS", Settings.ACTION_SETTINGS),
                // In this fork, the screens a search finds settings by; each falls back to a screen every phone has.
                "apps" to listOf(Settings.ACTION_APPLICATION_SETTINGS),
                "defaults" to listOf(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS, Settings.ACTION_APPLICATION_SETTINGS),
                "home" to listOf(Settings.ACTION_HOME_SETTINGS, Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS),
                "storage" to listOf(Settings.ACTION_INTERNAL_STORAGE_SETTINGS),
                "security" to listOf(Settings.ACTION_SECURITY_SETTINGS),
                "privacy" to listOf(Settings.ACTION_PRIVACY_SETTINGS, Settings.ACTION_SECURITY_SETTINGS),
                "lockscreen" to listOf("android.settings.LOCK_SCREEN_SETTINGS", Settings.ACTION_SECURITY_SETTINGS),
                "fingerprint" to listOf("android.settings.FINGERPRINT_SETTINGS", Settings.ACTION_SECURITY_SETTINGS),
                "accessibility" to listOf(Settings.ACTION_ACCESSIBILITY_SETTINGS),
                "language" to listOf(Settings.ACTION_LOCALE_SETTINGS),
                "keyboard" to listOf(Settings.ACTION_INPUT_METHOD_SETTINGS),
                "date" to listOf(Settings.ACTION_DATE_SETTINGS),
                "accounts" to listOf(Settings.ACTION_SYNC_SETTINGS),
                "users" to listOf("android.settings.USER_SETTINGS", Settings.ACTION_SETTINGS),
                "about" to listOf(Settings.ACTION_DEVICE_INFO_SETTINGS),
                "update" to listOf("android.settings.SYSTEM_UPDATE_SETTINGS", Settings.ACTION_DEVICE_INFO_SETTINGS),
                "developer" to listOf(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS, Settings.ACTION_DEVICE_INFO_SETTINGS),
                "hotspot" to listOf("android.settings.TETHER_SETTINGS", Settings.ACTION_WIRELESS_SETTINGS),
                "vpn" to listOf(Settings.ACTION_VPN_SETTINGS),
                "mobile" to listOf(Settings.ACTION_DATA_ROAMING_SETTINGS, Settings.ACTION_WIRELESS_SETTINGS),
                "nightlight" to listOf(Settings.ACTION_NIGHT_DISPLAY_SETTINGS, Settings.ACTION_DISPLAY_SETTINGS),
                "rotate" to listOf("android.settings.AUTO_ROTATE_SETTINGS", Settings.ACTION_DISPLAY_SETTINGS),
                "text" to listOf("android.settings.TEXT_READING_SETTINGS", Settings.ACTION_DISPLAY_SETTINGS),
                "power" to listOf(Intent.ACTION_POWER_USAGE_SUMMARY, Settings.ACTION_BATTERY_SAVER_SETTINGS),
                "payments" to listOf(Settings.ACTION_NFC_PAYMENT_SETTINGS, Settings.ACTION_NFC_SETTINGS),
                "wallpaper" to listOf("android.settings.WALLPAPER_SETTINGS", Settings.ACTION_DISPLAY_SETTINGS),
                "search" to listOf(Settings.ACTION_APP_SEARCH_SETTINGS, Settings.ACTION_SETTINGS),
            )
    }
}
