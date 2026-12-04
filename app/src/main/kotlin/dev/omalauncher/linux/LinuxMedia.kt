package dev.omalauncher.linux

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaDescription
import android.media.MediaMetadata
import android.media.browse.MediaBrowser
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.util.Log
import dev.omalauncher.MainActivity
import dev.omalauncher.R
import dev.omalauncher.system.registerNotExported
import dev.omalauncher.widgets.lang.Bool
import dev.omalauncher.widgets.lang.Lst
import dev.omalauncher.widgets.lang.Null
import dev.omalauncher.widgets.lang.Num
import dev.omalauncher.widgets.lang.Obj
import dev.omalauncher.widgets.lang.Str
import dev.omalauncher.widgets.lang.Value
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

private const val TAG = "linux-media"

class LinuxMedia(
    private val context: Context,
    private val proot: Proot,
    private val scope: CoroutineScope,
) {
    private val nm = context.getSystemService(NotificationManager::class.java)
    private val audio = context.getSystemService(AudioManager::class.java)

    private val focusRequest =
        AudioFocusRequest
            .Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setOnAudioFocusChangeListener(::onFocus, Handler(Looper.getMainLooper()))
            .build()
    private var focused = false

    private var pausedForFocus = false

    private var lostFocus = false
    private var session: MediaSession? = null
    private var receiver: BroadcastReceiver? = null

    private var now: Obj? = null
    private var setAt = 0L
    private var art: Bitmap? = null
    private var artSrc: String? = null
    private var artJob: Job? = null

    var onChanged: (() -> Unit)? = null

    val token: MediaSession.Token get() = session().sessionToken

    fun item(): MediaBrowser.MediaItem? {
        val v = now ?: last ?: return null
        val description =
            MediaDescription
                .Builder()
                .setMediaId(NOW_PLAYING)
                .setTitle(v.str("title"))
                .setSubtitle(listOfNotNull(v.str("artist"), v.str("album")).distinct().joinToString(" · ").ifEmpty { null })
                .setIconBitmap(if (now != null) art else lastArt)
                .build()
        return MediaBrowser.MediaItem(description, if ("play" in actions(v)) MediaBrowser.MediaItem.FLAG_PLAYABLE else 0)
    }

    /**
     * Linux stopping or removed ([clear] with forget): a set the bridge sends in its last moments would only bring the
     * player back. [open] when Linux is up again.
     */
    private var closed = false

    /** Linux is up: sets are taken again. */
    fun open() {
        closed = false
    }

    private var skipping: String? = null
    private var skippingJob: Job? = null

    private var pressNo = 0L
    private var acked = 0L
    private var pipeDead = false

    @OptIn(ExperimentalCoroutinesApi::class)
    private val pipeIo = Dispatchers.IO.limitedParallelism(1)

    private var metaKey: List<Any?>? = null
    private var noteKey: List<Any?>? = null
    private var channelMade = false

    private var playLastJob: Job? = null

    private var last: Obj? = null
    private var lastArt: Bitmap? = null

    private fun playLast() {
        val v = last ?: return
        val command = v.str("command")?.takeIf { "play" in actions(v) } ?: return
        if (playLastJob?.isActive == true) return
        playLastJob = scope.launch(Dispatchers.IO) {
            val code = runCatching { proot.run("$command play") { Log.i(TAG, "[play last] $it") } }.getOrElse { -1 }
            if (code != 0) Log.w(TAG, "'$command play' exited $code")
        }
    }

    fun current(): Value = now?.let { Obj(it.fields + ("position" to Num(position(it)))) } ?: Null

    fun set(given: Obj): String? {
        if (closed) return "media set: Linux is stopping"
        val bad = given.fields.keys - FIELDS
        if (bad.isNotEmpty()) return "media set: unknown ${bad.joinToString(", ")}; one of ${FIELDS.joinToString(", ")}"
        given.num("ack")?.let { acked = maxOf(acked, it.toLong()) }
        if ("pipe" in given.fields || "ack" in given.fields) pipeDead = false
        val v = Obj(given.fields - "ack")
        if (v.fields.isEmpty()) return null
        val next = if (v.fields.containsKey("title") || now == null) v else Obj(now!!.fields + v.fields)
        if (next.str("title").isNullOrEmpty()) return "media set: a track needs a title"
        now = next
        setAt = SystemClock.elapsedRealtime()
        if (v.fields.containsKey("title")) {
            last = null
            lastArt = null
        }
        skipping = null
        skippingJob?.cancel()
        val listed = LISTED.any { it in v.fields }
        loadArt(next.str("art"))
        publish()
        if (listed) onChanged?.invoke()
        return null
    }

    fun clear(forget: Boolean = false) {
        now?.let {
            last = it
            lastArt = art
        }
        if (forget) {
            last = null
            lastArt = null
            closed = true
        }
        now = null
        artJob?.cancel()
        art = null
        artSrc = null
        nm.cancel(NOTIFICATION)
        metaKey = null
        noteKey = null
        skipping = null
        pausedForFocus = false
        lostFocus = false
        syncFocus(false, pressed = false)
        session?.run {
            val again = last?.takeIf { it.str("command") != null && "play" in actions(it) } != null
            setPlaybackState(
                PlaybackState
                    .Builder()
                    .setState(PlaybackState.STATE_NONE, 0, 0f)
                    .setActions(if (again) PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PLAY_FROM_MEDIA_ID or PlaybackState.ACTION_PLAY_FROM_SEARCH else 0)
                    .build(),
            )
            setMetadata(null)
            isActive = false
        }
        onChanged?.invoke()
    }

    private fun publish(pressed: Boolean = false) {
        val v = now ?: return
        val s = session()
        val meta = listOf(v.str("title"), v.str("artist"), v.str("album"), v.num("duration"), art)
        if (meta != metaKey) {
            s.setMetadata(metadata(v))
            metaKey = meta
        }
        s.setPlaybackState(playback(v))
        s.isActive = true
        syncFocus(v.bool("playing") == true, pressed)
        val note = meta + listOf(v.bool("playing"), actions(v), skip(v))
        if (nm.areNotificationsEnabled() && note != noteKey) {
            if (!channelMade) {
                nm.createNotificationChannel(NotificationChannel(CHANNEL, context.getString(R.string.linux_media_channel), NotificationManager.IMPORTANCE_LOW))
                channelMade = true
            }
            nm.notify(NOTIFICATION, notification(v, s))
            noteKey = note
        }
    }

    private fun syncFocus(
        playing: Boolean,
        pressed: Boolean,
    ) {
        if (playing) {
            if (!pressed && (pausedForFocus || lostFocus)) return
            pausedForFocus = false
            lostFocus = false
            if (!focused) {
                focused = audio.requestAudioFocus(focusRequest) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
                if (!focused) Log.w(TAG, "audio focus denied: Android Auto and a car's radio won't switch to it")
            }
        } else {
            lostFocus = false
            if (focused && !pausedForFocus) {
                audio.abandonAudioFocusRequest(focusRequest)
                focused = false
            }
        }
    }

    private fun onFocus(change: Int) {
        val v = now
        val playing = v?.bool("playing") == true
        val canPause = v != null && v.str("command") != null && "pause" in actions(v)
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                focused = false
                pausedForFocus = false
                if (playing) {
                    lostFocus = true
                    if (canPause) press("pause")
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT ->
                if (playing && canPause) {
                    pausedForFocus = true
                    press("pause")
                }
            AudioManager.AUDIOFOCUS_GAIN ->
                if (pausedForFocus) {
                    pausedForFocus = false
                    press("play")
                }
        }
    }

    private fun session(): MediaSession =
        session ?: MediaSession(context, TAG).also { s ->
            s.setCallback(
                object : MediaSession.Callback() {
                    override fun onPlay() = if (now == null) playLast() else press("play")

                    override fun onPause() = press("pause")

                    override fun onSkipToNext() = press("next")

                    override fun onSkipToPrevious() = press("previous")

                    override fun onStop() = press("stop")

                    override fun onSeekTo(pos: Long) = press("seek", pos / 1000)

                    override fun onCustomAction(
                        action: String,
                        extras: android.os.Bundle?,
                    ) {
                        if (action in SKIPS) press(action, skip(now ?: return))
                    }

                    override fun onPlayFromMediaId(
                        mediaId: String?,
                        extras: android.os.Bundle?,
                    ) = if (now == null) playLast() else press("play")

                    override fun onPlayFromSearch(
                        query: String?,
                        extras: android.os.Bundle?,
                    ) = if (now == null) playLast() else press("play")
                },
            )
            s.setPlaybackState(PlaybackState.Builder().setState(PlaybackState.STATE_NONE, 0, 0f).build())
            session = s
            receiver = context.registerNotExported(IntentFilter(ACTION)) { intent -> intent.getStringExtra(EXTRA)?.let { press(it) } }
        }

    private fun press(
        word: String,
        second: Long? = null,
    ) {
        val v = now ?: return
        if (word !in actions(v)) return
        val end = v.num("duration")?.takeIf { it > 0 }?.let { it - 2 }
        val shown =
            when (word) {
                "play", "pause" -> mapOf("playing" to Bool(word == "play"), "position" to Num(position(v)))
                "seek" -> mapOf("position" to Num((second ?: 0L).toDouble()))
                "rewind", "forward" -> {
                    val to = position(v) + (second ?: skip(v)) * (if (word == "rewind") -1 else 1)
                    mapOf("position" to Num(to.coerceAtLeast(0.0).let { if (end != null) it.coerceAtMost(end) else it }))
                }
                "next", "previous" -> mapOf("position" to Num(position(v)))
                else -> emptyMap()
            }
        if (word == "next" || word == "previous") {
            skipping = word
            skippingJob?.cancel()
            skippingJob =
                scope.launch {
                    delay(SKIPPING_MS)
                    skipping = null
                    publish()
                }
        }
        if (shown.isNotEmpty() || skipping != null) {
            now = Obj(v.fields + shown)
            setAt = SystemClock.elapsedRealtime()
            publish(pressed = true)
        }
        deliver(v, word, second)
    }

    private fun deliver(
        v: Obj,
        word: String,
        second: Long?,
    ) {
        val line = word + (second?.let { " $it" } ?: "")
        val pipe = v.str("pipe")?.takeIf { !pipeDead }?.let { proot.guestFile(it) }
        if (pipe == null) {
            runCommand(v, line)
            return
        }
        val no = ++pressNo
        scope.launch(pipeIo) {
            val written =
                runCatching {
                    val fd = Os.open(pipe.path, OsConstants.O_WRONLY or OsConstants.O_NONBLOCK, 0)
                    try {
                        val bytes = "$line #$no\n".toByteArray()
                        Os.write(fd, bytes, 0, bytes.size) == bytes.size
                    } finally {
                        Os.close(fd)
                    }
                }.getOrElse { false }
            withContext(Dispatchers.Main) {
                if (!written) {
                    pipeDead = true
                    runCommand(v, line)
                    return@withContext
                }
                delay(PIPE_ANSWER_MS)
                if (acked >= no || now == null) return@withContext
                Log.w(TAG, "the player's pipe didn't take '$line'; its command instead")
                pipeDead = true
                if (pressNo == no && word in AGAIN_SAFE) runCommand(v, line)
            }
        }
    }

    private fun runCommand(
        v: Obj,
        line: String,
    ) {
        val command = v.str("command") ?: return
        val run = "$command $line"
        scope.launch(Dispatchers.IO) {
            val code = runCatching { proot.run(run) { Log.i(TAG, "[$line] $it") } }.getOrElse { -1 }
            if (code != 0) Log.w(TAG, "'$run' exited $code")
        }
    }

    private fun position(v: Obj): Double {
        val at = v.num("position") ?: 0.0
        if (v.bool("playing") != true) return at
        val ran = at + (SystemClock.elapsedRealtime() - setAt) / 1000.0 * (v.num("speed") ?: 1.0)
        return v.num("duration")?.takeIf { it > 0 }?.let { minOf(ran, it) } ?: ran
    }

    private fun metadata(v: Obj): MediaMetadata =
        MediaMetadata
            .Builder()
            .apply {
                putString(MediaMetadata.METADATA_KEY_TITLE, v.str("title"))
                v.str("artist")?.let { putString(MediaMetadata.METADATA_KEY_ARTIST, it) }
                v.str("album")?.let { putString(MediaMetadata.METADATA_KEY_ALBUM, it) }
                v.num("duration")?.takeIf { it > 0 }?.let { putLong(MediaMetadata.METADATA_KEY_DURATION, (it * 1000).toLong()) }
                art?.let { putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, it) }
            }.build()

    private fun playback(v: Obj): PlaybackState {
        val playing = v.bool("playing") == true
        val acts = actions(v)
        var mask = 0L
        if ("play" in acts) {
            mask = mask or PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PLAY_PAUSE or
                PlaybackState.ACTION_PLAY_FROM_MEDIA_ID or PlaybackState.ACTION_PLAY_FROM_SEARCH
        }
        if ("pause" in acts) mask = mask or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE
        if ("next" in acts) mask = mask or PlaybackState.ACTION_SKIP_TO_NEXT
        if ("previous" in acts) mask = mask or PlaybackState.ACTION_SKIP_TO_PREVIOUS
        if ("seek" in acts && (v.num("duration") ?: 0.0) > 0) mask = mask or PlaybackState.ACTION_SEEK_TO
        if ("stop" in acts) mask = mask or PlaybackState.ACTION_STOP
        val step = skip(v)
        return PlaybackState
            .Builder()
            .apply {
                // Android Auto, the lock screen and the shade's player (Android 13+) show these beside the others.
                // A circled arrow with the seconds in it, as podcast players have, not ◀◀ ▶▶ (that's scanning).
                if ("rewind" in acts) {
                    addCustomAction(PlaybackState.CustomAction.Builder("rewind", context.getString(R.string.linux_media_rewind, step), skipIcon(back = true, step)).build())
                }
                if ("forward" in acts) {
                    addCustomAction(PlaybackState.CustomAction.Builder("forward", context.getString(R.string.linux_media_forward, step), skipIcon(back = false, step)).build())
                }
            }
            .setState(
                when {
                    skipping == "next" -> PlaybackState.STATE_SKIPPING_TO_NEXT
                    skipping == "previous" -> PlaybackState.STATE_SKIPPING_TO_PREVIOUS
                    playing -> PlaybackState.STATE_PLAYING
                    else -> PlaybackState.STATE_PAUSED
                },
                ((v.num("position") ?: 0.0) * 1000).toLong(),
                (v.num("speed") ?: 1.0).toFloat(),
                setAt,
            ).setActions(mask)
            .build()
    }

    private fun notification(
        v: Obj,
        s: MediaSession,
    ): Notification {
        val playing = v.bool("playing") == true
        val acts = actions(v)
        val buttons =
            listOfNotNull(
                "previous".takeIf { it in acts }?.let { button(it, R.drawable.ic_linux_media_previous) },
                "rewind".takeIf { it in acts }?.let { button(it, skipIcon(back = true, skip(v))) },
                (if (playing) "pause" else "play").takeIf { it in acts }?.let { button(it, if (playing) R.drawable.ic_linux_media_pause else R.drawable.ic_linux_media_play) },
                "forward".takeIf { it in acts }?.let { button(it, skipIcon(back = false, skip(v))) },
                "next".takeIf { it in acts }?.let { button(it, R.drawable.ic_linux_media_next) },
            )
        val middle = buttons.indexOfFirst { it.title == "play" || it.title == "pause" }
        val compact = listOf(middle - 1, middle, middle + 1).filter { it in buttons.indices }
        val open = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification
            .Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(v.str("title"))
            .setContentText(listOfNotNull(v.str("artist"), v.str("album")).joinToString(" · "))
            .setLargeIcon(art)
            .setContentIntent(open)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setOngoing(playing)
            .apply { buttons.forEach { addAction(it) } }
            .setStyle(
                Notification
                    .MediaStyle()
                    .setMediaSession(s.sessionToken)
                    .setShowActionsInCompactView(*(if (middle >= 0) compact else buttons.indices.take(3)).toIntArray()),
            ).build()
    }

    private fun button(
        word: String,
        icon: Int,
    ): Notification.Action {
        val intent = Intent(ACTION).setPackage(context.packageName).putExtra(EXTRA, word)
        val pending = PendingIntent.getBroadcast(context, word.hashCode(), intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Action.Builder(Icon.createWithResource(context, icon), word, pending).build()
    }

    private fun loadArt(src: String?) {
        if (src == artSrc) return
        artSrc = src
        art = null
        artJob?.cancel()
        if (src.isNullOrEmpty()) return
        artJob =
            scope.launch {
                val bitmap = withContext(Dispatchers.IO) { runCatching { readArt(src) }.onFailure { Log.w(TAG, "cover $src: ${it.message}") }.getOrNull() }
                if (bitmap != null && src == artSrc) {
                    art = bitmap
                    publish()
                    onChanged?.invoke()
                }
            }
    }

    private fun readArt(src: String): Bitmap? {
        val bytes =
            if (src.startsWith("https://")) {
                (URL(src).openConnection() as HttpURLConnection).run {
                    connectTimeout = 10_000
                    readTimeout = 10_000
                    try {
                        if (contentLengthLong > MAX_ART_BYTES) return null
                        inputStream.use { it.readBytes() }
                    } finally {
                        disconnect()
                    }
                }
            } else {
                val path = if (src.startsWith("~/")) "/root/" + src.removePrefix("~/") else src
                if (!path.startsWith("/")) return null
                proot.hostFile(path).takeIf { it.length() <= MAX_ART_BYTES }?.readBytes() ?: return null
            }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= ART_PX) sample *= 2
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
    }

    private companion object {
        const val CHANNEL = "media"
        const val NOTIFICATION = 2
        const val ACTION = "dev.omalauncher.LINUX_MEDIA"
        const val EXTRA = "action"
        const val NOW_PLAYING = "now"

        val LISTED = setOf("title", "artist", "album", "art", "command", "actions")
        const val ART_PX = 512
        const val MAX_ART_BYTES = 8 shl 20
        val ACTIONS = listOf("play", "pause", "next", "previous", "seek", "stop", "rewind", "forward")

        val SKIPS = setOf("rewind", "forward")

        fun skipIcon(
            back: Boolean,
            step: Long,
        ): Int =
            when (step) {
                5L -> if (back) R.drawable.ic_linux_media_skip_back_5 else R.drawable.ic_linux_media_skip_forward_5
                10L -> if (back) R.drawable.ic_linux_media_skip_back_10 else R.drawable.ic_linux_media_skip_forward_10
                15L -> if (back) R.drawable.ic_linux_media_skip_back_15 else R.drawable.ic_linux_media_skip_forward_15
                30L -> if (back) R.drawable.ic_linux_media_skip_back_30 else R.drawable.ic_linux_media_skip_forward_30
                else -> if (back) R.drawable.ic_linux_media_skip_back else R.drawable.ic_linux_media_skip_forward
            }

        fun skip(v: Obj): Long = (v.num("skip") ?: 30.0).toLong().coerceIn(1, 3600)
        val DEFAULT_ACTIONS = listOf("play", "pause", "next", "previous", "seek")
        val FIELDS = setOf("title", "artist", "album", "art", "duration", "position", "playing", "speed", "command", "actions", "skip", "pipe", "ack")

        const val SKIPPING_MS = 3000L

        const val PIPE_ANSWER_MS = 2000L

        val AGAIN_SAFE = setOf("play", "pause", "seek", "stop")

        fun actions(v: Obj): List<String> {
            if (v.str("command").isNullOrEmpty()) return emptyList()
            val given = (v.fields["actions"] as? Lst)?.items?.mapNotNull { (it as? Str)?.v }
            return given?.filter { it in ACTIONS } ?: DEFAULT_ACTIONS
        }

        fun Obj.str(key: String) = (fields[key] as? Str)?.v

        fun Obj.num(key: String) = (fields[key] as? Num)?.v?.takeIf { it.isFinite() }

        fun Obj.bool(key: String) = (fields[key] as? Bool)?.v
    }
}
