package io.github.realkhfan.onda.desktop

/**
 * What a mouse's extra buttons mean, by Compose's button index (AWT's button number - 1). On Linux, Java reads X11 buttons and
 * moves those above 5 down by two: a sideways wheel (X11 6/7, the MX Master's thumb wheel) arrives as indexes 3/4, which Compose
 * calls "Back"/"Forward"; the side buttons (X11 8/9) arrive as 5/6. Some setups shift them once more (7/8). Onda is for Linux.
 */
object MouseButtons {
    /** -1 back, 1 forward, 0 neither. */
    fun step(index: Int): Int = when (index) {
        5, 7 -> -1
        6, 8 -> 1
        else -> 0
    }

    /** -1 left, 1 right, 0 neither: a sideways wheel's notch. */
    fun sideways(index: Int): Int = when (index) {
        3 -> -1
        4 -> 1
        else -> 0
    }
}
