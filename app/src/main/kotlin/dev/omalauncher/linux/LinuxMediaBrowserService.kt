package dev.omalauncher.linux

import android.media.browse.MediaBrowser
import android.os.Bundle
import android.service.media.MediaBrowserService
import dev.omalauncher.App

class LinuxMediaBrowserService : MediaBrowserService() {
    private val media get() = (application as App).runtime.linuxMedia

    override fun onCreate() {
        super.onCreate()
        sessionToken = media.token
        media.onChanged = { notifyChildrenChanged(ROOT) }
    }

    override fun onDestroy() {
        media.onChanged = null
        super.onDestroy()
    }

    override fun onGetRoot(
        clientPackageName: String,
        clientUid: Int,
        rootHints: Bundle?,
    ): BrowserRoot? = if (rootHints?.getBoolean(BrowserRoot.EXTRA_RECENT) == true) null else BrowserRoot(ROOT, null)

    override fun onLoadChildren(
        parentId: String,
        result: Result<MutableList<MediaBrowser.MediaItem>>,
    ) {
        result.sendResult(if (parentId == ROOT) listOfNotNull(media.item()).toMutableList() else mutableListOf())
    }

    private companion object {
        const val ROOT = "root"
    }
}
