package app.virtola

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UbwcHintTest {
    private val key = "Adreno740v2|5.15|abc"
    private val test = JSONObject().put("frames", 100)

    @Test
    fun startsWithTurnipsDefault() {
        val state = UbwcHint.State.of(null, key)
        assertEquals("default", state.setting)
        assertFalse(state.passed)
        assertEquals(emptyMap<String, String>(), UbwcHint.env(state.setting))
    }

    @Test
    fun passedSettingIsKept() {
        val state = UbwcHint.State.of(null, key).after(test, 0)
        assertTrue(state.passed)
        assertEquals("default", state.setting)
        assertEquals(1, state.tests.length())
    }

    @Test
    fun failuresMoveOnUntilUbwcIsOff() {
        var state = UbwcHint.State.of(null, key)
        val seen = mutableListOf(state.setting)
        repeat(4) {
            state = state.after(test, 3)
            seen += state.setting
            assertFalse(state.passed)
        }
        assertEquals(listOf("default", "1", "0", "noubwc", "noubwc"), seen)
        assertEquals(mapOf("TU_UBWC_FLAG_HINT" to "1"), UbwcHint.env("1"))
        assertEquals(mapOf("TU_UBWC_FLAG_HINT" to "0"), UbwcHint.env("0"))
        assertEquals(mapOf("TU_DEBUG" to "noubwc"), UbwcHint.env("noubwc"))
    }

    @Test
    fun savedStateOnlyForTheSameKey() {
        val saved = UbwcHint.State.of(null, key).after(test, 1).after(test, 0).json()
        val same = UbwcHint.State.of(saved, key)
        assertEquals("1", same.setting)
        assertTrue(same.passed)
        assertEquals(2, same.tests.length())
        // A new driver (kernel) or Turnip starts over.
        val other = UbwcHint.State.of(saved, "Adreno740v2|5.15|def")
        assertEquals("default", other.setting)
        assertFalse(other.passed)
        // An unknown setting (from a newer app) too.
        assertEquals("default", UbwcHint.State.of(JSONObject(saved.toString()).put("setting", "x"), key).setting)
    }

    @Test
    fun failuresFromTheProbesAnswer() {
        fun answer(ubwc: String) = JSONObject("""{"ok":true,"device":"Turnip","ubwc":$ubwc}""")
        assertEquals(0L, UbwcHint.failures(answer("""{"frames":1000,"zero_reads":0,"wrong_reads":0}""")))
        assertEquals(5L, UbwcHint.failures(answer("""{"frames":1000,"zero_reads":3,"wrong_reads":2}""")))
        // No frames, no answer or Vulkan failing say nothing.
        assertNull(UbwcHint.failures(answer("""{"frames":0,"zero_reads":0,"wrong_reads":0}""")))
        assertNull(UbwcHint.failures(null))
        assertNull(UbwcHint.failures(JSONObject("""{"ok":false,"step":"vkCreateDevice"}""")))
    }

    @Test
    fun reportIsACopy() {
        val state = UbwcHint.State.of(null, key).after(test, 1)
        val report = state.report()
        report.getJSONArray("tests").put(1)
        assertEquals(1, state.tests.length())
        assertEquals("1", report.getString("setting"))
    }
}
