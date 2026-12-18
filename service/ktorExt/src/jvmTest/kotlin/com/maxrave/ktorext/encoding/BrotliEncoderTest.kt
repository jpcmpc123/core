package com.maxrave.ktorext.encoding

import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.readRemaining
import io.ktor.utils.io.writeFully
import io.ktor.utils.io.close
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.io.readByteArray
import kotlin.test.Test
import kotlin.test.assertEquals

class BrotliEncoderTest {
    @Test
    fun decodesSmallStreamWithoutRace() =
        runBlocking {
            repeat(50) {
                val src = ByteChannel()
                val out = BrotliEncoder.decode(src, Dispatchers.IO)
                src.writeFully(byteArrayOf(0x0b, 0x00, 0x80.toByte(), 0x61, 0x03))
                src.close()
                val text = withTimeout(5_000) { out.readRemaining().readByteArray().decodeToString() }
                assertEquals("a", text)
            }
        }
}
