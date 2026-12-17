package com.lptube.car.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import com.lptube.car.rust.RustBridge
import java.io.IOException
import java.nio.ByteBuffer

/**
 * Dual-Engine Resilient Media3 DataSource:
 * - Primary: Rust `reqwest` + `rustls` + `webpki-roots` over 512 KB HTTP Range chunks (solves
 *   Android 6.0 expired SSL Root CAs and prevents YouTube single-GET throttling).
 * - Automatic Fallback: Media3 `DefaultHttpDataSource` (routes via Android's Java network `netId`
 *   when the Car Head Unit is simultaneously connected to a no-internet Wi-Fi Dashcam + 4G SIM).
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
    private var fallbackDelegate: DataSource? = null
    private var opened = false

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        currentUri = dataSpec.uri

        if (RustBridge.isAvailable) {
            val requestedLen = if (dataSpec.length == C.LENGTH_UNSET.toLong()) -1L else dataSpec.length
            val rustOpen = runCatching {
                RustBridge.openNativeStream(
                    url = dataSpec.uri.toString(),
                    userAgent = userAgent,
                    startOffset = dataSpec.position,
                    requestedLength = requestedLen
                )
            }
            if (rustOpen.isSuccess) {
                val handleInfo = rustOpen.getOrThrow()
                nativeHandle = handleInfo.handle
                opened = true
                transferStarted(dataSpec)
                return if (handleInfo.remainingLength >= 0L) {
                    handleInfo.remainingLength
                } else {
                    C.LENGTH_UNSET.toLong()
                }
            }
        }

        // Seamless fallback to Android JVM HTTP stack
        val delegate = DefaultHttpDataSource.Factory()
            .setUserAgent(userAgent)
            .setConnectTimeoutMs(10_000)
            .setReadTimeoutMs(15_000)
            .setAllowCrossProtocolRedirects(true)
            .createDataSource()

        fallbackDelegate = delegate
        val len = delegate.open(dataSpec)
        opened = true
        transferStarted(dataSpec)
        return len
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0

        fallbackDelegate?.let { delegate ->
            val n = delegate.read(buffer, offset, length)
            if (n > 0) bytesTransferred(n)
            return n
        }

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

    override fun getUri(): Uri? = fallbackDelegate?.uri ?: currentUri

    override fun close() {
        currentUri = null
        val delegate = fallbackDelegate
        fallbackDelegate = null
        if (delegate != null) {
            runCatching { delegate.close() }
        }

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
