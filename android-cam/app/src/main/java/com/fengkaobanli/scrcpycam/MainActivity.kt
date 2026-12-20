package com.fengkaobanli.scrcpycam

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.fengkaobanli.scrcpycam.databinding.ActivityMainBinding
import com.fengkaobanli.scrcpycam.hook.ModuleStatus
import com.fengkaobanli.scrcpycam.stream.NetworkUtils
import com.fengkaobanli.scrcpycam.stream.RemoteCamForegroundService
import com.fengkaobanli.scrcpycam.stream.ServiceStateBus
import com.fengkaobanli.scrcpycam.stream.StreamStatusSnapshot
import com.fengkaobanli.scrcpycam.stream.VirtualCamConfig
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var suppressControlCallbacks = false
    private var currentConfig = VirtualCamConfig()
    private var serviceRunning = false

    private val requestNotifPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        // Proceed with starting foreground service regardless; notification displays if granted
        RemoteCamForegroundService.start(this)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        currentConfig = ServiceStateBus.loadConfig(this)
        renderModuleStatus()
        bindConfigToUi(currentConfig)
        setupListeners()
        refreshLocalEndpoints()
        observeServiceFlows()
    }

    override fun onStart() {
        super.onStart()
        ServiceStateBus.previewVisible = true
        refreshLocalEndpoints()
    }

    override fun onStop() {
        ServiceStateBus.previewVisible = false
        super.onStop()
    }

    private fun renderModuleStatus() {
        val active = ModuleStatus.isModuleActive()
        if (active) {
            binding.tvModuleStatus.text = getString(R.string.status_module_active)
            binding.tvModuleStatus.setTextColor(ContextCompat.getColor(this, R.color.status_active))
            binding.tvModuleStatus.setBackgroundColor(ContextCompat.getColor(this, R.color.status_active_bg))
        } else {
            binding.tvModuleStatus.text = getString(R.string.status_module_inactive)
            binding.tvModuleStatus.setTextColor(ContextCompat.getColor(this, R.color.status_inactive))
            binding.tvModuleStatus.setBackgroundColor(ContextCompat.getColor(this, R.color.status_inactive_bg))
        }
    }

    private fun bindConfigToUi(cfg: VirtualCamConfig) {
        suppressControlCallbacks = true
        try {
            binding.switchVirtualCamEnabled.isChecked = cfg.enabled
            binding.switchMirror.isChecked = cfg.mirrorHorizontal
            binding.etPort.setText(cfg.listenPort.toString())
            val chipId = when (cfg.rotationOverrideDegrees) {
                0 -> R.id.chipRot0
                90 -> R.id.chipRot90
                180 -> R.id.chipRot180
                270 -> R.id.chipRot270
                else -> R.id.chipRotAuto
            }
            binding.chipGroupRotation.check(chipId)
        } finally {
            suppressControlCallbacks = false
        }
    }

    private fun setupListeners() {
        binding.btnToggleService.setOnClickListener {
            if (serviceRunning) {
                RemoteCamForegroundService.stop(this)
            } else {
                startReceiverWithPermissionCheck()
            }
        }

        binding.btnRefreshIps.setOnClickListener {
            refreshLocalEndpoints()
        }

        binding.switchVirtualCamEnabled.setOnCheckedChangeListener { _, isChecked ->
            if (suppressControlCallbacks) return@setOnCheckedChangeListener
            updateConfig(currentConfig.copy(enabled = isChecked))
        }

        binding.switchMirror.setOnCheckedChangeListener { _, isChecked ->
            if (suppressControlCallbacks) return@setOnCheckedChangeListener
            updateConfig(currentConfig.copy(mirrorHorizontal = isChecked))
        }

        binding.chipGroupRotation.setOnCheckedStateChangeListener { _, checkedIds ->
            if (suppressControlCallbacks || checkedIds.isEmpty()) return@setOnCheckedStateChangeListener
            val rot = when (checkedIds.first()) {
                R.id.chipRot0 -> 0
                R.id.chipRot90 -> 90
                R.id.chipRot180 -> 180
                R.id.chipRot270 -> 270
                else -> VirtualCamConfig.ROTATION_AUTO
            }
            updateConfig(currentConfig.copy(rotationOverrideDegrees = rot))
        }

        binding.btnApplyPort.setOnClickListener {
            val parsed = binding.etPort.text?.toString()?.trim()?.toIntOrNull()
            if (parsed == null || parsed !in 1024..65535) {
                Toast.makeText(this, R.string.invalid_port_toast, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val changed = parsed != currentConfig.listenPort
            updateConfig(currentConfig.copy(listenPort = parsed))
            refreshLocalEndpoints()
            if (changed && serviceRunning) {
                RemoteCamForegroundService.restart(this)
                Toast.makeText(this, getString(R.string.port_restarted_toast, parsed), Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, getString(R.string.port_applied_toast, parsed), Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun startReceiverWithPermissionCheck() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.notif_permission_title)
                    .setMessage(R.string.notif_permission_message)
                    .setPositiveButton(R.string.notif_permission_allow) { _, _ ->
                        requestNotifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                    .setNegativeButton(R.string.notif_permission_later) { _, _ ->
                        RemoteCamForegroundService.start(this)
                    }
                    .show()
                return
            }
        }
        RemoteCamForegroundService.start(this)
    }

    private fun updateConfig(newConfig: VirtualCamConfig) {
        currentConfig = newConfig
        ServiceStateBus.saveConfig(this, newConfig)
    }

    private fun observeServiceFlows() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    ServiceStateBus.status.collect { snap ->
                        renderStatus(snap)
                    }
                }
                launch {
                    ServiceStateBus.previewBitmap.collect { bmp ->
                        if (bmp != null && !bmp.isRecycled) {
                            binding.ivPreview.setImageBitmap(bmp)
                            binding.tvPreviewPlaceholder.visibility = View.GONE
                        } else {
                            binding.ivPreview.setImageDrawable(null)
                            binding.tvPreviewPlaceholder.visibility = View.VISIBLE
                        }
                    }
                }
            }
        }
    }

    private fun localizedCodecName(rawCodecName: String): String = when (rawCodecName) {
        "CONNECTED" -> getString(R.string.codec_connected)
        "NONE" -> getString(R.string.codec_none)
        else -> rawCodecName
    }

    private fun renderStatus(snap: StreamStatusSnapshot) {
        serviceRunning = snap.serviceRunning
        if (!snap.serviceRunning) {
            binding.tvServiceStatus.text = getString(R.string.status_service_stopped)
            binding.btnToggleService.text = getString(R.string.btn_start_service)
            binding.tvStreamMetrics.visibility = View.GONE
            binding.tvCodecBadge.visibility = View.GONE
            binding.tvPreviewOverlay.visibility = View.GONE
            return
        }

        binding.btnToggleService.text = getString(R.string.btn_stop_service)
        if (snap.streamActive) {
            val codecLabel = localizedCodecName(snap.codecName)
            binding.tvServiceStatus.text = getString(
                R.string.status_service_streaming,
                snap.clientAddress ?: "iPhone",
            )
            val metricsText = getString(
                R.string.stream_metrics_format,
                codecLabel,
                snap.width,
                snap.height,
                snap.fps,
            )
            binding.tvStreamMetrics.text = metricsText
            binding.tvStreamMetrics.visibility = View.VISIBLE

            binding.tvCodecBadge.text = codecLabel
            binding.tvCodecBadge.visibility = View.VISIBLE

            binding.tvPreviewOverlay.text = metricsText
            binding.tvPreviewOverlay.visibility = View.VISIBLE
        } else if (snap.clientConnected && !snap.config.enabled) {
            binding.tvServiceStatus.text = getString(
                R.string.status_service_bypassed,
                snap.clientAddress ?: "iPhone",
            )
            binding.tvStreamMetrics.visibility = View.GONE
            binding.tvCodecBadge.visibility = View.GONE
            binding.tvPreviewOverlay.visibility = View.GONE
        } else {
            binding.tvServiceStatus.text = getString(R.string.status_service_waiting, snap.listenPort)
            binding.tvStreamMetrics.visibility = View.GONE
            binding.tvCodecBadge.visibility = View.GONE
            binding.tvPreviewOverlay.visibility = View.GONE
        }
    }

    private fun refreshLocalEndpoints() {
        val container = binding.containerEndpoints
        container.removeAllViews()
        val endpoints = NetworkUtils.listLocalIpv4Endpoints()
        val port = currentConfig.listenPort

        if (endpoints.isEmpty()) {
            val emptyTv = TextView(this).apply {
                text = getString(R.string.no_ip_detected)
                setPadding(0, 8, 0, 8)
            }
            container.addView(emptyTv)
            return
        }

        val inflater = LayoutInflater.from(this)
        for (ep in endpoints) {
            val row = inflater.inflate(R.layout.item_endpoint_row, container, false)
            val addrStr = "${ep.ipAddress}:$port"
            row.findViewById<TextView>(R.id.tvEndpointAddress).text = addrStr
            row.findViewById<TextView>(R.id.tvEndpointLabel).text = "${ep.label} (${ep.interfaceName})"
            row.findViewById<MaterialButton>(R.id.btnCopyEndpoint).setOnClickListener {
                val cm = getSystemService(ClipboardManager::class.java)
                cm?.setPrimaryClip(ClipData.newPlainText(getString(R.string.clipboard_label_endpoint), addrStr))
                Toast.makeText(this, getString(R.string.copied_toast, addrStr), Toast.LENGTH_SHORT).show()
            }
            container.addView(row)
        }
    }
}
