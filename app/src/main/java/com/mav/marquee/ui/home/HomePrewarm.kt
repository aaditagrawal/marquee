package com.mav.marquee.ui.home

import android.content.Context
import androidx.media3.common.util.UnstableApi
import com.mav.marquee.data.Item
import com.mav.marquee.data.JellyfinRepository
import com.mav.marquee.data.Session
import com.mav.marquee.player.PlaybackPrewarm
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Prepares what the Home hero's Play button will start. Never starts an encoder (that is PlaybackPrewarm.focus). */
@androidx.annotation.OptIn(UnstableApi::class)
internal object HomePrewarm {
    const val SETTLE_MS = 300L

    /** Must stay in step with `ui.nav.Playback.playOrResume`, or the player cannot reuse the result. */
    suspend fun prewarm(context: Context, item: Item) {
        if (!Session.isLoggedIn) return
        val target = try { playable(item) } catch (e: CancellationException) { throw e } catch (_: Exception) { null } ?: return
        // The cache key reads preferences, which may still be loading from disk.
        withContext(Dispatchers.IO) { PlaybackPrewarm.prewarm(context, target.id, target.resumeMs) }
    }

    private suspend fun playable(item: Item): Item? {
        if (item.isPlayable) return item
        val seriesId = when (item.type) { "Series" -> item.id; "Season" -> item.seriesId; else -> null } ?: return null
        return JellyfinRepository.nextUp(1, seriesId, includeResumable = true).firstOrNull()
            ?: JellyfinRepository.episodes(seriesId, if (item.type == "Season") item.id else null).firstOrNull()
    }
}
