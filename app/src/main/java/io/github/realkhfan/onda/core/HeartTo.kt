package io.github.realkhfan.onda.core

/**
 * Where the heart puts a song, as chosen in Settings: [LIKED] is Liked Songs, the rest are playlist ids. Nothing chosen: the heart
 * opens Add to playlist. Both apps use it, and it syncs as one setting ("heartTo").
 */
object HeartTo {
    const val LIKED = "liked"

    fun parse(text: String?): List<String> = text.orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }.distinct()

    fun text(ids: List<String>): String = ids.distinct().joinToString(",")

    /**
     * Where the heart still adds the song: the chosen places that still exist ([exists] gets playlist ids) and don't have it yet
     * ([has]). Empty: open Add to playlist (nothing chosen, or it's in all of them already, so you can take it out there).
     */
    fun missing(chosen: List<String>, exists: (String) -> Boolean, has: (String) -> Boolean): List<String> =
        chosen.filter { it == LIKED || exists(it) }.filterNot(has)

    /** Settings' line for the choice ([name] gets playlist ids; null: deleted). */
    fun describe(chosen: List<String>, name: (String) -> String?): String {
        val names = chosen.mapNotNull { if (it == LIKED) "Liked Songs" else name(it) }
        return if (names.isEmpty()) "Opens Add to playlist, so you pick each time." else "Adds the song to ${names.joinToString(", ")}. " +
            "Tap it again on a song that's already there to change its playlists."
    }
}
