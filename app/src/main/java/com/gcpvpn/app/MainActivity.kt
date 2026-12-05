package com.gcpvpn.app

import android.app.Activity
import android.os.Bundle
import android.text.InputType
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.gcpvpn.app.databinding.ActivityMainBinding
import com.wireguard.android.backend.Tunnel
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var isBusy = false
    private var statsJob: Job? = null

    private val stateListener: (Tunnel.State) -> Unit = { state ->
        runOnUiThread {
            if (!isBusy) {
                updateUiState(state)
            }
        }
    }

    companion object {
        private const val KEY_TRACE_INFO = "trace_info"
        private const val KEY_RX_TEXT = "rx_text"
        private const val KEY_TX_TEXT = "tx_text"
    }

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            startVpnConnect()
        } else {
            toast("VPN izni verilmedi.")
            updateUiState(Tunnel.State.DOWN)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val baseLeft = binding.root.paddingLeft
        val baseTop = binding.root.paddingTop
        val baseRight = binding.root.paddingRight
        val baseBottom = binding.root.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(
                baseLeft + insets.left,
                baseTop + insets.top,
                baseRight + insets.right,
                baseBottom + insets.bottom
            )
            windowInsets
        }

        if (savedInstanceState != null) {
            savedInstanceState.getString(KEY_TRACE_INFO)?.let { binding.tvTraceInfo.text = it }
            savedInstanceState.getString(KEY_RX_TEXT)?.let { binding.tvRx.text = it }
            savedInstanceState.getString(KEY_TX_TEXT)?.let { binding.tvTx.text = it }
        }

        VpnManager.onStateChanged = stateListener

        binding.btnPower.setOnClickListener {
            if (isBusy) return@setOnClickListener
            if (VpnManager.isConnected()) {
                disconnectVpn()
            } else {
                requestAndConnect()
            }
        }

        binding.btnEndpoint.setOnClickListener {
            showEndpointDialog()
        }

        binding.btnRefreshKey.setOnClickListener {
            if (isBusy) return@setOnClickListener
            refreshWarpKey()
        }

        binding.btnCustomConfig.setOnClickListener {
            showCustomConfigDialog()
        }

        binding.btnTest.setOnClickListener {
            runConnectivityTest()
        }

        refreshEndpointLabel()
        updateUiState(VpnManager.currentState)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_TRACE_INFO, binding.tvTraceInfo.text?.toString())
        outState.putString(KEY_RX_TEXT, binding.tvRx.text?.toString())
        outState.putString(KEY_TX_TEXT, binding.tvTx.text?.toString())
    }

    override fun onDestroy() {
        super.onDestroy()
        if (VpnManager.onStateChanged === stateListener) {
            VpnManager.onStateChanged = null
        }
    }

    override fun onResume() {
        super.onResume()
        refreshEndpointLabel()
        updateUiState(VpnManager.currentState)
        startStatsLoop()
    }

    override fun onPause() {
        super.onPause()
        statsJob?.cancel()
    }

    private fun requestAndConnect() {
        val intent = VpnManager.prepareVpnIntent()
        if (intent != null) {
            vpnPermissionLauncher.launch(intent)
        } else {
            startVpnConnect()
        }
    }

    private fun startVpnConnect() {
        isBusy = true
        setConnectingUi("Bağlanılıyor...")

        lifecycleScope.launch {
            val result = VpnManager.connect { progress ->
                runOnUiThread {
                    binding.tvHint.text = progress
                }
            }
            isBusy = false
            result.onSuccess { endpoint ->
                binding.tvEndpoint.text = endpoint
                updateUiState(Tunnel.State.UP)
                toast("Bağlandı: $endpoint")
                runConnectivityTest()
            }.onFailure { err ->
                updateUiState(Tunnel.State.DOWN)
                binding.tvHint.text = err.message ?: "Bağlantı başarısız"
                toast("Bağlantı hatası: ${err.message}")
            }
        }
    }

    private fun disconnectVpn() {
        isBusy = true
        binding.tvHint.text = "Bağlantı kesiliyor..."
        lifecycleScope.launch {
            VpnManager.disconnect()
            isBusy = false
            updateUiState(Tunnel.State.DOWN)
            binding.tvRx.text = "0 B"
            binding.tvTx.text = "0 B"
            binding.tvTraceInfo.text = "Bağlantı kesildi"
        }
    }

    private fun refreshWarpKey() {
        isBusy = true
        binding.tvHint.text = "Yeni WARP anahtarı alınıyor..."
        lifecycleScope.launch {
            if (VpnManager.isConnected()) {
                VpnManager.disconnect()
            }
            val res = WarpRegistrar.registerFreshAccount(this@MainActivity)
            isBusy = false
            res.onSuccess {
                WarpRegistrar.setUseCustomConfig(this@MainActivity, false)
                refreshEndpointLabel()
                updateUiState(Tunnel.State.DOWN)
                binding.tvTraceInfo.text = "Yeni kişisel WARP anahtarı kaydedildi ✓"
                toast("Yeni WARP anahtarı oluşturuldu!")
            }.onFailure { err ->
                updateUiState(Tunnel.State.DOWN)
                binding.tvTraceInfo.text = "Anahtar alınamadı: ${err.message}"
                toast("Hata: ${err.message}")
            }
        }
    }

    private fun runConnectivityTest() {
        binding.tvTraceInfo.text = "Bağlantı test ediliyor..."
        lifecycleScope.launch {
            val trace = VpnManager.testConnectivity()
            if (trace.ok) {
                val warpText = if (trace.warp == "on" || trace.warp == "plus") "WARP AKTİF ✓" else "WARP kapalı"
                binding.tvTraceInfo.text = "IP: ${trace.ip} (${trace.loc}) • $warpText • ${trace.latencyMs} ms"
            } else {
                binding.tvTraceInfo.text = "Test başarısız: ${trace.error}"
            }
        }
    }

    private fun showEndpointDialog() {
        val items = WarpRegistrar.ENDPOINTS.map { it.first }.toTypedArray() + "Özel IP:Port Gir..."
        val current = WarpRegistrar.getSelectedEndpoint(this)
        val checkedIdx = WarpRegistrar.ENDPOINTS.indexOfFirst { it.second == current }.coerceAtLeast(0)

        AlertDialog.Builder(this)
            .setTitle("WARP Sunucu / Port Seç")
            .setSingleChoiceItems(items, checkedIdx) { dialog, which ->
                if (which == items.lastIndex) {
                    dialog.dismiss()
                    showManualEndpointInput()
                } else {
                    val ep = WarpRegistrar.ENDPOINTS[which].second
                    WarpRegistrar.setSelectedEndpoint(this, ep)
                    WarpRegistrar.setUseCustomConfig(this, false)
                    refreshEndpointLabel()
                    toast("Seçildi: ${WarpRegistrar.ENDPOINTS[which].first}")
                    dialog.dismiss()
                }
            }
            .setNegativeButton("İptal", null)
            .show()
    }

    private fun showManualEndpointInput() {
        val input = EditText(this).apply {
            hint = "Örn: 162.159.192.8:500"
            setText(WarpRegistrar.getSelectedEndpoint(this@MainActivity).takeIf { it != "AUTO" } ?: "")
            inputType = InputType.TYPE_CLASS_TEXT
            setPadding(48, 32, 48, 32)
        }
        AlertDialog.Builder(this)
            .setTitle("Özel Endpoint (IP:Port)")
            .setView(input)
            .setPositiveButton("Kaydet") { _, _ ->
                val value = input.text.toString().trim()
                if (value.contains(":")) {
                    WarpRegistrar.setSelectedEndpoint(this, value)
                    WarpRegistrar.setUseCustomConfig(this, false)
                    refreshEndpointLabel()
                    toast("Endpoint kaydedildi: $value")
                } else {
                    toast("Geçerli format: IP:Port (örn. 162.159.192.8:500)")
                }
            }
            .setNegativeButton("İptal", null)
            .show()
    }

    private fun showCustomConfigDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 12)
        }

        val cbUseCustom = CheckBox(this).apply {
            text = "Özel WireGuard Config kullan"
            isChecked = WarpRegistrar.isUseCustomConfig(this@MainActivity)
        }

        val cbIpv6 = CheckBox(this).apply {
            text = "WARP modunda IPv6 yönlendir (varsayılan kapalı)"
            isChecked = WarpRegistrar.isIpv6Enabled(this@MainActivity)
        }

        val etConfig = EditText(this).apply {
            hint = "[Interface]\nPrivateKey = ...\nAddress = ...\n\n[Peer]\nPublicKey = ...\nEndpoint = ..."
            setText(WarpRegistrar.getCustomConfig(this@MainActivity))
            minLines = 7
            maxLines = 12
            textSize = 12f
        }

        container.addView(cbUseCustom)
        container.addView(cbIpv6)
        container.addView(etConfig)

        val scrollWrapper = ScrollView(this).apply {
            addView(container)
        }

        AlertDialog.Builder(this)
            .setTitle("Gelişmiş / Özel Config")
            .setView(scrollWrapper)
            .setPositiveButton("Kaydet") { _, _ ->
                WarpRegistrar.setUseCustomConfig(this, cbUseCustom.isChecked)
                WarpRegistrar.setIpv6Enabled(this, cbIpv6.isChecked)
                WarpRegistrar.setCustomConfig(this, etConfig.text.toString())
                refreshEndpointLabel()
                toast("Ayarlar kaydedildi")
            }
            .setNegativeButton("İptal", null)
            .show()
    }

    private fun refreshEndpointLabel() {
        binding.tvEndpoint.text = when {
            VpnManager.isConnected() -> VpnManager.activeEndpoint
            WarpRegistrar.isUseCustomConfig(this) -> "Özel WireGuard Config"
            WarpRegistrar.getSelectedEndpoint(this) == "AUTO" -> "Otomatik (WARP Çoklu Port)"
            else -> WarpRegistrar.getSelectedEndpoint(this)
        }
    }

    private fun setConnectingUi(msg: String) {
        binding.tvStatusBadge.text = "BAĞLANIYOR..."
        binding.tvStatusBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_amber))
        binding.powerRing.setBackgroundResource(R.drawable.bg_power_ring_connecting)
        binding.tvHint.text = msg
    }

    private fun updateUiState(state: Tunnel.State) {
        if (state == Tunnel.State.UP) {
            binding.tvStatusBadge.text = "BAĞLANDI ✓"
            binding.tvStatusBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_green))
            binding.powerRing.setBackgroundResource(R.drawable.bg_power_ring_connected)
            binding.tvEndpoint.text = VpnManager.activeEndpoint
        } else {
            binding.tvStatusBadge.text = "BAĞLI DEĞİL"
            binding.tvStatusBadge.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            binding.powerRing.setBackgroundResource(R.drawable.bg_power_ring_idle)
            binding.tvHint.text = "Bağlanmak için dokun"
            refreshEndpointLabel()
        }
    }

    private fun startStatsLoop() {
        statsJob?.cancel()
        statsJob = lifecycleScope.launch {
            while (isActive) {
                if (VpnManager.isConnected() && !isBusy) {
                    val stats = VpnManager.getStats()
                    binding.tvRx.text = formatBytes(stats.rxBytes)
                    binding.tvTx.text = formatBytes(stats.txBytes)
                    if (VpnManager.connectedAtMs > 0L) {
                        val sec = (System.currentTimeMillis() - VpnManager.connectedAtMs) / 1000L
                        val h = sec / 3600
                        val m = (sec % 3600) / 60
                        val s = sec % 60
                        binding.tvHint.text = String.format(Locale.US, "Bağlı • %02d:%02d:%02d", h, m, s)
                    }
                }
                delay(1000)
            }
        }
    }

    private fun formatBytes(bytes: Long): String {
        return when {
            bytes < 1024 -> "$bytes B"
            bytes < 1024 * 1024 -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
            bytes < 1024 * 1024 * 1024 -> String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))
            else -> String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
        }
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
