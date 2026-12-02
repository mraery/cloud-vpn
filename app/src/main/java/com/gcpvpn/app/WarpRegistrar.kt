package com.gcpvpn.app

import android.content.Context
import android.content.SharedPreferences
import com.wireguard.crypto.KeyPair
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

data class WarpAccount(
    val privateKey: String,
    val peerPublicKey: String,
    val addressV4: String,
    val addressV6: String
)

object WarpRegistrar {
    private const val PREFS = "cloud_vpn_prefs"
    private const val KEY_PRIVATE = "warp_private_key"
    private const val KEY_PEER_PUBLIC = "warp_peer_public_key"
    private const val KEY_ADDR_V4 = "warp_addr_v4"
    private const val KEY_ADDR_V6 = "warp_addr_v6"
    private const val KEY_ENDPOINT = "selected_endpoint"
    private const val KEY_AUTO_FAILOVER = "auto_failover"
    private const val KEY_IPV6_ENABLED = "ipv6_enabled"
    private const val KEY_USE_CUSTOM = "use_custom_config"
    private const val KEY_CUSTOM_CONFIG = "custom_config_text"

    private const val DEFAULT_WARP_PUBKEY = "bmXOC+F1FxEMF9dyiK2H5/1SUtzH0JuVo51h2wPfgyo="

    val ENDPOINTS = listOf(
        "Otomatik (En Hızlı)" to "AUTO",
        "Cloudflare 162.159.192.1:2408" to "162.159.192.1:2408",
        "Cloudflare 162.159.192.8:500 (UDP 500)" to "162.159.192.8:500",
        "Cloudflare 162.159.192.10:4500 (UDP 4500)" to "162.159.192.10:4500",
        "Cloudflare 162.159.193.10:1701 (UDP 1701)" to "162.159.193.10:1701",
        "Cloudflare 162.159.195.1:854 (UDP 854)" to "162.159.195.1:854",
        "Cloudflare 188.114.96.1:2408" to "188.114.96.1:2408",
        "Cloudflare 188.114.97.1:500 (UDP 500)" to "188.114.97.1:500",
        "Cloudflare 188.114.98.1:4500 (UDP 4500)" to "188.114.98.1:4500",
        "Cloudflare 188.114.99.1:1701 (UDP 1701)" to "188.114.99.1:1701",
        "engage.cloudflareclient.com:2408" to "engage.cloudflareclient.com:2408",
        "engage.cloudflareclient.com:500" to "engage.cloudflareclient.com:500",
        "engage.cloudflareclient.com:4500" to "engage.cloudflareclient.com:4500"
    )

    val FAILOVER_CANDIDATES = listOf(
        "162.159.192.8:500",
        "162.159.192.10:4500",
        "162.159.192.1:2408",
        "188.114.97.1:500",
        "188.114.98.1:4500",
        "162.159.193.10:1701",
        "162.159.195.1:854",
        "188.114.96.1:2408",
        "engage.cloudflareclient.com:2408",
        "engage.cloudflareclient.com:500"
    )

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun getSavedAccount(context: Context): WarpAccount? {
        val p = prefs(context)
        val priv = p.getString(KEY_PRIVATE, null) ?: return null
        val pub = p.getString(KEY_PEER_PUBLIC, DEFAULT_WARP_PUBKEY) ?: DEFAULT_WARP_PUBKEY
        val v4 = p.getString(KEY_ADDR_V4, "172.16.0.2") ?: "172.16.0.2"
        val v6 = p.getString(KEY_ADDR_V6, "") ?: ""
        return WarpAccount(priv, pub, v4, v6)
    }

    fun saveAccount(context: Context, account: WarpAccount) {
        prefs(context).edit()
            .putString(KEY_PRIVATE, account.privateKey)
            .putString(KEY_PEER_PUBLIC, account.peerPublicKey)
            .putString(KEY_ADDR_V4, account.addressV4)
            .putString(KEY_ADDR_V6, account.addressV6)
            .apply()
    }

    fun getSelectedEndpoint(context: Context): String =
        prefs(context).getString(KEY_ENDPOINT, "AUTO") ?: "AUTO"

    fun setSelectedEndpoint(context: Context, endpoint: String) {
        prefs(context).edit().putString(KEY_ENDPOINT, endpoint).apply()
    }

    fun isIpv6Enabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_IPV6_ENABLED, false)

    fun setIpv6Enabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_IPV6_ENABLED, enabled).apply()
    }

    fun isUseCustomConfig(context: Context): Boolean =
        prefs(context).getBoolean(KEY_USE_CUSTOM, false)

    fun setUseCustomConfig(context: Context, useCustom: Boolean) {
        prefs(context).edit().putBoolean(KEY_USE_CUSTOM, useCustom).apply()
    }

    fun getCustomConfig(context: Context): String =
        prefs(context).getString(KEY_CUSTOM_CONFIG, "") ?: ""

    fun setCustomConfig(context: Context, text: String) {
        prefs(context).edit().putString(KEY_CUSTOM_CONFIG, text.trim()).apply()
    }

    fun buildWarpConfig(account: WarpAccount, endpoint: String, ipv6Enabled: Boolean): String {
        val addrLine = if (ipv6Enabled && account.addressV6.isNotBlank()) {
            "${account.addressV4}/32, ${account.addressV6}/128"
        } else {
            "${account.addressV4}/32"
        }
        val dnsLine = if (ipv6Enabled) {
            "1.1.1.1, 1.0.0.1, 2606:4700:4700::1111"
        } else {
            "1.1.1.1, 1.0.0.1"
        }
        val allowedIps = if (ipv6Enabled) "0.0.0.0/0, ::/0" else "0.0.0.0/0"

        return """
            [Interface]
            PrivateKey = ${account.privateKey}
            Address = $addrLine
            DNS = $dnsLine
            MTU = 1280

            [Peer]
            PublicKey = ${account.peerPublicKey}
            AllowedIPs = $allowedIps
            Endpoint = $endpoint
            PersistentKeepalive = 25
        """.trimIndent()
    }

    suspend fun registerFreshAccount(context: Context): Result<WarpAccount> = withContext(Dispatchers.IO) {
        val keyPair = KeyPair()
        val privateKeyB64 = keyPair.privateKey.toBase64()
        val publicKeyB64 = keyPair.publicKey.toBase64()

        val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val body = JSONObject().apply {
            put("key", publicKeyB64)
            put("install_id", "")
            put("fcm_token", "")
            put("tos", sdf.format(Date()))
            put("model", "Android")
            put("type", "Android")
            put("locale", "tr_TR")
        }.toString()

        val apiUrls = listOf(
            "https://api.cloudflareclient.com/v0a2158/reg",
            "https://api.cloudflareclient.com/v0a2405/reg"
        )

        var lastError: Exception? = null
        for (apiUrl in apiUrls) {
            try {
                val conn = (URL(apiUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 8000
                    readTimeout = 8000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                    setRequestProperty("User-Agent", "okhttp/3.12.1")
                    setRequestProperty("CF-Client-Version", "a-6.10-2158")
                }
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(body) }

                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val respText = BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() }
                conn.disconnect()

                if (code in 200..299) {
                    val json = JSONObject(respText)
                    val cfg = json.getJSONObject("config")
                    val iface = cfg.getJSONObject("interface").getJSONObject("addresses")
                    val v4 = iface.optString("v4", "172.16.0.2").substringBefore("/")
                    val v6 = iface.optString("v6", "").substringBefore("/")
                    val peerPub = cfg.getJSONArray("peers")
                        .getJSONObject(0)
                        .optString("public_key", DEFAULT_WARP_PUBKEY)

                    val account = WarpAccount(
                        privateKey = privateKeyB64,
                        peerPublicKey = peerPub,
                        addressV4 = v4,
                        addressV6 = v6
                    )
                    saveAccount(context, account)
                    return@withContext Result.success(account)
                } else {
                    lastError = Exception("WARP API HTTP $code")
                }
            } catch (e: Exception) {
                lastError = e
            }
        }
        Result.failure(lastError ?: Exception("WARP kaydı başarısız"))
    }
}
