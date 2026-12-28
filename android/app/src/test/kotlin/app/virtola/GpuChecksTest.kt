package app.virtola

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GpuChecksTest {
    private fun probe(checks: String) = JSONObject("""{"ok":true,"checks":$checks}""")

    @Test
    fun dri3WhenBufferSharingWorks() {
        // sync failing does not stop DRI3: the buffers are what it needs.
        val p = probe(
            """{"external_memory":{"ok":true},"drm_modifiers":{"ok":true},
               "sync":{"ok":false,"why":"semaphores cannot be exported as sync_file"}}""",
        )
        assertNull(Checks.whyNoDri3(p))
    }

    @Test
    fun noDri3WithoutDmaBufs() {
        val p = probe(
            """{"external_memory":{"ok":false,"why":"no VK_EXT_external_memory_dma_buf"},
               "drm_modifiers":{"ok":true},"sync":{"ok":true}}""",
        )
        assertEquals("external_memory: no VK_EXT_external_memory_dma_buf", Checks.whyNoDri3(p))
    }

    @Test
    fun noDri3WithoutModifiers() {
        val p = probe("""{"external_memory":{"ok":true},"drm_modifiers":{"ok":false,"why":"an image with a modifier (-11)"}}""")
        assertEquals("drm_modifiers: an image with a modifier (-11)", Checks.whyNoDri3(p))
    }

    @Test
    fun unknownDecidesNothing() {
        // No probe, or one from before the checks: DRI3 is tried as before.
        assertNull(Checks.whyNoDri3(null))
        assertNull(Checks.whyNoDri3(JSONObject("""{"ok":true}""")))
        assertEquals(0, Checks.of(null).length())
    }

    @Test
    fun answers() {
        assertEquals("""{"ok":true}""", Checks.answer(null).toString())
        val no = Checks.answer("no render node")
        assertTrue(!no.getBoolean("ok"))
        assertEquals("no render node", no.getString("why"))
    }

    @Test
    fun checksAreCopied() {
        val p = probe("""{"sync":{"ok":true,"timeline":true}}""")
        val copy = Checks.of(p)
        copy.put("dri3", Checks.answer(null))
        // The probe's own object (kept in the cache) stays as it was.
        assertTrue(!p.getJSONObject("checks").has("dri3"))
    }
}
