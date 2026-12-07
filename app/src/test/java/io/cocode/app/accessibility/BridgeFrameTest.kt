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
        assertNull(readBridgeFrame(("a".repeat(2048) + "\n").byteInputStream()))
        assertEquals(2047, readBridgeFrame(("a".repeat(2047) + "\n").byteInputStream())?.length)
    }

    @Test(expected = java.nio.charset.CharacterCodingException::class)
    fun rejectsMalformedUtf8() {
        readBridgeFrame(byteArrayOf(0xff.toByte(), 10).inputStream())
    }
}
