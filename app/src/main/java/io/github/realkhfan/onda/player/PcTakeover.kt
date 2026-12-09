package io.github.realkhfan.onda.player

import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player

/**
 * "This PC" on your PC (or one of its speakers): the PC already plays what this phone played, from the song and the next 50 this
 * phone reported. Here it only pauses and hands over the rest of a longer queue. The PC says so in two ways (its inbox, and the
 * answer to this phone's next report, which also works while the phone is locked), so it's acted on once per takeover.
 */
internal object PcTakeover {
    /** The PC got this many songs after the current one from the report. */
    const val REPORTED = 50

    private var last = 0L

    /** Pauses [player] and returns the songs after the first [REPORTED] still to come, for the PC's queue; null when [id] was handled. */
    fun take(id: Long, player: Player): List<MediaItem>? {
        if (id != 0L && id == last) return null
        last = id
        val rest = upcoming(player).drop(REPORTED).map(player::getMediaItemAt)
        player.pause()
        return rest
    }

    /** The songs still to come, in play order (as [max] timeline indexes): what the PC's queue panel shows and changes. */
    fun upcoming(p: Player, max: Int = Int.MAX_VALUE): List<Int> {
        val t = p.currentTimeline
        if (t.isEmpty) return emptyList()
        val out = ArrayList<Int>()
        var i = t.getNextWindowIndex(p.currentMediaItemIndex, Player.REPEAT_MODE_OFF, p.shuffleModeEnabled)
        while (i != C.INDEX_UNSET && out.size < max) { out += i; i = t.getNextWindowIndex(i, Player.REPEAT_MODE_OFF, p.shuffleModeEnabled) }
        return out
    }
}
