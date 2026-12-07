package io.cocode.app.accessibility

import java.io.InputStream

/** Native transport is one bounded newline-delimited UTF-8 frame per authenticated connection. */
internal fun readBridgeFrame(input: InputStream): String? {
    val buffer = ByteArray(2048)
    var count = 0
    while (count < buffer.size) {
        val next = input.read()
        if (next < 0) return null
        if (next == 10) return buffer.decodeToString(0, count, throwOnInvalidSequence = true)
        buffer[count++] = next.toByte()
    }
    return null
}
