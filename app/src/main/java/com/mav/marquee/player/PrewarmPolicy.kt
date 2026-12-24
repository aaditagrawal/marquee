package com.mav.marquee.player

/** Launch Intent choices belong to the launched item only; later episodes follow the preferences. */
internal data class LaunchHints(val mediaSourceId: String?, val audio: Int?, val subtitle: Int?) {
    companion object {
        val NONE = LaunchHints(null, null, null)
        fun forItem(itemId: String?, launchedItemId: String?, launched: LaunchHints): LaunchHints =
            if (itemId != null && itemId == launchedItemId) launched else NONE
    }
}

/** A direct file URL stays playable; a negotiated conversion belongs to a short-lived server session. */
internal object PrewarmTtl {
    const val DIRECT_MS = 300_000L
    const val CONVERSION_MS = 30_000L

    /** [ageMs] counts from creation, or for direct play from the last moment Play had focus. */
    fun valid(ageMs: Long, direct: Boolean, focused: Boolean): Boolean =
        if (direct) focused || ageMs <= DIRECT_MS else ageMs <= CONVERSION_MS
}
