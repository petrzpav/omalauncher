package dev.omalauncher.widgets.runtime

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.content.res.Resources
import android.content.res.XmlResourceParser
import android.os.Build
import android.provider.Settings
import android.util.Log
import dev.omalauncher.widgets.lang.Lst
import dev.omalauncher.widgets.lang.Obj
import dev.omalauncher.widgets.lang.Str
import dev.omalauncher.widgets.lang.Value
import dev.omalauncher.widgets.lang.bool
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import org.xmlpull.v1.XmlPullParser

/**
 * `source s = android.settings` (in this fork): the settings in the phone's Settings app, for a search that finds them
 * as Spotlight does. Android keeps its own settings index to system apps (Settings Intelligence's provider takes a
 * privileged permission), so this reads what that index is built from: the Settings app's preference screens, its
 * res/xml files, each setting's title in the phone's language and in English, its keywords and the screen it's on.
 * Read once per Settings version and language, in the background; `settings("search:" + s.name)` then opens
 * Android's settings search on it, a tap from the setting itself.
 */
class SettingsIndex(
    private val context: Context,
) {
    /** The last index read, with what it was read for (Settings' APK and the phone's languages). */
    @Volatile private var cached: Pair<String, Value>? = null

    fun updates(): Flow<Value> = flow { emit(read()) }.flowOn(Dispatchers.IO)

    private fun read(): Value =
        try {
            index()
        } catch (e: Exception) {
            Log.w(TAG, "cannot read the settings", e)
            EMPTY
        }

    private fun index(): Value {
        val pm = context.packageManager
        val pkg = pm.resolveActivity(Intent(Settings.ACTION_SETTINGS), 0)?.activityInfo?.packageName ?: return EMPTY
        val app = pm.getApplicationInfo(pkg, 0)
        val config = context.resources.configuration
        val stamp = app.sourceDir + "|" + config.locales.toLanguageTags()
        cached?.let { (at, value) -> if (at == stamp) return value }
        val res = pm.getResourcesForApplication(app)
        // English names too, so "brightness" finds Jas; a copy of the configuration, never the launcher's own.
        val en =
            if (Build.VERSION.SDK_INT >= 33 && config.locales[0].language != Locale.ENGLISH.language) {
                pm.getResourcesForApplication(app, Configuration(config).apply { setLocale(Locale.ENGLISH) })
            } else {
                null
            }
        // The package's resource ids start with its own byte: 0x7f for an app, another for some system ones.
        val packageId = if (app.labelRes != 0) app.labelRes ushr 24 else 0x7f
        val items = ArrayList<Value>()
        val seen = HashSet<String>()
        for (id in xmlIds(res, packageId)) {
            try {
                res.getXml(id).use { screen(it, res, en, items, seen) }
            } catch (e: Exception) {
                // One screen that can't be read (a resource another config lacks) leaves the others.
                continue
            }
            if (items.size >= MAX_ITEMS) break
        }
        val value = Obj(mapOf("available" to bool(items.isNotEmpty()), "items" to Lst(items)))
        // Nothing read is tried again next time, rather than kept until Settings updates.
        if (items.isNotEmpty()) cached = stamp to value
        return value
    }

    /**
     * The ids of Settings' xml resources, as aapt numbers them: the type named xml, its entries from 0 up. Found by
     * asking each type for one of its first entries, as the files' names may be shortened in a build that strips them.
     */
    private fun xmlIds(
        res: Resources,
        packageId: Int,
    ): List<Int> {
        val type =
            (1..0xff).firstOrNull { t ->
                (0 until 16).any { entry ->
                    try {
                        res.getResourceTypeName((packageId shl 24) or (t shl 16) or entry) == "xml"
                    } catch (e: Resources.NotFoundException) {
                        false
                    }
                }
            } ?: return emptyList()
        val ids = ArrayList<Int>()
        var misses = 0
        var entry = 0
        // Entries run without gaps; a few misses in a row is the end.
        while (misses < 16 && entry <= 0xffff) {
            val id = (packageId shl 24) or (type shl 16) or entry
            try {
                res.getResourceTypeName(id)
                ids += id
                misses = 0
            } catch (e: Resources.NotFoundException) {
                misses++
            }
            entry++
        }
        return ids
    }

    /**
     * The settings of one preference screen into [items]: each titled preference in it, but categories and texts, and
     * each name once (the first screen it's on), as each opens the same search.
     */
    private fun screen(
        p: XmlResourceParser,
        res: Resources,
        en: Resources?,
        items: MutableList<Value>,
        seen: MutableSet<String>,
    ) {
        var screen: String? = null
        var root = true
        var event = p.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG) {
                val tag = p.name.substringAfterLast('.')
                if (root) {
                    // Other xml files (searchable configs, paths) aren't screens, and a screen search leaves out isn't searched.
                    if (!tag.endsWith("PreferenceScreen") || !p.getAttributeBooleanValue(AUTO, "searchable", true)) return
                    root = false
                    screen = text(p, res, ANDROID, "title")
                } else if (SKIP.none { tag.contains(it) } && p.getAttributeBooleanValue(AUTO, "searchable", true)) {
                    val name = text(p, res, ANDROID, "title")
                    val key = text(p, res, ANDROID, "key")
                    // A sentence is a description, not a setting's name; a name that's its key a developer's entry.
                    if (name != null && name.length <= MAX_NAME && !name.endsWith(".") && name != key && seen.add(name.lowercase())) {
                        val aliases =
                            listOfNotNull(
                                en?.let { text(p, it, ANDROID, "title") }?.takeIf { !it.equals(name, ignoreCase = true) },
                                text(p, res, AUTO, "keywords"),
                                en?.let { text(p, it, AUTO, "keywords") },
                            ).distinct()
                        items +=
                            Obj(
                                mapOf(
                                    "name" to Str(name),
                                    "alias" to Str(aliases.joinToString("\n")),
                                    "screen" to Str(screen ?: ""),
                                    "key" to Str(key ?: ""),
                                ),
                            )
                    }
                }
            }
            event = p.next()
        }
    }

    /** An attribute's text, a string resource read from [res] (the phone's language, or English) or written in place. */
    private fun text(
        p: XmlResourceParser,
        res: Resources,
        namespace: String,
        attribute: String,
    ): String? {
        val ref = p.getAttributeResourceValue(namespace, attribute, 0)
        val text =
            if (ref != 0) {
                try {
                    res.getText(ref).toString()
                } catch (e: Resources.NotFoundException) {
                    null
                }
            } else {
                p.getAttributeValue(namespace, attribute)?.takeUnless { it.startsWith("@") || it.startsWith("?") }
            }
        return text?.replace(' ', ' ')?.trim()?.takeIf { it.isNotEmpty() }
    }

    private companion object {
        const val TAG = "widgets"
        const val ANDROID = "http://schemas.android.com/apk/res/android"
        const val AUTO = "http://schemas.android.com/apk/res-auto"

        /** Preferences that hold no setting: section titles, explanations, pictures. */
        val SKIP = listOf("Category", "Footer", "Intro", "Illustration", "Layout", "Banner", "Card")

        const val MAX_NAME = 60

        /** A Pixel's Settings has some 1,300; enough for any, and a bound on what one widget is handed. */
        const val MAX_ITEMS = 5000

        val EMPTY: Value = Obj(mapOf("available" to bool(false), "items" to Lst(emptyList())))
    }
}
