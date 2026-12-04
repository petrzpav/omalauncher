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

class SettingsIndex(
    private val context: Context,
) {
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
        val en =
            if (Build.VERSION.SDK_INT >= 33 && config.locales[0].language != Locale.ENGLISH.language) {
                pm.getResourcesForApplication(app, Configuration(config).apply { setLocale(Locale.ENGLISH) })
            } else {
                null
            }
        val packageId = if (app.labelRes != 0) app.labelRes ushr 24 else 0x7f
        val items = ArrayList<Value>()
        val seen = HashSet<String>()
        for (id in xmlIds(res, packageId)) {
            try {
                res.getXml(id).use { screen(it, res, en, items, seen) }
            } catch (e: Exception) {
                continue
            }
            if (items.size >= MAX_ITEMS) break
        }
        val value = Obj(mapOf("available" to bool(items.isNotEmpty()), "items" to Lst(items)))
        if (items.isNotEmpty()) cached = stamp to value
        return value
    }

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
                    if (!tag.endsWith("PreferenceScreen") || !p.getAttributeBooleanValue(AUTO, "searchable", true)) return
                    root = false
                    screen = text(p, res, ANDROID, "title")
                } else if (SKIP.none { tag.contains(it) } && p.getAttributeBooleanValue(AUTO, "searchable", true)) {
                    val name = text(p, res, ANDROID, "title")
                    val key = text(p, res, ANDROID, "key")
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

        val SKIP = listOf("Category", "Footer", "Intro", "Illustration", "Layout", "Banner", "Card")

        const val MAX_NAME = 60

        const val MAX_ITEMS = 5000

        val EMPTY: Value = Obj(mapOf("available" to bool(false), "items" to Lst(emptyList())))
    }
}
