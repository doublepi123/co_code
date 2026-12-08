package io.cocode.app.accessibility

import java.io.ByteArrayOutputStream
import java.io.InputStream

/** Largest request frame; large enough for typed text, small enough to bound a broken client. */
internal const val MAX_BRIDGE_FRAME_BYTES = 256 * 1024

/** Native transport is one bounded newline-delimited UTF-8 frame per authenticated connection. */
internal fun readBridgeFrame(input: InputStream): String? {
    val buffer = ByteArrayOutputStream()
    while (buffer.size() < MAX_BRIDGE_FRAME_BYTES) {
        val next = input.read()
        if (next < 0) return null
        if (next == 10) return buffer.toByteArray().decodeToString(throwOnInvalidSequence = true)
        buffer.write(next)
    }
    return null
}
