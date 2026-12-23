package io.github.realkhfan.onda.core

/** The mark at the end of a song row, like Spotify's: a heart when Liked Songs holds it, a ✓ when a playlist does, else ⊕. */
enum class RowMark(val label: String, val tip: String) {
    LIKED("In Liked Songs, change playlists", "In Liked Songs · change"),
    HELD("In a playlist, change playlists", "In a playlist · change"),
    NONE("Add to playlist", "Add to playlist");

    companion object {
        fun of(liked: Boolean, held: Boolean) = when {
            liked -> LIKED
            held -> HELD
            else -> NONE
        }
    }
}
