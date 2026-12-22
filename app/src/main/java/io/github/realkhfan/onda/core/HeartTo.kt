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
     * The heart opens Add to playlist with these ticked: where the song already is ([had], [wasLiked]), plus the places chosen in
     * Settings that still exist ([exists] gets playlist ids). Done saves; nothing is added without you seeing it (before, a song
     * liked from its menu went into a chosen playlist silently).
     */
    fun ticks(had: Set<String>, wasLiked: Boolean, chosen: List<String>, exists: (String) -> Boolean, canLike: Boolean): Pair<Set<String>, Boolean> =
        (had + chosen.filter { it != LIKED && exists(it) }) to (wasLiked || (canLike && LIKED in chosen))

    /** Settings' line for the choice ([name] gets playlist ids; null: deleted). */
    fun describe(chosen: List<String>, name: (String) -> String?): String {
        val names = chosen.mapNotNull { if (it == LIKED) "Liked Songs" else name(it) }
        return if (names.isEmpty()) "Opens Add to playlist, so you pick each time." else "Opens Add to playlist with ${names.joinToString(", ")} " +
            "already ticked: Done adds it there."
    }
}
