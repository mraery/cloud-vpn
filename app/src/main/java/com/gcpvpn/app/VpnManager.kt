package com.gcpvpn.app

import android.content.Context
import android.content.Intent
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.StringReader
import java.net.HttpURLConnection
import java.net.URL

data class VpnStats(
    val rxBytes: Long = 0L,
    val txBytes: Long = 0L
)

data class TraceResult(
    val ok: Boolean,
    val ip: String = "",
    val loc: String = "",
    val warp: String = "",
    val latencyMs: Long = 0L,
    val error: String = ""
)

object VpnManager {
    private lateinit var appContext: Context
    private lateinit var backend: GoBackend

    @Volatile
    var currentState: Tunnel.State = Tunnel.State.DOWN
        private set

    @Volatile
    var activeEndpoint: String = "-"
        private set

    @Volatile
    var connectedAtMs: Long = 0L
        private set

    var onStateChanged: ((Tunnel.State) -> Unit)? = null

    private val tunnel = object : Tunnel {
        override fun getName(): String = "cloudvpn"
        override fun onStateChange(newState: Tunnel.State) {
            currentState = newState
            if (newState == Tunnel.State.DOWN) {
                connectedAtMs = 0L
            }
            onStateChanged?.invoke(newState)
        }
    }

    fun init(context: Context) {
        appContext = context.applicationContext
        backend = GoBackend(appContext)
    }

    fun prepareVpnIntent(): Intent? = GoBackend.VpnService.prepare(appContext)

    fun isConnected(): Boolean = currentState == Tunnel.State.UP

    suspend fun connect(
        onProgress: (String) -> Unit
    ): Result<String> = withContext(Dispatchers.IO) {
        try {
            if (WarpRegistrar.isUseCustomConfig(appContext)) {
                val raw = WarpRegistrar.getCustomConfig(appContext)
                if (raw.isBlank()) {
                    return@withContext Result.failure(Exception("Özel WireGuard config boş!"))
                }
                onProgress("Özel config ile bağlanılıyor...")
                val cfg = Config.parse(BufferedReader(StringReader(raw)))
                val ep = cfg.peers.firstOrNull()?.endpoint?.map { it.toString() }?.orElse("Özel") ?: "Özel"
                backend.setState(tunnel, Tunnel.State.UP, cfg)
                activeEndpoint = ep
                connectedAtMs = System.currentTimeMillis()
                return@withContext Result.success(ep)
            }

            // Ensure we have a fresh personal WARP account
            var account = WarpRegistrar.getSavedAccount(appContext)
            if (account == null) {
                onProgress("Yeni WARP anahtarı oluşturuluyor...")
                val reg = WarpRegistrar.registerFreshAccount(appContext)
                account = reg.getOrElse {
                    return@withContext Result.failure(
                        Exception("WARP anahtarı alınamadı: ${it.message}. İnternet bağlantını kontrol et.")
                    )
                }
            }

            val ipv6 = WarpRegistrar.isIpv6Enabled(appContext)
            val selected = WarpRegistrar.getSelectedEndpoint(appContext)
            val candidates = if (selected == "AUTO") {
                WarpRegistrar.FAILOVER_CANDIDATES
            } else {
                listOf(selected) + WarpRegistrar.FAILOVER_CANDIDATES.filter { it != selected }.take(4)
            }

            var lastError: String? = null
            for ((idx, endpoint) in candidates.withIndex()) {
                try {
                    onProgress("Deneniyor (${idx + 1}/${candidates.size}): $endpoint")
                    val configText = WarpRegistrar.buildWarpConfig(account, endpoint, ipv6)
                    val cfg = Config.parse(BufferedReader(StringReader(configText)))

                    // Ensure clean state before each attempt
                    try {
                        backend.setState(tunnel, Tunnel.State.DOWN, null)
                    } catch (_: Exception) {
                    }

                    backend.setState(tunnel, Tunnel.State.UP, cfg)
                    activeEndpoint = endpoint

                    // Trigger handshake and verify real RX traffic
                    val verified = verifyHandshakeAndTraffic()
                    if (verified) {
                        connectedAtMs = System.currentTimeMillis()
                        return@withContext Result.success(endpoint)
                    } else {
                        lastError = "$endpoint yanıt vermedi (el sıkışma yok)"
                    }
                } catch (e: Exception) {
                    lastError = "$endpoint hata: ${e.message}"
                }
            }

            // All candidates failed — clean up tunnel
            try {
                backend.setState(tunnel, Tunnel.State.DOWN, null)
            } catch (_: Exception) {
            }
            Result.failure(Exception("Hiçbir sunucudan el sıkışma alınamadı. Son hata: ${lastError ?: "bilinmiyor"}"))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private suspend fun verifyHandshakeAndTraffic(): Boolean {
        // Kick traffic through tunnel to initiate WireGuard handshake
        val probeOk = probeTraceQuick()
        if (probeOk) return true

        // Also check WireGuard stats for rxBytes > 0 over 2.5s
        repeat(5) {
            delay(500)
            val stats = getStatsInternal()
            if (stats.rxBytes > 0L) {
                return true
            }
        }
        return false
    }

    private fun probeTraceQuick(): Boolean {
        return try {
            val conn = (URL("https://1.1.1.1/cdn-cgi/trace").openConnection() as HttpURLConnection).apply {
                connectTimeout = 2800
                readTimeout = 2800
                requestMethod = "GET"
            }
            val code = conn.responseCode
            conn.disconnect()
            code in 200..399
        } catch (_: Exception) {
            false
        }
    }

    suspend fun disconnect(): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            backend.setState(tunnel, Tunnel.State.DOWN, null)
            connectedAtMs = 0L
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun getStatsInternal(): VpnStats {
        return try {
            val stats = backend.getStatistics(tunnel)
            VpnStats(rxBytes = stats.totalRx(), txBytes = stats.totalTx())
        } catch (_: Exception) {
            VpnStats()
        }
    }

    suspend fun getStats(): VpnStats = withContext(Dispatchers.IO) {
        getStatsInternal()
    }

    suspend fun testConnectivity(): TraceResult = withContext(Dispatchers.IO) {
        val start = System.currentTimeMillis()
        try {
            val conn = (URL("https://1.1.1.1/cdn-cgi/trace").openConnection() as HttpURLConnection).apply {
                connectTimeout = 5000
                readTimeout = 5000
                requestMethod = "GET"
            }
            val body = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
            conn.disconnect()
            val elapsed = System.currentTimeMillis() - start

            val map = body.lines()
                .mapNotNull { line ->
                    val idx = line.indexOf('=')
                    if (idx > 0) line.substring(0, idx) to line.substring(idx + 1) else null
                }.toMap()

            TraceResult(
                ok = true,
                ip = map["ip"] ?: "?",
                loc = map["loc"] ?: "?",
                warp = map["warp"] ?: "off",
                latencyMs = elapsed
            )
        } catch (e: Exception) {
            TraceResult(ok = false, error = e.message ?: "Bağlantı yok")
        }
    }
}
