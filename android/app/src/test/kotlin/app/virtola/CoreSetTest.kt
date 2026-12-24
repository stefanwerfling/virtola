package app.virtola

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Which cores a machine with a core limit runs on (MachineLimits, CoreSet). */
class CoreSetTest {
    /** The Galaxy S23's cores: three small, four middle, one prime (max kHz). */
    private val s23 = listOf(2016000L, 2016000, 2016000, 2803200, 2803200, 2803200, 2803200, 3360000)

    @Test
    fun fastestCoresFirst() {
        assertEquals(listOf(7), CoreSet.fastest(1, s23))
        assertEquals(listOf(4, 5, 6, 7), CoreSet.fastest(4, s23))
        assertEquals(listOf(3, 4, 5, 6, 7), CoreSet.fastest(5, s23))
        // Among equally fast ones, the higher numbered.
        assertEquals(listOf(2, 3, 4, 5, 6, 7), CoreSet.fastest(6, s23))
    }

    @Test
    fun noLimit() {
        assertNull(CoreSet.fastest(0, s23))
        assertNull(CoreSet.fastest(8, s23))
        assertNull(CoreSet.fastest(12, s23))
    }

    @Test
    fun unknownSpeeds() {
        // Without cpufreq: the highest numbered, which phones give the big cores.
        assertEquals(listOf(6, 7), CoreSet.fastest(2, List(8) { 0L }))
    }

    @Test
    fun coreLists() {
        assertEquals(setOf(0, 1, 2, 5), CoreSet.parseList("0-2,5"))
        assertEquals(setOf(4, 5, 6, 7), CoreSet.parseList("4-7"))
        assertEquals(setOf(3), CoreSet.parseList(" 3 "))
        assertEquals(emptySet<Int>(), CoreSet.parseList(""))
    }
}
