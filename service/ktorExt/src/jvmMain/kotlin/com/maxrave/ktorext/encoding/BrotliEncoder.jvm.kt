package com.maxrave.ktorext.encoding

import io.ktor.util.ContentEncoder
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.jvm.javaio.toInputStream
import io.ktor.utils.io.writeFully
import io.ktor.utils.io.writer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import org.brotli.dec.BrotliInputStream
import kotlin.coroutines.CoroutineContext

object BrotliEncoder : ContentEncoder {
    override val name: String = "br"

    override fun decode(
        source: ByteReadChannel,
        coroutineContext: CoroutineContext,
    ): ByteReadChannel =
        CoroutineScope(coroutineContext)
            .writer(Dispatchers.IO, autoFlush = false) {
                if (!source.awaitContent()) {
                    source.closedCause?.let { throw it }
                    return@writer
                }
                val brotliStream =
                    try {
                        BrotliInputStream(source.toInputStream(coroutineContext[Job]))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        source.closedCause?.let { throw it }
                        throw e
                    }
                try {
                    val buffer = ByteArray(8192)
                    while (true) {
                        val bytesRead =
                            try {
                                brotliStream.read(buffer)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Throwable) {
                                source.closedCause?.let { throw it }
                                throw e
                            }
                        if (bytesRead <= 0) {
                            if (bytesRead < 0) break
                            continue
                        }
                        channel.writeFully(buffer, 0, bytesRead)
                    }
                    channel.flush()
                } finally {
                    runCatching { brotliStream.close() }
                }
            }.channel

    override fun encode(
        source: ByteReadChannel,
        coroutineContext: CoroutineContext,
    ): ByteReadChannel = throw UnsupportedOperationException("Encode not implemented by the library yet.")

    override fun encode(
        source: ByteWriteChannel,
        coroutineContext: CoroutineContext,
    ): ByteWriteChannel = throw UnsupportedOperationException("Encode not implemented by the library yet.")
}

actual fun createBrotliEncoder(): ContentEncoder = BrotliEncoder