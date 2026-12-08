package io.cocode.app.accessibility

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BridgeFrameTest {
    @Test fun decodesUtf8AndReadsOnlyOneFrame() {
        val input = "{\"标记\": true}\nnext\n".byteInputStream()
        assertEquals("{\"标记\": true}", readBridgeFrame(input))
        assertEquals("next", readBridgeFrame(input))
    }

    @Test fun rejectsTruncatedAndOverlongFrames() {
        assertNull(readBridgeFrame("partial".byteInputStream()))
        assertNull(readBridgeFrame(("a".repeat(MAX_BRIDGE_FRAME_BYTES) + "\n").byteInputStream()))
        val longest = MAX_BRIDGE_FRAME_BYTES - 1
        assertEquals(longest, readBridgeFrame(("a".repeat(longest) + "\n").byteInputStream())?.length)
    }

    @Test(expected = java.nio.charset.CharacterCodingException::class)
    fun rejectsMalformedUtf8() {
        readBridgeFrame(byteArrayOf(0xff.toByte(), 10).inputStream())
    }
}
