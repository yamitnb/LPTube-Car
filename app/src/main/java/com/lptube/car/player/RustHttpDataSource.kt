package com.lptube.car.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import com.lptube.car.rust.RustBridge
import java.io.IOException
import java.nio.ByteBuffer

/**
 * Custom Media3 DataSource backed by Rust `reqwest` + `rustls` + `webpki-roots` over a reusable
 * DirectByteBuffer:
 * 1. Bypasses Android 6.0 outdated system SSL Root CA errors (`SSLHandshakeException`).
 * 2. Streams YouTube `googlevideo.com` using 512 KB HTTP Range chunks to prevent throttling.
 * 3. Zero Java `byte[]` JNI allocation per read, minimizing GC pauses on 1 GB RAM car head units.
 */
@OptIn(UnstableApi::class)
class RustHttpDataSource(
    private val userAgent: String
) : BaseDataSource(/* isNetwork = */ true) {

    class Factory(
        private val userAgentProvider: () -> String
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource = RustHttpDataSource(userAgentProvider())
    }

    private val directBuffer: ByteBuffer = ByteBuffer.allocateDirect(32 * 1024)
    private var currentUri: Uri? = null
    private var nativeHandle: Long = 0L
    private var opened = false

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        currentUri = dataSpec.uri
        val requestedLen = if (dataSpec.length == C.LENGTH_UNSET.toLong()) -1L else dataSpec.length

        val handleInfo = try {
            RustBridge.openNativeStream(
                url = dataSpec.uri.toString(),
                userAgent = userAgent,
                startOffset = dataSpec.position,
                requestedLength = requestedLen
            )
        } catch (t: Throwable) {
            throw IOException("RustHttpDataSource open failed: ${t.message}", t)
        }

        nativeHandle = handleInfo.handle
        opened = true
        transferStarted(dataSpec)

        return if (handleInfo.remainingLength >= 0L) {
            handleInfo.remainingLength
        } else {
            C.LENGTH_UNSET.toLong()
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (nativeHandle == 0L) return C.RESULT_END_OF_INPUT

        val toRead = minOf(length, directBuffer.capacity())
        val bytesRead = RustBridge.readNativeStream(nativeHandle, directBuffer, 0, toRead)

        return when {
            bytesRead == -1 -> C.RESULT_END_OF_INPUT
            bytesRead < -1 -> throw IOException("RustHttpDataSource chunk read error ($bytesRead)")
            bytesRead == 0 -> 0
            else -> {
                directBuffer.position(0)
                directBuffer.limit(bytesRead)
                directBuffer.get(buffer, offset, bytesRead)
                directBuffer.clear()
                bytesTransferred(bytesRead)
                bytesRead
            }
        }
    }

    override fun getUri(): Uri? = currentUri

    override fun close() {
        currentUri = null
        val h = nativeHandle
        nativeHandle = 0L
        if (h != 0L) {
            RustBridge.closeNativeStream(h)
        }
        if (opened) {
            opened = false
            transferEnded()
        }
    }
}
