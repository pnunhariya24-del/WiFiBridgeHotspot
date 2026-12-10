package com.wifibridge.hotspot

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.wifibridge.hotspot.databinding.ActivityMainBinding
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val allGranted = results.entries
            .filter { it.key != Manifest.permission.POST_NOTIFICATIONS }
            .all { it.value }
        if (allGranted) {
            checkHardwareAndStart()
        } else {
            Toast.makeText(
                this,
                "Wi-Fi Direct / Location permission is required to start the bridge.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.btnToggleBridge.setOnClickListener {
            val currentStatus = BridgeState.state.value.status
            if (currentStatus == BridgeStatus.RUNNING || currentStatus == BridgeStatus.STARTING) {
                stopBridgeService()
            } else {
                ensurePermissionsAndStart()
            }
        }

        binding.btnCopyPassword.setOnClickListener {
            val pass = BridgeState.state.value.passphrase
            if (pass.isNotEmpty()) copyToClipboard("Wi-Fi Password", pass)
        }

        binding.btnCopyProxy.setOnClickListener {
            val state = BridgeState.state.value
            copyToClipboard("Proxy", "${state.proxyHost}:${state.proxyPort}")
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                BridgeState.state.collect { state -> renderState(state) }
            }
        }
    }

    private fun renderState(state: BridgeUiState) {
        binding.tvStatus.text = state.statusMessage

        when (state.status) {
            BridgeStatus.STOPPED -> {
                binding.btnToggleBridge.text = getString(R.string.start_bridge)
                binding.btnToggleBridge.isEnabled = true
                binding.cardCredentials.visibility = View.GONE
                binding.tvActiveConnections.visibility = View.GONE
            }
            BridgeStatus.STARTING -> {
                binding.btnToggleBridge.text = getString(R.string.starting_bridge)
                binding.btnToggleBridge.isEnabled = false
                binding.cardCredentials.visibility = View.GONE
                binding.tvActiveConnections.visibility = View.GONE
            }
            BridgeStatus.RUNNING -> {
                binding.btnToggleBridge.text = getString(R.string.stop_bridge)
                binding.btnToggleBridge.isEnabled = true
                binding.cardCredentials.visibility = View.VISIBLE
                binding.tvActiveConnections.visibility = View.VISIBLE
                binding.tvSsidValue.text = state.ssid
                binding.tvPasswordValue.text = state.passphrase
                binding.tvProxyHostValue.text = state.proxyHost
                binding.tvProxyPortValue.text = state.proxyPort.toString()
                binding.tvActiveConnections.text =
                    getString(R.string.active_connections, state.activeConnections)
            }
            BridgeStatus.ERROR -> {
                binding.btnToggleBridge.text = getString(R.string.start_bridge)
                binding.btnToggleBridge.isEnabled = true
                binding.cardCredentials.visibility = View.GONE
                binding.tvActiveConnections.visibility = View.GONE
            }
        }
    }

    private fun ensurePermissionsAndStart() {
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            needed += Manifest.permission.NEARBY_WIFI_DEVICES
            needed += Manifest.permission.POST_NOTIFICATIONS
        } else {
            needed += Manifest.permission.ACCESS_FINE_LOCATION
        }

        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }

        if (missing.isEmpty()) {
            checkHardwareAndStart()
        } else {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun checkHardwareAndStart() {
        val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        if (wifiManager != null && !wifiManager.isWifiEnabled) {
            Toast.makeText(this, "Please turn ON Wi-Fi first.", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))
            return
        }

        // Android 10-12 (including Samsung Galaxy M11) requires system Location to be ON for Wi-Fi Direct
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            val lm = getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            if (lm != null && !LocationManagerCompat.isLocationEnabled(lm)) {
                Toast.makeText(
                    this,
                    "Please turn ON Location (GPS) so Wi-Fi Direct can start.",
                    Toast.LENGTH_LONG
                ).show()
                startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                return
            }
        }

        startBridgeService()
    }

    private fun startBridgeService() {
        val port = binding.etPort.text?.toString()?.toIntOrNull()
            ?.takeIf { it in 1024..65535 } ?: 8282
        val intent = Intent(this, WiFiBridgeService::class.java).apply {
            action = WiFiBridgeService.ACTION_START
            putExtra(WiFiBridgeService.EXTRA_PORT, port)
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun stopBridgeService() {
        val intent = Intent(this, WiFiBridgeService::class.java).apply {
            action = WiFiBridgeService.ACTION_STOP
        }
        startService(intent)
    }

    private fun copyToClipboard(label: String, text: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(this, "$label copied", Toast.LENGTH_SHORT).show()
    }
}
