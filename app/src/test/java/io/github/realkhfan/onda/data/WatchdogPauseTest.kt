package io.github.realkhfan.onda.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Onda's own hang notes: a real stall counts; Android pausing all of Onda in the background doesn't (an 86 s "hang" before). */
class WatchdogPauseTest {
    @Test fun aStuckScreenThreadIsNoted() = assertEquals(3_000L, Watchdog.stalledFor(slept = 500, waited = 3_000))

    @Test fun aShortWaitIsNot() = assertNull(Watchdog.stalledFor(slept = 510, waited = 1_200))

    @Test fun beingPausedInTheBackgroundIsNot() = assertNull(Watchdog.stalledFor(slept = 86_000, waited = 86_500))
}
