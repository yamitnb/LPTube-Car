package com.lptube.car.player

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Socket
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Automotive Network & Android 6.0 TLS 1.2 Helper:
 * 1. Solves the classic Car Head Unit dual-network trap where Wi-Fi is connected to a no-internet
 *    Dashcam (70mai / VietMap) or Wireless CarPlay dongle while Internet is on the 4G SIM card.
 *    Calls `ConnectivityManager.bindProcessToNetwork(...)` (API 23+) so BOTH native Rust sockets
 *    and ExoPlayer route over the working 4G SIM automatically.
 * 2. Enables TLSv1.2 explicitly on Android 6.0 / 7.0 (`SDK_INT < 26`) `HttpsURLConnection` sockets.
 */
object CarNetworkHelper {

    fun ensureInternetNetworkBound(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        runCatching {
            val cm = context.applicationContext
                .getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return

            val active = cm.activeNetwork
            val activeCaps = active?.let { cm.getNetworkCapabilities(it) }
            val activeIsValidated = activeCaps != null &&
                activeCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                activeCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)

            if (activeIsValidated) {
                // Default route already has validated internet; leave OS routing untouched
                cm.bindProcessToNetwork(null)
                return
            }

            // Active network might be a no-internet Wi-Fi Dashcam! Search all networks for 4G / validated internet.
            var bestCandidate: Network? = null
            var bestScore = -1

            @Suppress("DEPRECATION")
            for (net in cm.allNetworks) {
                val caps = cm.getNetworkCapabilities(net) ?: continue
                if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue

                var score = 1
                if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) score += 10
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) score += 5
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) score += 4

                if (score > bestScore) {
                    bestScore = score
                    bestCandidate = net
                }
            }

            if (bestCandidate != null && bestCandidate != active && bestScore >= 6) {
                cm.bindProcessToNetwork(bestCandidate)
            } else {
                cm.bindProcessToNetwork(null)
            }
        }
    }

    fun upgradeHttpsConnectionForAndroid6(conn: HttpURLConnection) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O && conn is HttpsURLConnection) {
            runCatching {
                val ctx = SSLContext.getInstance("TLSv1.2")
                ctx.init(null, null, null)
                conn.sslSocketFactory = Tls12SocketFactory(ctx.socketFactory)
            }
        }
    }

    private class Tls12SocketFactory(private val delegate: SSLSocketFactory) : SSLSocketFactory() {
        override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites
        override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites

        private fun patch(s: Socket): Socket {
            if (s is SSLSocket) {
                runCatching {
                    val supported = s.supportedProtocols
                    val want = supported.filter { it == "TLSv1.2" || it == "TLSv1.3" }
                    if (want.isNotEmpty()) {
                        s.enabledProtocols = want.toTypedArray()
                    }
                }
            }
            return s
        }

        override fun createSocket(s: Socket?, host: String?, port: Int, autoClose: Boolean): Socket =
            patch(delegate.createSocket(s, host, port, autoClose))

        override fun createSocket(host: String?, port: Int): Socket =
            patch(delegate.createSocket(host, port))

        override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
            patch(delegate.createSocket(host, port, localHost, localPort))

        override fun createSocket(host: InetAddress?, port: Int): Socket =
            patch(delegate.createSocket(host, port))

        override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
            patch(delegate.createSocket(address, port, localAddress, localPort))
    }
}
