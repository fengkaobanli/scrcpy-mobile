package com.fengkaobanli.scrcpycam

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.AttrRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.fengkaobanli.scrcpycam.companion.CompanionBridge
import com.fengkaobanli.scrcpycam.databinding.ActivityMainBinding
import com.fengkaobanli.scrcpycam.device.ConnectedPeerCardModel
import com.fengkaobanli.scrcpycam.device.DeviceCardPresentation
import com.fengkaobanli.scrcpycam.device.DeviceIdentityResolver
import com.fengkaobanli.scrcpycam.device.DeviceInfo
import com.fengkaobanli.scrcpycam.device.StatusTone
import com.fengkaobanli.scrcpycam.hook.ModuleStatus
import com.fengkaobanli.scrcpycam.stream.LensFilterMode
import com.fengkaobanli.scrcpycam.stream.LocalEndpointInfo
import com.fengkaobanli.scrcpycam.stream.NetworkUtils
import com.fengkaobanli.scrcpycam.stream.RecamEngineManager
import com.fengkaobanli.scrcpycam.stream.RecamRuntimeStatus
import com.fengkaobanli.scrcpycam.stream.RemoteCamForegroundService
import com.fengkaobanli.scrcpycam.stream.ServiceStateBus
import com.fengkaobanli.scrcpycam.stream.StreamStatusSnapshot
import com.fengkaobanli.scrcpycam.stream.VirtualCamConfig
import com.fengkaobanli.scrcpycam.stream.VirtualCamEngine
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.scrcpy.remote.companion.CompanionService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var localDeviceInfo: DeviceInfo

    private var suppressControlCallbacks = false
    private var currentConfig = VirtualCamConfig()
    private var serviceRunning = false
    private var probedRecamStatus = RecamRuntimeStatus()
    private var lastSnapshot = StreamStatusSnapshot()
    private var cachedEndpoints: List<LocalEndpointInfo> = emptyList()
    private var lastRenderedPeers: List<ConnectedPeerCardModel>? = null
    private var diagnosticsExpanded = false

    private val companionRunningListener = CompanionService.RunningStateListener {
        runOnUiThread {
            if (!isDestroyed && !isFinishing) {
                refreshCompanionCard()
                renderDiagnosticsIfExpanded()
            }
        }
    }

    private val requestNotifPermissionAndStart = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        refreshPermissionAndPowerChips()
        // Proceed with starting foreground service regardless; notification displays if granted
        RemoteCamForegroundService.start(this)
    }

    private val requestNotifPermissionOnly = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        refreshPermissionAndPowerChips()
        renderDiagnosticsIfExpanded()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setupEdgeToEdge()

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyWindowInsets()

        localDeviceInfo = DeviceIdentityResolver.resolve(this)
        currentConfig = ServiceStateBus.loadConfig(this)

        renderLocalDeviceCard()
        bindConfigToUi(currentConfig)
        setupListeners()
        refreshLocalEndpoints()
        refreshPermissionAndPowerChips()
        refreshCompanionCard()
        renderStatus(lastSnapshot.copy(config = currentConfig, listenPort = currentConfig.listenPort))
        observeServiceFlows()
    }

    override fun onStart() {
        super.onStart()
        ServiceStateBus.setUiForeground(true)
        CompanionBridge.addRunningStateListener(companionRunningListener)
        refreshLocalEndpoints()
        refreshPermissionAndPowerChips()
        refreshCompanionCard()
        if (!ServiceStateBus.status.value.serviceRunning) {
            probeRecamStatusAsync()
        }
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionAndPowerChips()
        refreshCompanionCard()
        renderDiagnosticsIfExpanded()
    }

    override fun onStop() {
        CompanionBridge.removeRunningStateListener(companionRunningListener)
        ServiceStateBus.setUiForeground(false)
        super.onStop()
    }

    private fun setupEdgeToEdge() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val nightMode = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.isAppearanceLightStatusBars = !nightMode
        controller.isAppearanceLightNavigationBars = !nightMode
    }

    private fun applyWindowInsets() {
        val baseScrollBottom = binding.contentContainer.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootCoordinator) { _, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            binding.appBarLayout.updatePadding(top = systemBars.top)
            binding.contentContainer.updatePadding(
                bottom = baseScrollBottom + maxOf(systemBars.bottom, ime.bottom),
            )
            insets
        }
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
            refreshPermissionAndPowerChips()
            renderDiagnosticsIfExpanded()
        }
    }

    private fun renderLocalDeviceCard() {
        val info = localDeviceInfo
        binding.tvLocalDeviceName.text = info.deviceName
        binding.tvDeviceAndroidVersion.text = if (Build.VERSION.RELEASE.isNullOrBlank()) {
            info.androidVersionLabel
        } else {
            "Android ${Build.VERSION.RELEASE}"
        }

        val vendor = info.brand.canonicalName
        val model = info.displayModel
        binding.tvLocalDeviceVendorModel.text = when {
            model.isBlank() -> vendor
            model.startsWith(vendor, ignoreCase = true) -> model
            else -> getString(R.string.local_device_vendor_model_format, vendor, model)
        }

        binding.tvBrandMonogram.text = info.brand.monogram
        val (badgeBgRes, badgeFgRes) = brandBadgeColors(info.brand.brandKey)
        binding.tvBrandMonogram.backgroundTintList =
            ColorStateList.valueOf(ContextCompat.getColor(this, badgeBgRes))
        binding.tvBrandMonogram.setTextColor(ContextCompat.getColor(this, badgeFgRes))

        val container = binding.containerDeviceMetaTags
        container.removeAllViews()
        val tags = DeviceCardPresentation.buildLocalDeviceMetaTags(info)
        val tagBg = resolveThemeColor(com.google.android.material.R.attr.colorSurfaceContainerHigh)
        val tagFg = resolveThemeColor(com.google.android.material.R.attr.colorOnSurfaceVariant)
        val padH = dp(10)
        val padV = dp(4)
        val gap = dp(6)

        tags.forEachIndexed { index, label ->
            val tv = TextView(this).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setTextColor(tagFg)
                setBackgroundResource(R.drawable.bg_m3_pill)
                backgroundTintList = ColorStateList.valueOf(tagBg)
                setPadding(padH, padV, padH, padV)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    if (index > 0) marginStart = gap
                }
            }
            container.addView(tv)
        }
    }

    private fun brandBadgeColors(brandKey: String): Pair<Int, Int> = when (brandKey) {
        "oppo" -> R.color.brand_oppo_bg to R.color.brand_oppo_fg
        "oneplus" -> R.color.brand_oneplus_bg to R.color.brand_oneplus_fg
        "xiaomi", "redmi", "poco" -> R.color.brand_xiaomi_bg to R.color.brand_xiaomi_fg
        "vivo", "iqoo" -> R.color.brand_vivo_bg to R.color.brand_vivo_fg
        "samsung" -> R.color.brand_samsung_bg to R.color.brand_samsung_fg
        "google" -> R.color.brand_google_bg to R.color.brand_google_fg
        "huawei" -> R.color.brand_huawei_bg to R.color.brand_huawei_fg
        "honor" -> R.color.brand_honor_bg to R.color.brand_honor_fg
        "realme" -> R.color.brand_realme_bg to R.color.brand_realme_fg
        else -> R.color.brand_default_bg to R.color.brand_default_fg
    }

    private fun bindConfigToUi(cfg: VirtualCamConfig) {
        suppressControlCallbacks = true
        try {
            binding.toggleGroupEngine.check(
                if (cfg.engine == VirtualCamEngine.SYSTEM_RECAM) {
                    R.id.btnEngineRecam
                } else {
                    R.id.btnEngineLsposed
                },
            )
            binding.tvEngineDesc.setText(
                if (cfg.engine == VirtualCamEngine.SYSTEM_RECAM) {
                    R.string.desc_engine_recam
                } else {
                    R.string.desc_engine_lsposed
                },
            )
            binding.tvRecamLifecycleHint.visibility =
                if (cfg.engine == VirtualCamEngine.SYSTEM_RECAM) View.VISIBLE else View.GONE

            val lensBtnId = when (cfg.lensFilter) {
                LensFilterMode.ALL -> R.id.btnLensAll
                LensFilterMode.FRONT_ONLY -> R.id.btnLensFront
                LensFilterMode.BACK_ONLY -> R.id.btnLensBack
            }
            binding.toggleGroupLensFilter.check(lensBtnId)

            binding.switchVirtualCamEnabled.isChecked = cfg.enabled
            binding.switchHapticSyncEnabled.isChecked = cfg.hapticSyncEnabled
            binding.switchMirror.isChecked = cfg.mirrorHorizontal
            binding.etPort.setText(cfg.listenPort.toString())

            val rotBtnId = when (cfg.rotationOverrideDegrees) {
                0 -> R.id.btnRot0
                90 -> R.id.btnRot90
                180 -> R.id.btnRot180
                270 -> R.id.btnRot270
                else -> R.id.btnRotAuto
            }
            binding.toggleGroupRotation.check(rotBtnId)

            updateHeaderAndBadges(cfg)
            updateHapticStatusPill(cfg.hapticSyncEnabled)
        } finally {
            suppressControlCallbacks = false
        }
    }

    private fun updateHeaderAndBadges(cfg: VirtualCamConfig) {
        val engineShort = getString(
            if (cfg.engine == VirtualCamEngine.SYSTEM_RECAM) R.string.engine_short_recam
            else R.string.engine_short_lsposed,
        )
        binding.toolbar.subtitle = getString(R.string.toolbar_subtitle_format, engineShort, cfg.listenPort)
        binding.tvHeroEngineChip.text = engineShort
        binding.tvHeroEngineChip.backgroundTintList = ColorStateList.valueOf(
            resolveThemeColor(com.google.android.material.R.attr.colorSecondaryContainer),
        )
        binding.tvHeroPortChip.text = getString(R.string.hero_port_badge, cfg.listenPort)
        binding.tvHeroPortChip.backgroundTintList = ColorStateList.valueOf(
            resolveThemeColor(com.google.android.material.R.attr.colorSurfaceContainerHigh),
        )
    }

    private fun updateHapticStatusPill(enabled: Boolean) {
        binding.tvHapticStatusPill.setText(
            if (enabled) R.string.haptic_state_on else R.string.haptic_state_off,
        )
        applyPillColors(
            binding.tvHapticStatusPill,
            if (enabled) StatusTone.ACTIVE else StatusTone.NEUTRAL,
        )
    }

    private fun setupListeners() {
        binding.btnToggleService.setOnClickListener {
            if (serviceRunning) {
                RemoteCamForegroundService.stop(this)
            } else {
                startReceiverWithPermissionCheck()
            }
        }

        val refreshAction: (View) -> Unit = {
            refreshLocalEndpoints()
            refreshPermissionAndPowerChips()
            refreshCompanionCard()
            probeRecamStatusAsync()
        }
        binding.btnRefreshIps.setOnClickListener(refreshAction)
        binding.btnToolbarRefresh.setOnClickListener(refreshAction)

        binding.toggleGroupEngine.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (suppressControlCallbacks || !isChecked) return@addOnButtonCheckedListener
            val engine = if (checkedId == R.id.btnEngineLsposed) {
                VirtualCamEngine.LSPOSED
            } else {
                VirtualCamEngine.SYSTEM_RECAM
            }
            if (engine == currentConfig.engine) return@addOnButtonCheckedListener

            binding.tvEngineDesc.setText(
                if (engine == VirtualCamEngine.SYSTEM_RECAM) {
                    R.string.desc_engine_recam
                } else {
                    R.string.desc_engine_lsposed
                },
            )
            binding.tvRecamLifecycleHint.visibility =
                if (engine == VirtualCamEngine.SYSTEM_RECAM) View.VISIBLE else View.GONE

            updateConfig(currentConfig.copy(engine = engine))
            updateHeaderAndBadges(currentConfig)
            renderEngineBanner(lastSnapshot.copy(config = currentConfig))
            refreshPermissionAndPowerChips()
            renderDiagnosticsIfExpanded()

            if (serviceRunning) {
                RemoteCamForegroundService.restart(this)
                val label = getString(
                    if (engine == VirtualCamEngine.SYSTEM_RECAM) R.string.engine_short_recam
                    else R.string.engine_short_lsposed,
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

        binding.toggleGroupLensFilter.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (suppressControlCallbacks || !isChecked) return@addOnButtonCheckedListener
            val filter = when (checkedId) {
                R.id.btnLensFront -> LensFilterMode.FRONT_ONLY
                R.id.btnLensBack -> LensFilterMode.BACK_ONLY
                else -> LensFilterMode.ALL
            }
            if (filter == currentConfig.lensFilter) return@addOnButtonCheckedListener

            updateConfig(currentConfig.copy(lensFilter = filter))
            renderDiagnosticsIfExpanded()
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
            renderDiagnosticsIfExpanded()
        }

        binding.switchHapticSyncEnabled.setOnCheckedChangeListener { _, isChecked ->
            if (suppressControlCallbacks) return@setOnCheckedChangeListener
            updateConfig(currentConfig.copy(hapticSyncEnabled = isChecked))
            updateHapticStatusPill(isChecked)
            renderDiagnosticsIfExpanded()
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

        binding.toggleGroupRotation.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (suppressControlCallbacks || !isChecked) return@addOnButtonCheckedListener
            val rot = when (checkedId) {
                R.id.btnRot0 -> 0
                R.id.btnRot90 -> 90
                R.id.btnRot180 -> 180
                R.id.btnRot270 -> 270
                else -> VirtualCamConfig.ROTATION_AUTO
            }
            if (rot == currentConfig.rotationOverrideDegrees) return@addOnButtonCheckedListener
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
            updateHeaderAndBadges(currentConfig)
            refreshLocalEndpoints()
            renderConnectedDevices(lastSnapshot.copy(listenPort = parsed, config = currentConfig))
            renderDiagnosticsIfExpanded()
            if (changed && serviceRunning) {
                RemoteCamForegroundService.restart(this)
                Toast.makeText(this, getString(R.string.port_restarted_toast, parsed), Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, getString(R.string.port_applied_toast, parsed), Toast.LENGTH_SHORT).show()
            }
        }

        binding.chipNotifStatus.setOnClickListener {
            if (!isNotificationPermissionGranted() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                requestNotifPermissionOnly.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        binding.chipNotifListenerStatus.setOnClickListener {
            openNotificationListenerSettings()
        }

        binding.chipBatteryStatus.setOnClickListener {
            openBatteryOptimizationSettings()
        }

        binding.btnToggleCompanionService.setOnClickListener {
            if (CompanionBridge.isServiceRunning()) {
                CompanionBridge.stopService(this)
                Toast.makeText(this, R.string.companion_stopped_toast, Toast.LENGTH_SHORT).show()
            } else {
                CompanionBridge.startService(this)
                Toast.makeText(this, R.string.companion_started_toast, Toast.LENGTH_SHORT).show()
            }
            refreshCompanionCard()
            renderDiagnosticsIfExpanded()
        }

        binding.btnOpenNotifListenerSettings.setOnClickListener {
            openNotificationListenerSettings()
        }

        binding.rowToggleDiagnostics.setOnClickListener {
            diagnosticsExpanded = !diagnosticsExpanded
            binding.panelDiagnostics.visibility = if (diagnosticsExpanded) View.VISIBLE else View.GONE
            binding.tvToggleDiagnostics.setText(
                if (diagnosticsExpanded) R.string.collapse_guide_and_diag else R.string.expand_guide_and_diag,
            )
            binding.ivExpandChevron.animate()
                .rotation(if (diagnosticsExpanded) 180f else 0f)
                .setDuration(180L)
                .start()
            renderDiagnosticsIfExpanded()
        }

        binding.btnCopyDiagnostics.setOnClickListener {
            val diag = buildDiagnosticsText()
            val cm = getSystemService(ClipboardManager::class.java)
            cm?.setPrimaryClip(ClipData.newPlainText(getString(R.string.clipboard_label_diagnostics), diag))
            Toast.makeText(this, R.string.diagnostics_copied_toast, Toast.LENGTH_SHORT).show()
        }
    }

    private fun openBatteryOptimizationSettings() {
        val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        val launched = runCatching {
            startActivity(intent)
            true
        }.getOrDefault(false)
        if (!launched) {
            Toast.makeText(this, R.string.battery_settings_unavailable_toast, Toast.LENGTH_SHORT).show()
        }
    }

    private fun openNotificationListenerSettings() {
        val intent = CompanionBridge.buildNotificationListenerSettingsIntent()
        val launched = runCatching {
            startActivity(intent)
            true
        }.getOrDefault(false)
        if (!launched) {
            Toast.makeText(this, R.string.notif_listener_settings_unavailable_toast, Toast.LENGTH_SHORT).show()
        }
    }

    private fun refreshCompanionCard() {
        val running = CompanionBridge.isServiceRunning()
        binding.tvCompanionStatusPill.setText(
            if (running) R.string.companion_pill_running else R.string.companion_pill_stopped,
        )
        applyPillColors(
            binding.tvCompanionStatusPill,
            if (running) StatusTone.ACTIVE else StatusTone.NEUTRAL,
        )
        binding.tvCompanionSummary.setText(
            if (running) R.string.companion_summary_running else R.string.companion_summary_stopped,
        )
        binding.btnToggleCompanionService.setText(
            if (running) R.string.btn_stop_companion else R.string.btn_start_companion,
        )
    }

    private fun startReceiverWithPermissionCheck() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !isNotificationPermissionGranted()) {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.notif_permission_title)
                .setMessage(R.string.notif_permission_message)
                .setPositiveButton(R.string.notif_permission_allow) { _, _ ->
                    requestNotifPermissionAndStart.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
                .setNegativeButton(R.string.notif_permission_later) { _, _ ->
                    RemoteCamForegroundService.start(this)
                }
                .show()
            return
        }
        RemoteCamForegroundService.start(this)
    }

    private fun isNotificationPermissionGranted(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun isIgnoringBatteryOptimizations(): Boolean {
        return runCatching {
            val pm = getSystemService(PowerManager::class.java)
            pm?.isIgnoringBatteryOptimizations(packageName) == true
        }.getOrDefault(false)
    }

    private fun refreshPermissionAndPowerChips() {
        val notifOk = isNotificationPermissionGranted()
        binding.chipNotifStatus.setText(
            if (notifOk) R.string.status_perm_notif_granted else R.string.status_perm_notif_missing,
        )
        styleStatusChip(binding.chipNotifStatus, if (notifOk) StatusTone.ACTIVE else StatusTone.WAITING)

        val notifListenerOk = CompanionBridge.isNotificationAccessGranted(this)
        binding.chipNotifListenerStatus.setText(
            if (notifListenerOk) R.string.status_perm_notif_listener_granted
            else R.string.status_perm_notif_listener_missing,
        )
        styleStatusChip(
            binding.chipNotifListenerStatus,
            if (notifListenerOk) StatusTone.ACTIVE else StatusTone.NEUTRAL,
        )

        val batteryOk = isIgnoringBatteryOptimizations()
        binding.chipBatteryStatus.setText(
            if (batteryOk) R.string.status_battery_unrestricted else R.string.status_battery_optimized,
        )
        styleStatusChip(binding.chipBatteryStatus, if (batteryOk) StatusTone.ACTIVE else StatusTone.NEUTRAL)

        if (currentConfig.engine == VirtualCamEngine.SYSTEM_RECAM) {
            val recam = if (serviceRunning) lastSnapshot.recamStatus else probedRecamStatus
            val rootOk = recam.rootAvailable
            binding.chipEnginePermStatus.setText(
                if (rootOk) R.string.status_engine_pill_root_ok else R.string.status_engine_pill_root_missing,
            )
            styleStatusChip(binding.chipEnginePermStatus, if (rootOk) StatusTone.ACTIVE else StatusTone.INACTIVE)
        } else {
            val modOk = ModuleStatus.isModuleActive()
            binding.chipEnginePermStatus.setText(
                if (modOk) R.string.status_engine_pill_lsposed_ok else R.string.status_engine_pill_lsposed_missing,
            )
            styleStatusChip(binding.chipEnginePermStatus, if (modOk) StatusTone.ACTIVE else StatusTone.INACTIVE)
        }
    }

    private fun styleStatusChip(chip: Chip, tone: StatusTone) {
        val (bgRes, fgRes) = statusColors(tone)
        chip.chipBackgroundColor = ColorStateList.valueOf(ContextCompat.getColor(this, bgRes))
        chip.setTextColor(ContextCompat.getColor(this, fgRes))
        chip.chipStrokeWidth = 0f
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
                setBannerStyle(getString(R.string.status_module_active), StatusTone.ACTIVE)
            } else {
                setBannerStyle(getString(R.string.status_module_inactive), StatusTone.INACTIVE)
            }
            binding.tvJpegWarning.visibility = View.GONE
            return
        }

        val recam = if (snap.serviceRunning) snap.recamStatus else probedRecamStatus
        if (snap.serviceRunning && recam.jpegFallbackWarning) {
            binding.tvJpegWarning.visibility = View.VISIBLE
            binding.tvJpegWarning.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.status_inactive_bg))
            binding.tvJpegWarning.setTextColor(ContextCompat.getColor(this, R.color.status_inactive))
        } else {
            binding.tvJpegWarning.visibility = View.GONE
        }

        when {
            !recam.errorMessage.isNullOrBlank() -> {
                setBannerStyle(
                    getString(R.string.status_recam_error, recam.errorMessage),
                    StatusTone.INACTIVE,
                )
            }

            snap.serviceRunning && recam.active && recam.hooksInstalled > 0 && recam.feederRunning -> {
                setBannerStyle(
                    getString(
                        R.string.status_recam_running,
                        recam.hooksInstalled,
                        localizedLensName(cfg.lensFilter),
                    ),
                    StatusTone.ACTIVE,
                )
            }

            snap.serviceRunning && !recam.rootAvailable && probedRecamStatus.rootAvailable -> {
                setBannerStyle(getString(R.string.status_recam_starting), StatusTone.WAITING)
            }

            !recam.rootAvailable -> {
                setBannerStyle(getString(R.string.status_recam_no_root), StatusTone.INACTIVE)
            }

            !snap.serviceRunning -> {
                setBannerStyle(getString(R.string.status_recam_ready_stopped), StatusTone.WAITING)
            }

            else -> {
                val yes = getString(R.string.state_yes)
                val no = getString(R.string.state_no)
                setBannerStyle(
                    getString(
                        R.string.status_recam_partial,
                        if (recam.rootAvailable) yes else no,
                        if (recam.active) yes else no,
                        recam.hooksInstalled,
                        if (recam.feederRunning) yes else no,
                    ),
                    StatusTone.WAITING,
                )
            }
        }
    }

    private fun setBannerStyle(text: String, tone: StatusTone) {
        val (bgRes, fgRes) = statusColors(tone)
        binding.tvModuleStatus.text = text
        binding.tvModuleStatus.setTextColor(ContextCompat.getColor(this, fgRes))
        binding.tvModuleStatus.backgroundTintList =
            ColorStateList.valueOf(ContextCompat.getColor(this, bgRes))
    }

    private fun renderStatus(snap: StreamStatusSnapshot) {
        serviceRunning = snap.serviceRunning
        val effectivePort = if (snap.serviceRunning) snap.listenPort else currentConfig.listenPort
        updateHeaderAndBadges(currentConfig.copy(listenPort = effectivePort))
        renderEngineBanner(snap)
        renderConnectedDevices(snap)
        refreshPermissionAndPowerChips()
        renderDiagnosticsIfExpanded()

        if (!snap.serviceRunning) {
            setHeroPill(getString(R.string.hero_pill_stopped), StatusTone.NEUTRAL)
            binding.tvServiceStatus.text = getString(R.string.status_service_stopped)
            binding.tvHeroSubtitle.text = getString(R.string.hero_subtitle_stopped)
            styleToggleButton(running = false)
            binding.tvStreamMetrics.visibility = View.GONE
            binding.tvCodecBadge.visibility = View.GONE
            binding.tvPreviewOverlay.visibility = View.GONE
            binding.tvPreviewPlaceholder.setText(R.string.preview_placeholder)
            return
        }

        styleToggleButton(running = true)
        if (snap.streamActive) {
            val codecLabel = localizedCodecName(snap.codecName)
            val peer = snap.clientAddress ?: "iPhone"
            setHeroPill(getString(R.string.hero_pill_streaming), StatusTone.ACTIVE)
            binding.tvServiceStatus.text = getString(R.string.status_service_streaming, peer)
            binding.tvHeroSubtitle.text = getString(R.string.hero_subtitle_streaming, peer)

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
            binding.tvStreamMetrics.backgroundTintList = ColorStateList.valueOf(
                resolveThemeColor(com.google.android.material.R.attr.colorPrimaryContainer),
            )
            binding.tvStreamMetrics.visibility = View.VISIBLE

            binding.tvCodecBadge.text = codecLabel
            applyPillColors(binding.tvCodecBadge, StatusTone.ACTIVE)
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
            val peer = snap.clientAddress ?: "iPhone"
            setHeroPill(getString(R.string.hero_pill_connected_bypass), StatusTone.WAITING)
            binding.tvServiceStatus.text = getString(R.string.status_service_bypassed, peer)
            binding.tvHeroSubtitle.text = getString(R.string.hero_subtitle_bypassed, peer)
            binding.tvStreamMetrics.visibility = View.GONE
            binding.tvCodecBadge.visibility = View.GONE
            binding.tvPreviewOverlay.visibility = View.GONE
            binding.tvPreviewPlaceholder.setText(R.string.preview_placeholder)
        } else {
            val hasEngineError = snap.config.engine == VirtualCamEngine.SYSTEM_RECAM &&
                !snap.recamStatus.errorMessage.isNullOrBlank()
            setHeroPill(
                getString(if (hasEngineError) R.string.hero_pill_attention else R.string.hero_pill_listening),
                if (hasEngineError) StatusTone.INACTIVE else StatusTone.WAITING,
            )
            binding.tvServiceStatus.text = getString(R.string.status_service_waiting, effectivePort)
            binding.tvHeroSubtitle.text = getString(R.string.hero_subtitle_listening, effectivePort)
            binding.tvStreamMetrics.visibility = View.GONE
            binding.tvCodecBadge.visibility = View.GONE
            binding.tvPreviewOverlay.visibility = View.GONE
            binding.tvPreviewPlaceholder.setText(R.string.preview_placeholder)
        }
    }

    private fun setHeroPill(label: String, tone: StatusTone) {
        val (bgRes, fgRes) = statusColors(tone)
        val bgColor = ContextCompat.getColor(this, bgRes)
        val fgColor = ContextCompat.getColor(this, fgRes)
        binding.heroStatusPill.backgroundTintList = ColorStateList.valueOf(bgColor)
        binding.heroStatusDot.backgroundTintList = ColorStateList.valueOf(fgColor)
        binding.tvHeroStatusPill.text = label
        binding.tvHeroStatusPill.setTextColor(fgColor)
    }

    private fun styleToggleButton(running: Boolean) {
        if (running) {
            val bg = resolveThemeColor(com.google.android.material.R.attr.colorErrorContainer)
            val fg = resolveThemeColor(com.google.android.material.R.attr.colorOnErrorContainer)
            binding.btnToggleService.setText(R.string.btn_stop_service)
            binding.btnToggleService.setIconResource(R.drawable.ic_m3_stop)
            binding.btnToggleService.backgroundTintList = ColorStateList.valueOf(bg)
            binding.btnToggleService.setTextColor(fg)
            binding.btnToggleService.iconTint = ColorStateList.valueOf(fg)
        } else {
            val bg = resolveThemeColor(androidx.appcompat.R.attr.colorPrimary)
            val fg = resolveThemeColor(com.google.android.material.R.attr.colorOnPrimary)
            binding.btnToggleService.setText(R.string.btn_start_service)
            binding.btnToggleService.setIconResource(R.drawable.ic_m3_play)
            binding.btnToggleService.backgroundTintList = ColorStateList.valueOf(bg)
            binding.btnToggleService.setTextColor(fg)
            binding.btnToggleService.iconTint = ColorStateList.valueOf(fg)
        }
    }

    private fun renderConnectedDevices(snap: StreamStatusSnapshot) {
        val peers = DeviceCardPresentation.buildConnectedPeers(snap)
        val effectivePort = if (snap.serviceRunning) snap.listenPort else currentConfig.listenPort

        if (peers.isEmpty()) {
            binding.tvConnectedCountBadge.setText(R.string.connected_count_empty)
            applyPillColors(binding.tvConnectedCountBadge, StatusTone.NEUTRAL)
            binding.containerConnectedDevices.visibility = View.GONE
            binding.cardEmptyDevices.visibility = View.VISIBLE
            if (snap.serviceRunning) {
                binding.tvEmptyDevicesTitle.setText(R.string.empty_devices_running_title)
                binding.tvEmptyDevicesDesc.setText(R.string.empty_devices_running_desc)
            } else {
                binding.tvEmptyDevicesTitle.setText(R.string.empty_devices_stopped_title)
                binding.tvEmptyDevicesDesc.text = getString(R.string.empty_devices_stopped_desc, effectivePort)
            }
            if (lastRenderedPeers != emptyList<ConnectedPeerCardModel>()) {
                binding.containerConnectedDevices.removeAllViews()
                lastRenderedPeers = emptyList()
            }
            return
        }

        binding.tvConnectedCountBadge.text = getString(R.string.connected_count_format, peers.size)
        applyPillColors(binding.tvConnectedCountBadge, StatusTone.ACTIVE)
        binding.cardEmptyDevices.visibility = View.GONE
        binding.containerConnectedDevices.visibility = View.VISIBLE

        if (lastRenderedPeers == peers) return
        lastRenderedPeers = peers

        val container = binding.containerConnectedDevices
        container.removeAllViews()
        val inflater = LayoutInflater.from(this)
        val secondaryBg = resolveThemeColor(com.google.android.material.R.attr.colorSecondaryContainer)
        val neutralBg = resolveThemeColor(com.google.android.material.R.attr.colorSurfaceContainerHigh)
        val primaryContainer = resolveThemeColor(com.google.android.material.R.attr.colorPrimaryContainer)

        for (peer in peers) {
            val row = inflater.inflate(R.layout.item_connected_device, container, false)
            row.findViewById<View>(R.id.peerIconContainer).backgroundTintList =
                ColorStateList.valueOf(primaryContainer)
            row.findViewById<TextView>(R.id.tvPeerTitle).text = peer.title
            row.findViewById<TextView>(R.id.tvPeerAddress).text = peer.addressLabel
            val vendorModelTv = row.findViewById<TextView>(R.id.tvPeerVendorModel)
            val vendorModelParts = listOfNotNull(
                peer.manufacturer?.takeIf { it.isNotBlank() },
                peer.model?.takeIf { it.isNotBlank() },
            )
            if (vendorModelParts.isNotEmpty()) {
                vendorModelTv.visibility = View.VISIBLE
                vendorModelTv.text = vendorModelParts.joinToString(" · ")
            } else {
                vendorModelTv.visibility = View.GONE
            }
            row.findViewById<TextView>(R.id.tvPeerRole).text = peer.sessionRoleLabel

            val statusBadge = row.findViewById<TextView>(R.id.tvPeerStatusBadge)
            statusBadge.text = peer.statusBadge
            applyPillColors(statusBadge, peer.statusTone)

            val metricsRow = row.findViewById<View>(R.id.containerPeerMetrics)
            val streamTv = row.findViewById<TextView>(R.id.tvPeerStreamMetrics)
            val hapticTv = row.findViewById<TextView>(R.id.tvPeerHapticBadge)

            val hasStream = !peer.streamSummary.isNullOrBlank()
            val hasHaptic = !peer.hapticBadge.isNullOrBlank()
            metricsRow.visibility = if (hasStream || hasHaptic) View.VISIBLE else View.GONE

            if (hasStream) {
                streamTv.visibility = View.VISIBLE
                streamTv.text = peer.streamSummary
                streamTv.backgroundTintList = ColorStateList.valueOf(secondaryBg)
            } else {
                streamTv.visibility = View.GONE
            }

            if (hasHaptic) {
                hapticTv.visibility = View.VISIBLE
                hapticTv.text = peer.hapticBadge
                hapticTv.backgroundTintList = ColorStateList.valueOf(neutralBg)
                (hapticTv.layoutParams as? LinearLayout.LayoutParams)?.topMargin =
                    if (hasStream) dp(6) else 0
            } else {
                hapticTv.visibility = View.GONE
            }

            container.addView(row)
        }
    }

    private fun refreshLocalEndpoints() {
        val container = binding.containerEndpoints
        container.removeAllViews()
        val endpoints = NetworkUtils.listLocalIpv4Endpoints()
        cachedEndpoints = endpoints
        val port = currentConfig.listenPort

        if (endpoints.isEmpty()) {
            val emptyTv = TextView(this).apply {
                text = getString(R.string.no_ip_detected)
                setTextColor(resolveThemeColor(com.google.android.material.R.attr.colorOnSurfaceVariant))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setPadding(0, dp(8), 0, dp(4))
            }
            container.addView(emptyTv)
            renderDiagnosticsIfExpanded()
            return
        }

        val inflater = LayoutInflater.from(this)
        for (ep in endpoints) {
            val row = inflater.inflate(R.layout.item_endpoint_row, container, false)
            val addrStr = "${ep.ipAddress}:$port"
            row.findViewById<TextView>(R.id.tvEndpointAddress).text = addrStr
            row.findViewById<TextView>(R.id.tvEndpointLabel).text = "${ep.label} · ${ep.interfaceName}"
            row.findViewById<MaterialButton>(R.id.btnCopyEndpoint).setOnClickListener {
                val cm = getSystemService(ClipboardManager::class.java)
                cm?.setPrimaryClip(ClipData.newPlainText(getString(R.string.clipboard_label_endpoint), addrStr))
                Toast.makeText(this, getString(R.string.copied_toast, addrStr), Toast.LENGTH_SHORT).show()
            }
            container.addView(row)
        }
        renderDiagnosticsIfExpanded()
    }

    private fun renderDiagnosticsIfExpanded() {
        if (!diagnosticsExpanded) return
        binding.tvDiagnosticsContent.text = buildDiagnosticsText()
    }

    private fun buildDiagnosticsText(): String = DeviceCardPresentation.buildDiagnosticsSummary(
        deviceInfo = localDeviceInfo,
        snapshot = lastSnapshot.copy(config = currentConfig),
        probedRecam = probedRecamStatus,
        endpoints = cachedEndpoints,
        notificationsGranted = isNotificationPermissionGranted(),
        ignoringBatteryOptimizations = isIgnoringBatteryOptimizations(),
        companionRunning = CompanionBridge.isServiceRunning(),
        notificationListenerGranted = CompanionBridge.isNotificationAccessGranted(this),
    )

    private fun applyPillColors(view: TextView, tone: StatusTone) {
        val (bgRes, fgRes) = statusColors(tone)
        view.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, bgRes))
        view.setTextColor(ContextCompat.getColor(this, fgRes))
    }

    private fun statusColors(tone: StatusTone): Pair<Int, Int> = when (tone) {
        StatusTone.ACTIVE -> R.color.status_active_bg to R.color.status_active
        StatusTone.WAITING -> R.color.status_waiting_bg to R.color.status_waiting
        StatusTone.INACTIVE -> R.color.status_inactive_bg to R.color.status_inactive
        StatusTone.NEUTRAL -> R.color.status_neutral_bg to R.color.status_neutral
    }

    private fun resolveThemeColor(@AttrRes attrRes: Int): Int {
        val tv = TypedValue()
        theme.resolveAttribute(attrRes, tv, true)
        return if (tv.resourceId != 0) {
            ContextCompat.getColor(this, tv.resourceId)
        } else {
            tv.data
        }
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()
}
