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
import com.fengkaobanli.scrcpycam.stream.LensFilterMode
import com.fengkaobanli.scrcpycam.stream.NetworkUtils
import com.fengkaobanli.scrcpycam.stream.RecamEngineManager
import com.fengkaobanli.scrcpycam.stream.RecamRuntimeStatus
import com.fengkaobanli.scrcpycam.stream.RemoteCamForegroundService
import com.fengkaobanli.scrcpycam.stream.ServiceStateBus
import com.fengkaobanli.scrcpycam.stream.StreamStatusSnapshot
import com.fengkaobanli.scrcpycam.stream.VirtualCamConfig
import com.fengkaobanli.scrcpycam.stream.VirtualCamEngine
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var suppressControlCallbacks = false
    private var currentConfig = VirtualCamConfig()
    private var serviceRunning = false
    private var probedRecamStatus = RecamRuntimeStatus()
    private var lastSnapshot = StreamStatusSnapshot()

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
        bindConfigToUi(currentConfig)
        setupListeners()
        refreshLocalEndpoints()
        observeServiceFlows()
    }

    override fun onStart() {
        super.onStart()
        ServiceStateBus.setUiForeground(true)
        refreshLocalEndpoints()
        if (!ServiceStateBus.status.value.serviceRunning) {
            probeRecamStatusAsync()
        }
    }

    override fun onStop() {
        ServiceStateBus.setUiForeground(false)
        super.onStop()
    }

    private fun probeRecamStatusAsync() {
        lifecycleScope.launch {
            val probed = withContext(Dispatchers.IO) {
                RecamEngineManager.queryStatus()
            }
            probedRecamStatus = probed
            if (currentConfig.engine == VirtualCamEngine.SYSTEM_RECAM &&
                !serviceRunning &&
                probed.active &&
                probed.hooksInstalled > 0 &&
                probed.feederRunning
            ) {
                // Re-attach UI/foreground service to the detached uid=0 ReCam daemon surviving background cleanups.
                RemoteCamForegroundService.start(this@MainActivity)
            }
            renderEngineBanner(lastSnapshot)
        }
    }

    private fun bindConfigToUi(cfg: VirtualCamConfig) {
        suppressControlCallbacks = true
        try {
            binding.chipGroupEngine.check(
                if (cfg.engine == VirtualCamEngine.SYSTEM_RECAM) {
                    R.id.chipEngineRecam
                } else {
                    R.id.chipEngineLsposed
                }
            )
            binding.tvEngineDesc.setText(
                if (cfg.engine == VirtualCamEngine.SYSTEM_RECAM) {
                    R.string.desc_engine_recam
                } else {
                    R.string.desc_engine_lsposed
                }
            )
            binding.tvRecamLifecycleHint.visibility =
                if (cfg.engine == VirtualCamEngine.SYSTEM_RECAM) View.VISIBLE else View.GONE
            val lensChipId = when (cfg.lensFilter) {
                LensFilterMode.ALL -> R.id.chipLensAll
                LensFilterMode.FRONT_ONLY -> R.id.chipLensFront
                LensFilterMode.BACK_ONLY -> R.id.chipLensBack
            }
            binding.chipGroupLensFilter.check(lensChipId)

            binding.switchVirtualCamEnabled.isChecked = cfg.enabled
            binding.switchHapticSyncEnabled.isChecked = cfg.hapticSyncEnabled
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
            probeRecamStatusAsync()
        }

        binding.chipGroupEngine.setOnCheckedStateChangeListener { _, checkedIds ->
            if (suppressControlCallbacks || checkedIds.isEmpty()) return@setOnCheckedStateChangeListener
            val engine = if (checkedIds.first() == R.id.chipEngineLsposed) {
                VirtualCamEngine.LSPOSED
            } else {
                VirtualCamEngine.SYSTEM_RECAM
            }
            if (engine == currentConfig.engine) return@setOnCheckedStateChangeListener

            binding.tvEngineDesc.setText(
                if (engine == VirtualCamEngine.SYSTEM_RECAM) {
                    R.string.desc_engine_recam
                } else {
                    R.string.desc_engine_lsposed
                }
            )
            binding.tvRecamLifecycleHint.visibility =
                if (engine == VirtualCamEngine.SYSTEM_RECAM) View.VISIBLE else View.GONE
            updateConfig(currentConfig.copy(engine = engine))
            renderEngineBanner(lastSnapshot.copy(config = currentConfig))
            if (serviceRunning) {
                RemoteCamForegroundService.restart(this)
                val label = getString(
                    if (engine == VirtualCamEngine.SYSTEM_RECAM) R.string.engine_short_recam
                    else R.string.engine_short_lsposed
                )
                Toast.makeText(
                    this,
                    getString(R.string.engine_switched_restarting_toast, label),
                    Toast.LENGTH_SHORT,
                ).show()
            } else if (engine == VirtualCamEngine.SYSTEM_RECAM) {
                probeRecamStatusAsync()
            }
        }

        binding.chipGroupLensFilter.setOnCheckedStateChangeListener { _, checkedIds ->
            if (suppressControlCallbacks || checkedIds.isEmpty()) return@setOnCheckedStateChangeListener
            val filter = when (checkedIds.first()) {
                R.id.chipLensFront -> LensFilterMode.FRONT_ONLY
                R.id.chipLensBack -> LensFilterMode.BACK_ONLY
                else -> LensFilterMode.ALL
            }
            if (filter == currentConfig.lensFilter) return@setOnCheckedStateChangeListener

            updateConfig(currentConfig.copy(lensFilter = filter))
            if (serviceRunning) {
                Toast.makeText(
                    this,
                    getString(R.string.lens_filter_applied_toast, localizedLensName(filter)),
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }

        binding.switchVirtualCamEnabled.setOnCheckedChangeListener { _, isChecked ->
            if (suppressControlCallbacks) return@setOnCheckedChangeListener
            updateConfig(currentConfig.copy(enabled = isChecked))
        }

        binding.switchHapticSyncEnabled.setOnCheckedChangeListener { _, isChecked ->
            if (suppressControlCallbacks) return@setOnCheckedChangeListener
            updateConfig(currentConfig.copy(hapticSyncEnabled = isChecked))
            if (serviceRunning) {
                Toast.makeText(
                    this,
                    if (isChecked) R.string.haptic_sync_enabled_toast else R.string.haptic_sync_disabled_toast,
                    Toast.LENGTH_SHORT,
                ).show()
            }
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
                        lastSnapshot = snap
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
        "H.265" -> getString(R.string.codec_h265)
        else -> rawCodecName
    }

    private fun localizedLensName(mode: LensFilterMode): String = when (mode) {
        LensFilterMode.ALL -> getString(R.string.lens_all)
        LensFilterMode.FRONT_ONLY -> getString(R.string.lens_front)
        LensFilterMode.BACK_ONLY -> getString(R.string.lens_back)
    }

    private fun renderEngineBanner(snap: StreamStatusSnapshot) {
        val cfg = currentConfig
        if (cfg.engine == VirtualCamEngine.LSPOSED) {
            val active = ModuleStatus.isModuleActive()
            if (active) {
                setBannerStyle(
                    text = getString(R.string.status_module_active),
                    textColorRes = R.color.status_active,
                    bgColorRes = R.color.status_active_bg,
                )
            } else {
                setBannerStyle(
                    text = getString(R.string.status_module_inactive),
                    textColorRes = R.color.status_inactive,
                    bgColorRes = R.color.status_inactive_bg,
                )
            }
            binding.tvJpegWarning.visibility = View.GONE
            return
        }

        val recam = if (snap.serviceRunning) snap.recamStatus else probedRecamStatus
        binding.tvJpegWarning.visibility =
            if (snap.serviceRunning && recam.jpegFallbackWarning) View.VISIBLE else View.GONE

        when {
            !recam.errorMessage.isNullOrBlank() -> {
                setBannerStyle(
                    text = getString(R.string.status_recam_error, recam.errorMessage),
                    textColorRes = R.color.status_inactive,
                    bgColorRes = R.color.status_inactive_bg,
                )
            }

            snap.serviceRunning && recam.active && recam.hooksInstalled > 0 && recam.feederRunning -> {
                setBannerStyle(
                    text = getString(
                        R.string.status_recam_running,
                        recam.hooksInstalled,
                        localizedLensName(cfg.lensFilter),
                    ),
                    textColorRes = R.color.status_active,
                    bgColorRes = R.color.status_active_bg,
                )
            }

            snap.serviceRunning && !recam.rootAvailable && probedRecamStatus.rootAvailable -> {
                setBannerStyle(
                    text = getString(R.string.status_recam_starting),
                    textColorRes = R.color.status_waiting,
                    bgColorRes = R.color.status_waiting_bg,
                )
            }

            !recam.rootAvailable -> {
                setBannerStyle(
                    text = getString(R.string.status_recam_no_root),
                    textColorRes = R.color.status_inactive,
                    bgColorRes = R.color.status_inactive_bg,
                )
            }

            !snap.serviceRunning -> {
                setBannerStyle(
                    text = getString(R.string.status_recam_ready_stopped),
                    textColorRes = R.color.status_waiting,
                    bgColorRes = R.color.status_waiting_bg,
                )
            }

            else -> {
                val yes = getString(R.string.state_yes)
                val no = getString(R.string.state_no)
                setBannerStyle(
                    text = getString(
                        R.string.status_recam_partial,
                        if (recam.rootAvailable) yes else no,
                        if (recam.active) yes else no,
                        recam.hooksInstalled,
                        if (recam.feederRunning) yes else no,
                    ),
                    textColorRes = R.color.status_waiting,
                    bgColorRes = R.color.status_waiting_bg,
                )
            }
        }
    }

    private fun setBannerStyle(text: String, textColorRes: Int, bgColorRes: Int) {
        binding.tvModuleStatus.text = text
        binding.tvModuleStatus.setTextColor(ContextCompat.getColor(this, textColorRes))
        binding.tvModuleStatus.setBackgroundColor(ContextCompat.getColor(this, bgColorRes))
    }

    private fun renderStatus(snap: StreamStatusSnapshot) {
        serviceRunning = snap.serviceRunning
        renderEngineBanner(snap)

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
            val bitrateText = snap.formattedBitrate()
            val metricsText = if (bitrateText != null) {
                getString(
                    R.string.stream_metrics_with_bitrate_format,
                    codecLabel,
                    snap.width,
                    snap.height,
                    snap.fps,
                    bitrateText,
                )
            } else {
                getString(
                    R.string.stream_metrics_format,
                    codecLabel,
                    snap.width,
                    snap.height,
                    snap.fps,
                )
            }
            binding.tvStreamMetrics.text = metricsText
            binding.tvStreamMetrics.visibility = View.VISIBLE

            binding.tvCodecBadge.text = codecLabel
            binding.tvCodecBadge.visibility = View.VISIBLE

            binding.tvPreviewOverlay.text = metricsText
            binding.tvPreviewOverlay.visibility = View.VISIBLE
            if (snap.config.engine == VirtualCamEngine.SYSTEM_RECAM) {
                val placeholderRes = if (snap.codecName == "RAW NV12") {
                    R.string.preview_placeholder_recam_raw_streaming
                } else {
                    R.string.preview_placeholder_recam_streaming
                }
                binding.tvPreviewPlaceholder.setText(placeholderRes)
            }
        } else if (snap.clientConnected && !snap.config.enabled) {
            binding.tvServiceStatus.text = getString(
                R.string.status_service_bypassed,
                snap.clientAddress ?: "iPhone",
            )
            binding.tvStreamMetrics.visibility = View.GONE
            binding.tvCodecBadge.visibility = View.GONE
            binding.tvPreviewOverlay.visibility = View.GONE
            binding.tvPreviewPlaceholder.setText(R.string.preview_placeholder)
        } else {
            binding.tvServiceStatus.text = getString(R.string.status_service_waiting, snap.listenPort)
            binding.tvStreamMetrics.visibility = View.GONE
            binding.tvCodecBadge.visibility = View.GONE
            binding.tvPreviewOverlay.visibility = View.GONE
            binding.tvPreviewPlaceholder.setText(R.string.preview_placeholder)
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
