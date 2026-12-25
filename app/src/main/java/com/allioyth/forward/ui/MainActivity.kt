package com.allioyth.forward.ui

import android.Manifest
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.text.Editable
import android.text.Html
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.allioyth.forward.AllioythApp
import com.allioyth.forward.R
import com.allioyth.forward.databinding.ActivityMainBinding
import com.allioyth.forward.receiver.AllioythDeviceAdmin
import com.allioyth.forward.security.ConfigBackupCrypto
import com.allioyth.forward.service.AllioythCoreService
import com.allioyth.forward.service.AllioythWatchdogWorker
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val app by lazy { AllioythApp.instance }
    private val config by lazy { app.config }
    private val db by lazy { app.db }
    private val engine by lazy { app.engine }
    private val pinManager by lazy { app.pinManager }

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var currentLogFilter: String = "ALL"
    private var suppressSwitchEvents = false
    private var pendingBackupPassphrase: String = ""
    private var pendingUpdateManifest: com.allioyth.forward.update.UpdateManifest? = null
    private var updateDialogShowing = false
    private var checkedAutoUpdateThisLaunch = false

    private val runtimePermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        refreshDashboard()
    }

    private val exportBackupLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri == null || pendingBackupPassphrase.isBlank()) {
            pendingBackupPassphrase = ""
            return@registerForActivityResult
        }
        val pass = pendingBackupPassphrase
        pendingBackupPassphrase = ""
        uiScope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    val plain = config.exportSettingsJson()
                    val enc = ConfigBackupCrypto.encrypt(plain, pass)
                    contentResolver.openOutputStream(uri)?.use { it.write(enc.toByteArray(Charsets.UTF_8)) }
                        ?: error("Unable to open destination file")
                }
            }
            if (res.isSuccess) {
                db.addLog("OK", "Backup", "Encrypted backup exported")
                Toast.makeText(this@MainActivity, "Encrypted backup exported!", Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(this@MainActivity, "Export failed: ${res.exceptionOrNull()?.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private val importBackupLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        promptPassphrase(
            title = "Decrypt Backup",
            hint = "Enter backup passphrase",
            positiveText = "Import"
        ) { pass ->
            uiScope.launch {
                val res = withContext(Dispatchers.IO) {
                    runCatching {
                        val content = contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                            ?: error("Unable to read file")
                        val plain = ConfigBackupCrypto.decrypt(content, pass)
                        config.importSettingsJson(plain)
                    }
                }
                if (res.isSuccess) {
                    loadSettingsIntoFields()
                    refreshDashboard()
                    db.addLog("OK", "Backup", "Encrypted backup restored")
                    Toast.makeText(this@MainActivity, "Settings restored from encrypted backup!", Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(this@MainActivity, "Decrypt failed: wrong passphrase or invalid file", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupBottomNav()
        setupHomeActions()
        setupSettingsActions()
        setupLogsActions()
        setupToolsActions()
        loadSettingsIntoFields()

        runCatching { AllioythWatchdogWorker.schedule(this) }
        if (config.forwardingEnabled) {
            runCatching { AllioythCoreService.start(this) }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra("open_update_check", false)) {
            intent.removeExtra("open_update_check")
            checkForUpdatesUi(manual = true)
        }
    }

    override fun onResume() {
        super.onResume()
        updateSecureWindowFlag()
        if (pinManager.requiresUnlock()) {
            startActivity(PinLockActivity.unlockIntent(this))
            return
        }
        refreshDashboard()
        refreshPinUi()
        refreshAppFilterButtonLabel()
        refreshLogs()

        val pending = pendingUpdateManifest
        if (pending != null && com.allioyth.forward.update.AppUpdateManager.canInstallPackages(this)) {
            pendingUpdateManifest = null
            startInAppUpdateDownload(pending)
            return
        }
        if (intent?.getBooleanExtra("open_update_check", false) == true) {
            intent.removeExtra("open_update_check")
            checkForUpdatesUi(manual = true)
        } else if (!checkedAutoUpdateThisLaunch && config.autoUpdateEnabled) {
            checkedAutoUpdateThisLaunch = true
            checkForUpdatesUi(manual = false)
        }
    }

    override fun onDestroy() {
        uiScope.cancel()
        super.onDestroy()
    }

    private fun updateSecureWindowFlag() {
        if (pinManager.isPinEnabled()) {
            window.setFlags(
                WindowManager.LayoutParams.FLAG_SECURE,
                WindowManager.LayoutParams.FLAG_SECURE
            )
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    // --- Navigation ---
    private fun setupBottomNav() {
        binding.btnLockNow.setOnClickListener {
            if (pinManager.isPinEnabled()) {
                pinManager.lockNow()
                startActivity(PinLockActivity.unlockIntent(this))
            }
        }

        binding.bottomNav.setOnItemSelectedListener { item ->
            binding.tabHome.visibility = if (item.itemId == R.id.nav_home) View.VISIBLE else View.GONE
            binding.tabSettings.visibility = if (item.itemId == R.id.nav_settings) View.VISIBLE else View.GONE
            binding.tabLogs.visibility = if (item.itemId == R.id.nav_logs) View.VISIBLE else View.GONE
            binding.tabTools.visibility = if (item.itemId == R.id.nav_tools) View.VISIBLE else View.GONE

            when (item.itemId) {
                R.id.nav_home -> refreshDashboard()
                R.id.nav_settings -> {
                    loadSettingsIntoFields()
                    refreshPinUi()
                    refreshAppFilterButtonLabel()
                }
                R.id.nav_logs -> refreshLogs()
            }
            true
        }
    }

    // --- Home Tab ---
    private fun setupHomeActions() {
        binding.switchMasterForwarding.setOnCheckedChangeListener { _, isChecked ->
            if (suppressSwitchEvents) return@setOnCheckedChangeListener
            config.forwardingEnabled = isChecked
            if (isChecked) {
                runCatching { AllioythCoreService.start(this) }
            }
            refreshDashboard()
        }

        binding.btnSendTest.setOnClickListener {
            binding.btnSendTest.isEnabled = false
            engine.sendTestCard { ok, message ->
                runOnUiThread {
                    binding.btnSendTest.isEnabled = true
                    Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                    refreshDashboard()
                    if (ok) refreshLogs()
                }
            }
        }

        binding.btnRunHealth.setOnClickListener {
            if (!config.isConfigured()) {
                Toast.makeText(this, "Configure Bot Token & Chat ID in Settings first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            engine.sendHealthReport(manual = true)
            Toast.makeText(this, "Health report sent to Telegram", Toast.LENGTH_SHORT).show()
        }

        binding.btnPermNotif.setOnClickListener {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }

        binding.btnPermRuntime.setOnClickListener {
            val perms = mutableListOf(
                Manifest.permission.READ_CONTACTS,
                Manifest.permission.READ_PHONE_STATE,
                Manifest.permission.READ_CALL_LOG,
                Manifest.permission.SEND_SMS,
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
            )
            if (Build.VERSION.SDK_INT >= 33) {
                perms.add(Manifest.permission.POST_NOTIFICATIONS)
                perms.add(Manifest.permission.READ_MEDIA_AUDIO)
                perms.add(Manifest.permission.READ_MEDIA_IMAGES)
            } else {
                perms.add(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
            runtimePermLauncher.launch(perms.toTypedArray())
        }

        binding.btnPermBattery.setOnClickListener {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            runCatching { startActivity(intent) }.onFailure {
                runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
            }
        }

        binding.btnPermStorage.setOnClickListener {
            if (Build.VERSION.SDK_INT >= 30) {
                val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                    data = Uri.parse("package:$packageName")
                }
                runCatching { startActivity(intent) }.onFailure {
                    runCatching { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
                }
            } else {
                runtimePermLauncher.launch(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE))
            }
        }

        binding.btnPermAdmin.setOnClickListener {
            val comp = ComponentName(this, AllioythDeviceAdmin::class.java)
            val intent = Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
                putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, comp)
                putExtra(DevicePolicyManager.EXTRA_ADD_EXPLANATION, "Allows /lock command from your Telegram bot.")
            }
            runCatching { startActivity(intent) }
        }
    }

    private fun refreshDashboard() {
        suppressSwitchEvents = true
        binding.switchMasterForwarding.isChecked = config.forwardingEnabled
        suppressSwitchEvents = false

        val nlOk = engine.isNotificationListenerEnabled()
        val cfgOk = config.isConfigured()
        val enabled = config.forwardingEnabled
        val telemetry = engine.getTelemetry()

        val statusColor = when {
            !enabled -> R.color.text_muted
            cfgOk && nlOk -> R.color.status_ok
            else -> R.color.status_warn
        }
        binding.viewStatusDot.backgroundTintList =
            ColorStateList.valueOf(ContextCompat.getColor(this, statusColor))

        binding.tvHeroStatus.text = when {
            !enabled -> "Forwarding Paused"
            !cfgOk -> "Bot Setup Required"
            !nlOk -> "Enable Notification Access"
            else -> "Bridge Active"
        }

        val pollerLabel = if (config.botPollerEnabled && AllioythCoreService.isRunning) "Hub Live" else "Hub Idle"
        val batLabel = if (telemetry.batteryPct >= 0) "${telemetry.batteryPct}%" else "—"
        binding.tvHeroSubtitle.text = "${telemetry.deviceName}  ·  $batLabel  ·  $pollerLabel"

        // Metrics
        val stats = db.getTodayStats()
        binding.tvStatForwarded.text = stats.forwarded.toString()
        binding.tvStatBlocked.text = stats.blocked.toString()
        binding.tvStatQueue.text = db.queueCount().toString()
        binding.tvStatTcCache.text = db.tcCacheValidCount().toString()

        // Permissions checklist
        val okCol = ContextCompat.getColor(this, R.color.status_ok)
        val warnCol = ContextCompat.getColor(this, R.color.status_warn)
        val errCol = ContextCompat.getColor(this, R.color.status_err)
        val subCol = ContextCompat.getColor(this, R.color.text_secondary)

        binding.tvPermNotifState.text = if (nlOk) "Granted · Bound" else "Required for forwarding"
        binding.tvPermNotifState.setTextColor(if (nlOk) okCol else errCol)
        binding.btnPermNotif.text = if (nlOk) "Done" else "Grant"

        val contactsOk = hasPerm(Manifest.permission.READ_CONTACTS)
        val phoneOk = hasPerm(Manifest.permission.READ_PHONE_STATE)
        val smsOk = hasPerm(Manifest.permission.SEND_SMS)
        val locOk = hasPerm(Manifest.permission.ACCESS_FINE_LOCATION) || hasPerm(Manifest.permission.ACCESS_COARSE_LOCATION)
        val allRuntimeOk = contactsOk && phoneOk && locOk && smsOk
        binding.tvPermRuntimeState.text = if (allRuntimeOk) "Google Contacts, Calls & /sms ready" else "Tap to grant runtime + /sms access"
        binding.tvPermRuntimeState.setTextColor(if (allRuntimeOk) okCol else warnCol)
        binding.btnPermRuntime.text = if (allRuntimeOk) "Done" else "Grant"

        val batOk = engine.isBatteryWhitelistEnabled()
        binding.tvPermBatteryState.text = if (batOk) "Unrestricted · Watchdog active" else "Tap to prevent Doze killing"
        binding.tvPermBatteryState.setTextColor(if (batOk) okCol else warnCol)
        binding.btnPermBattery.text = if (batOk) "Done" else "Allow"

        val storageOk = if (Build.VERSION.SDK_INT >= 30) {
            Environment.isExternalStorageManager()
        } else {
            hasPerm(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        binding.tvPermStorageState.text = if (storageOk) "Ready · WA Voice, Photos & PDFs" else "Allow for WA Voice, Photos & PDFs"
        binding.tvPermStorageState.setTextColor(if (storageOk) okCol else subCol)
        binding.btnPermStorage.text = if (storageOk) "Done" else "Allow"

        val dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        val adminOk = dpm.isAdminActive(ComponentName(this, AllioythDeviceAdmin::class.java))
        binding.tvPermAdminState.text = if (adminOk) "Active · /lock ready" else "Optional (for remote /lock)"
        binding.tvPermAdminState.setTextColor(if (adminOk) okCol else subCol)
        binding.btnPermAdmin.text = if (adminOk) "Active" else "Enable"
    }

    private fun hasPerm(perm: String): Boolean =
        ContextCompat.checkSelfPermission(this, perm) == PackageManager.PERMISSION_GRANTED

    // --- Settings Tab ---
    private fun loadSettingsIntoFields() {
        binding.etBotToken.setText(config.botToken)
        binding.etChatId.setText(config.chatId)
        binding.etDeviceName.setText(config.deviceName)
        binding.switchBotPoller.isChecked = config.botPollerEnabled

        binding.switchLockOnBg.isChecked = config.lockOnBackground
        binding.switchBiometric.isChecked = config.biometricEnabled
        val lockChipId = when (config.autoLockTimeoutSec) {
            0 -> R.id.chipLock0
            120 -> R.id.chipLock120
            300 -> R.id.chipLock300
            else -> R.id.chipLock30
        }
        binding.chipGroupAutoLock.check(lockChipId)

        binding.switchShowMuteBtn.isChecked = config.showMuteButton
        binding.switchQuietHours.isChecked = config.quietHoursEnabled
        binding.etQuietStart.setText(config.quietStartHour.toString())
        binding.etQuietEnd.setText(config.quietEndHour.toString())
        binding.etVipRegex.setText(config.vipRegex)
        binding.etMuteRegex.setText(config.muteRegex)

        binding.etTcToken.setText(config.tcToken)
        binding.etTcCountry.setText(config.tcCountry)
        binding.etGroqKey.setText(config.groqApiKey)
        binding.etGeminiKey.setText(config.geminiApiKey)
        binding.etVoiceStyle.setText(config.voiceStyle)
        binding.switchVoiceAudio.isChecked = config.voiceSendAudio
        binding.switchWaPhotos.isChecked = config.forwardWaPhotos
        binding.switchWaDocs.isChecked = config.forwardWaDocs
        binding.switchAutoTranslate.isChecked = config.autoTranslateEnabled

        binding.switchAwayMode.isChecked = config.awayModeEnabled
        binding.etAwayMessage.setText(config.awayMessage)
        binding.switchWaSatellite.isChecked = config.waSatelliteEnabled
        binding.etWaSatelliteSenders.setText(config.waSatelliteSenders)
        binding.switchCharge90Alert.isChecked = config.chargeFullAlertEnabled
        binding.switchOverheatAlert.isChecked = config.overheatAlertEnabled
        binding.etOverheatTemp.setText(config.overheatThresholdC.toString())
        refreshAppFilterButtonLabel()
    }

    private fun refreshAppFilterButtonLabel() {
        val vipCount = config.vipPackages.size
        val muteCount = config.mutedPackages.size
        binding.btnOpenAppPicker.text = "Manage App Filters ($vipCount VIP · $muteCount Muted)"
    }

    private fun refreshPinUi() {
        val enabled = pinManager.isPinEnabled()
        binding.btnLockNow.visibility = if (enabled) View.VISIBLE else View.GONE
        binding.tvPinStatusBadge.text = if (enabled) "Enabled" else "Disabled"
        binding.tvPinStatusBadge.setTextColor(
            ContextCompat.getColor(this, if (enabled) R.color.status_ok else R.color.text_secondary)
        )
        binding.btnSetChangePin.text = if (enabled) "Change PIN" else "Set PIN"
        binding.btnDisablePin.isEnabled = enabled
        binding.btnDisablePin.alpha = if (enabled) 1.0f else 0.4f
    }

    private fun setupSettingsActions() {
        binding.switchLockOnBg.setOnCheckedChangeListener { _, isChecked ->
            config.lockOnBackground = isChecked
        }

        binding.switchBiometric.setOnCheckedChangeListener { _, isChecked ->
            config.biometricEnabled = isChecked
        }

        binding.chipGroupAutoLock.setOnCheckedStateChangeListener { _, checkedIds ->
            config.autoLockTimeoutSec = when (checkedIds.firstOrNull()) {
                R.id.chipLock0 -> 0
                R.id.chipLock120 -> 120
                R.id.chipLock300 -> 300
                else -> 30
            }
        }

        binding.btnSetChangePin.setOnClickListener {
            startActivity(PinLockActivity.setupIntent(this))
        }

        binding.btnDisablePin.setOnClickListener {
            if (pinManager.isPinEnabled()) {
                startActivity(PinLockActivity.disableIntent(this))
            }
        }

        binding.btnOpenAppPicker.setOnClickListener {
            showVisualAppFilterPicker()
        }

        binding.btnExportBackup.setOnClickListener {
            promptPassphrase(
                title = "Encrypt Backup",
                hint = "Choose passphrase (min 4 chars)",
                positiveText = "Continue"
            ) { pass ->
                if (pass.length < 4) {
                    Toast.makeText(this, "Passphrase must be at least 4 characters", Toast.LENGTH_SHORT).show()
                } else {
                    pendingBackupPassphrase = pass
                    val stamp = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())
                    exportBackupLauncher.launch("allioyth-backup-$stamp.allioyth")
                }
            }
        }

        binding.btnImportBackup.setOnClickListener {
            importBackupLauncher.launch(arrayOf("*/*"))
        }

        binding.btnSaveSettings.setOnClickListener {
            config.botToken = binding.etBotToken.text?.toString().orEmpty()
            config.chatId = binding.etChatId.text?.toString().orEmpty()
            config.deviceName = binding.etDeviceName.text?.toString().orEmpty()
            config.botPollerEnabled = binding.switchBotPoller.isChecked

            config.lockOnBackground = binding.switchLockOnBg.isChecked
            config.biometricEnabled = binding.switchBiometric.isChecked

            config.showMuteButton = binding.switchShowMuteBtn.isChecked
            config.quietHoursEnabled = binding.switchQuietHours.isChecked
            config.quietStartHour = binding.etQuietStart.text?.toString()?.toIntOrNull() ?: 0
            config.quietEndHour = binding.etQuietEnd.text?.toString()?.toIntOrNull() ?: 7
            config.vipRegex = binding.etVipRegex.text?.toString().orEmpty()
            config.muteRegex = binding.etMuteRegex.text?.toString().orEmpty()

            config.tcToken = binding.etTcToken.text?.toString().orEmpty()
            config.tcCountry = binding.etTcCountry.text?.toString().orEmpty().ifBlank { "BD" }
            config.groqApiKey = binding.etGroqKey.text?.toString().orEmpty()
            config.geminiApiKey = binding.etGeminiKey.text?.toString().orEmpty()
            config.voiceStyle = binding.etVoiceStyle.text?.toString().orEmpty().ifBlank { "original+summary" }
            config.voiceSendAudio = binding.switchVoiceAudio.isChecked
            config.forwardWaPhotos = binding.switchWaPhotos.isChecked
            config.forwardWaDocs = binding.switchWaDocs.isChecked
            config.autoTranslateEnabled = binding.switchAutoTranslate.isChecked

            config.awayModeEnabled = binding.switchAwayMode.isChecked
            config.awayMessage = binding.etAwayMessage.text?.toString().orEmpty()
            config.waSatelliteEnabled = binding.switchWaSatellite.isChecked
            config.waSatelliteSenders = binding.etWaSatelliteSenders.text?.toString().orEmpty()
            config.chargeFullAlertEnabled = binding.switchCharge90Alert.isChecked
            config.overheatAlertEnabled = binding.switchOverheatAlert.isChecked
            config.overheatThresholdC = binding.etOverheatTemp.text?.toString()?.toIntOrNull() ?: 43

            if (config.forwardingEnabled) {
                runCatching { AllioythCoreService.start(this) }
            }
            db.addLog("OK", "Config", "Settings updated")
            Toast.makeText(this, "Settings saved securely", Toast.LENGTH_SHORT).show()
            refreshDashboard()
        }
    }

    // --- Visual App Filter Picker (Normal / ⭐ VIP / 🔇 Mute) ---
    private fun showVisualAppFilterPicker() {
        val pm = packageManager
        val launchIntent = Intent(Intent.ACTION_MAIN, null).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(launchIntent, 0)
            .map { ri ->
                val pkg = ri.activityInfo.packageName
                val label = ri.loadLabel(pm)?.toString().orEmpty().ifBlank { pkg }
                pkg to label
            }
            .distinctBy { it.first }
            .filter { it.first != packageName }
            .sortedBy { it.second.lowercase(Locale.US) }

        val muted = config.mutedPackages.toMutableSet()
        val vip = config.vipPackages.toMutableSet()

        val dp = resources.displayMetrics.density
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((18 * dp).toInt(), (10 * dp).toInt(), (18 * dp).toInt(), (4 * dp).toInt())
        }

        val searchBox = EditText(this).apply {
            hint = "Search installed apps..."
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
            setHintTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
            setSingleLine(true)
        }
        root.addView(searchBox)

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (380 * dp).toInt()
            ).apply { topMargin = (8 * dp).toInt() }
        }
        val listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        scroll.addView(listContainer)
        root.addView(scroll)

        fun renderRows(filter: String) {
            listContainer.removeAllViews()
            val q = filter.trim().lowercase(Locale.US)
            val filtered = if (q.isBlank()) apps else apps.filter {
                it.second.lowercase(Locale.US).contains(q) || it.first.lowercase(Locale.US).contains(q)
            }
            for ((pkg, label) in filtered) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, (8 * dp).toInt(), 0, (8 * dp).toInt())
                }
                val textCol = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val tvName = TextView(this).apply {
                    text = label
                    textSize = 14f
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
                }
                val tvPkg = TextView(this).apply {
                    text = pkg
                    textSize = 11f
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_muted))
                }
                textCol.addView(tvName)
                textCol.addView(tvPkg)

                val stateBtn = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                    textSize = 11f
                    minWidth = (86 * dp).toInt()
                    minimumHeight = (34 * dp).toInt()
                    cornerRadius = (999 * dp).toInt()
                }

                fun styleBtn() {
                    when {
                        pkg in vip -> {
                            stateBtn.text = "⭐ VIP"
                            stateBtn.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.status_ok))
                        }
                        pkg in muted -> {
                            stateBtn.text = "🔇 Mute"
                            stateBtn.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.status_err))
                        }
                        else -> {
                            stateBtn.text = "Normal"
                            stateBtn.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
                        }
                    }
                }
                styleBtn()

                stateBtn.setOnClickListener {
                    when {
                        pkg in vip -> {
                            vip.remove(pkg)
                            muted.add(pkg)
                        }
                        pkg in muted -> {
                            muted.remove(pkg)
                        }
                        else -> {
                            vip.add(pkg)
                        }
                    }
                    styleBtn()
                }

                row.addView(textCol)
                row.addView(stateBtn)
                listContainer.addView(row)
            }
        }

        renderRows("")
        searchBox.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = renderRows(s?.toString().orEmpty())
            override fun afterTextChanged(s: Editable?) = Unit
        })

        MaterialAlertDialogBuilder(this)
            .setTitle("App Filters (Tap to cycle)")
            .setView(root)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Apply") { _, _ ->
                config.vipPackages = vip
                config.mutedPackages = muted
                refreshAppFilterButtonLabel()
                Toast.makeText(this, "Saved ${vip.size} VIP & ${muted.size} Muted apps", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun promptPassphrase(title: String, hint: String, positiveText: String, onDone: (String) -> Unit) {
        val dp = resources.displayMetrics.density
        val input = EditText(this).apply {
            this.hint = hint
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
            setHintTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
        }
        val wrap = LinearLayout(this).apply {
            setPadding((22 * dp).toInt(), (10 * dp).toInt(), (22 * dp).toInt(), 0)
            addView(input, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setView(wrap)
            .setNegativeButton("Cancel", null)
            .setPositiveButton(positiveText) { _, _ ->
                onDone(input.text?.toString().orEmpty())
            }
            .show()
    }

    // --- Logs Tab ---
    private fun setupLogsActions() {
        binding.chipGroupLogs.setOnCheckedStateChangeListener { _, checkedIds ->
            currentLogFilter = when (checkedIds.firstOrNull()) {
                R.id.chipOk -> "OK"
                R.id.chipBlock -> "BLOCK"
                R.id.chipErr -> "ERR"
                else -> "ALL"
            }
            refreshLogs()
        }

        binding.btnLogsFlush.setOnClickListener {
            engine.flushQueue { sent, dead ->
                runOnUiThread {
                    Toast.makeText(this, "Flushed $sent sent, $dead dead-lettered", Toast.LENGTH_SHORT).show()
                    refreshLogs()
                    refreshDashboard()
                }
            }
        }

        binding.btnLogsClearDead.setOnClickListener {
            db.clearDeadLetters()
            Toast.makeText(this, "Dead-letter queue cleared", Toast.LENGTH_SHORT).show()
            refreshLogs()
        }
    }

    private fun refreshLogs() {
        binding.tvQueueSummary.text = "Queue: ${db.queueCount()}  ·  Dead-Letter: ${db.deadLetterCount()}"
        val logs = db.getRecentLogs(currentLogFilter, 70)
        if (logs.isEmpty()) {
            binding.tvLogsFeed.text = "No matching events yet."
            return
        }
        val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)
        val okCol = ContextCompat.getColor(this, R.color.status_ok)
        val warnCol = ContextCompat.getColor(this, R.color.status_warn)
        val errCol = ContextCompat.getColor(this, R.color.status_err)
        val priCol = ContextCompat.getColor(this, R.color.text_primary)
        val secCol = ContextCompat.getColor(this, R.color.text_secondary)

        val sb = SpannableStringBuilder()
        for (entry in logs) {
            val start = sb.length
            val ts = fmt.format(Date(entry.createdAt))
            sb.append("$ts ")
            sb.setSpan(ForegroundColorSpan(secCol), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)

            val lvlStart = sb.length
            sb.append("[${entry.level}] ")
            val lvlColor = when (entry.level) {
                "OK" -> okCol
                "ERR" -> errCol
                "WARN", "BLOCK" -> warnCol
                else -> secCol
            }
            sb.setSpan(ForegroundColorSpan(lvlColor), lvlStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)

            val bodyStart = sb.length
            sb.append("${entry.category}: ${entry.summary}\n")
            sb.setSpan(ForegroundColorSpan(priCol), bodyStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        binding.tvLogsFeed.text = sb
    }

    // --- Tools Tab ---
    private fun setupToolsActions() {
        binding.btnDoLookup.setOnClickListener {
            val num = binding.etLookupNumber.text?.toString()?.trim().orEmpty()
            if (num.isBlank()) {
                Toast.makeText(this, "Enter a phone number first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            binding.btnDoLookup.isEnabled = false
            binding.tvLookupResult.text = "Looking up $num..."
            uiScope.launch {
                val htmlReply = withContext(Dispatchers.IO) { engine.lookupNumberSync(num) }
                binding.tvLookupResult.text = Html.fromHtml(
                    htmlReply.replace("\n", "<br/>"),
                    Html.FROM_HTML_MODE_COMPACT
                )
                binding.btnDoLookup.isEnabled = true
                refreshDashboard()
            }
        }

        binding.btnToolDailyAudit.setOnClickListener {
            if (!config.isConfigured()) {
                Toast.makeText(this, "Configure Bot Token & Chat ID first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            engine.sendDailyAudit()
            Toast.makeText(this, "Daily audit queued/sent", Toast.LENGTH_SHORT).show()
        }

        binding.btnToolHealth.setOnClickListener {
            if (!config.isConfigured()) {
                Toast.makeText(this, "Configure Bot Token & Chat ID first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            engine.sendHealthReport(manual = true)
            Toast.makeText(this, "Health report sent", Toast.LENGTH_SHORT).show()
        }

        binding.btnToolWatchdog.setOnClickListener {
            runCatching { AllioythWatchdogWorker.schedule(this) }
            engine.runScheduledChecksCatchup()
            engine.flushQueue { s, d ->
                runOnUiThread {
                    Toast.makeText(this, "Watchdog verified · Queue flushed ($s sent, $d dead)", Toast.LENGTH_SHORT).show()
                    refreshDashboard()
                }
            }
        }

        binding.btnToolCleanup.setOnClickListener {
            uiScope.launch {
                val (st, rep) = withContext(Dispatchers.IO) {
                    com.allioyth.forward.engine.ContactsHelper.getStorageSummary() to
                        com.allioyth.forward.engine.ContactsHelper.scanOrCleanOldWhatsAppMedia(30, false)
                }
                val freeGb = String.format(Locale.US, "%.2f / %.1f GB free", st.freeMb / 1024.0, st.totalMb / 1024.0)
                val estMb = String.format(Locale.US, "%.2f MB", rep.totalBytes / (1024.0 * 1024.0))
                if (rep.fileCount == 0) {
                    Toast.makeText(this@MainActivity, "Storage: $freeGb · No old WA media (>30d) found", Toast.LENGTH_LONG).show()
                } else {
                    MaterialAlertDialogBuilder(this@MainActivity)
                        .setTitle("Clean Old WhatsApp Media")
                        .setMessage("Storage: $freeGb\nFound ${rep.fileCount} files ($estMb) older than 30 days in WhatsApp Voice/Images/Docs.\n\nDelete these old files now?")
                        .setNegativeButton("Cancel", null)
                        .setPositiveButton("Clean Now") { _, _ ->
                            uiScope.launch {
                                val del = withContext(Dispatchers.IO) {
                                    com.allioyth.forward.engine.ContactsHelper.scanOrCleanOldWhatsAppMedia(30, true)
                                }
                                val freed = String.format(Locale.US, "%.2f MB", del.totalBytes / (1024.0 * 1024.0))
                                db.addLog("OK", "Cleanup", "Freed $freed (${del.fileCount} files)")
                                Toast.makeText(this@MainActivity, "Freed $freed (${del.fileCount} files deleted)", Toast.LENGTH_LONG).show()
                            }
                        }
                        .show()
                }
            }
        }

        binding.btnToolCheckUpdate.setOnClickListener {
            checkForUpdatesUi(manual = true)
        }

        binding.btnToolStopRing.setOnClickListener {
            engine.stopLoudRing()
            Toast.makeText(this, "Alarm ring stopped", Toast.LENGTH_SHORT).show()
        }
    }

    // --- Native In-App OTA Auto-Updater ---
    private fun checkForUpdatesUi(manual: Boolean) {
        if (updateDialogShowing) return
        val now = System.currentTimeMillis()
        if (!manual && (now - config.lastUpdateCheckMs) < 3 * 3_600_000L) return

        if (manual) {
            binding.btnToolCheckUpdate.isEnabled = false
            Toast.makeText(this, "Checking for updates…", Toast.LENGTH_SHORT).show()
        }
        uiScope.launch {
            val res = withContext(Dispatchers.IO) {
                com.allioyth.forward.update.AppUpdateManager.checkForUpdate(
                    config.updateManifestUrl,
                    com.allioyth.forward.BuildConfig.VERSION_CODE
                )
            }
            binding.btnToolCheckUpdate.isEnabled = true
            if (res.ok) config.lastUpdateCheckMs = System.currentTimeMillis()

            if (!res.ok || res.manifest == null) {
                if (manual) {
                    Toast.makeText(this@MainActivity, "Update check failed: ${res.error}", Toast.LENGTH_LONG).show()
                }
                return@launch
            }
            val m = res.manifest
            if (!res.updateAvailable) {
                if (manual) {
                    Toast.makeText(
                        this@MainActivity,
                        "Allioyth v${com.allioyth.forward.BuildConfig.VERSION_NAME} is up to date!",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                return@launch
            }
            if (!manual && config.dismissedUpdateCode == m.versionCode) return@launch
            showUpdateAvailableDialog(m)
        }
    }

    private fun showUpdateAvailableDialog(manifest: com.allioyth.forward.update.UpdateManifest) {
        if (isFinishing || isDestroyed || updateDialogShowing) return
        updateDialogShowing = true
        val cur = com.allioyth.forward.BuildConfig.VERSION_NAME
        val notes = manifest.changelog.ifBlank { "• Bug fixes and reliability improvements" }
        MaterialAlertDialogBuilder(this)
            .setTitle("⬆️ Update Available · v${manifest.versionName}")
            .setMessage(
                "Installed: v$cur  →  New: v${manifest.versionName}\n\n" +
                    "$notes\n\n" +
                    "All settings, PIN & Bot Token will be kept intact."
            )
            .setCancelable(true)
            .setOnDismissListener { updateDialogShowing = false }
            .setNegativeButton("Later") { _, _ ->
                config.dismissedUpdateCode = manifest.versionCode
            }
            .setPositiveButton("Update Now") { _, _ ->
                if (!com.allioyth.forward.update.AppUpdateManager.canInstallPackages(this)) {
                    pendingUpdateManifest = manifest
                    Toast.makeText(
                        this,
                        "Allow 'Install unknown apps' for Allioyth once, then return to auto-install.",
                        Toast.LENGTH_LONG
                    ).show()
                    runCatching {
                        startActivity(com.allioyth.forward.update.AppUpdateManager.buildUnknownSourcesSettingsIntent(this))
                    }
                } else {
                    startInAppUpdateDownload(manifest)
                }
            }
            .show()
    }

    private fun startInAppUpdateDownload(manifest: com.allioyth.forward.update.UpdateManifest) {
        if (isFinishing || isDestroyed) return
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(56, 36, 56, 20)
        }
        val tvStatus = TextView(this).apply {
            text = "Downloading Allioyth v${manifest.versionName}…"
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_body))
            textSize = 13.5f
        }
        val progressBar = android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 24 }
        }
        container.addView(tvStatus)
        container.addView(progressBar)

        val dlg = MaterialAlertDialogBuilder(this)
            .setTitle("Updating Allioyth")
            .setView(container)
            .setCancelable(false)
            .create()
        dlg.show()

        uiScope.launch {
            val dl = withContext(Dispatchers.IO) {
                com.allioyth.forward.update.AppUpdateManager.downloadAndVerifyApk(this@MainActivity, manifest) { pct ->
                    runOnUiThread {
                        progressBar.progress = pct
                        tvStatus.text = if (pct >= 100) {
                            "Verifying SHA-256 signature…"
                        } else {
                            "Downloading Allioyth v${manifest.versionName}… $pct%"
                        }
                    }
                }
            }
            if (dlg.isShowing) dlg.dismiss()
            if (!dl.ok || dl.file == null) {
                db.addLog("ERR", "OTA", "Download failed: ${dl.error}")
                Toast.makeText(this@MainActivity, "Update failed: ${dl.error}", Toast.LENGTH_LONG).show()
                return@launch
            }
            db.addLog("OK", "OTA", "Verified v${manifest.versionName}, launching installer")
            if (com.allioyth.forward.update.AppUpdateManager.installSilentlyIfDeviceOwner(this@MainActivity, dl.file)) {
                Toast.makeText(this@MainActivity, "Installing v${manifest.versionName} silently…", Toast.LENGTH_LONG).show()
            } else {
                val ok = com.allioyth.forward.update.AppUpdateManager.launchInstaller(this@MainActivity, dl.file)
                if (!ok) {
                    Toast.makeText(this@MainActivity, "Could not launch installer — check Install Unknown Apps permission", Toast.LENGTH_LONG).show()
                }
            }
        }
    }
}

