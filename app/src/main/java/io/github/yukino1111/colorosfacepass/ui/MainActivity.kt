package io.github.yukino1111.colorosfacepass.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.core.widget.addTextChangedListener
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.AppBarLayout
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.loadingindicator.LoadingIndicator
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputEditText
import io.github.yukino1111.colorosfacepass.BuildConfig
import io.github.yukino1111.colorosfacepass.R
import io.github.yukino1111.colorosfacepass.data.AppInfo
import io.github.yukino1111.colorosfacepass.data.ConfigManager
import io.github.yukino1111.colorosfacepass.data.FaceHintNotifications
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {
    private lateinit var appBar: AppBarLayout
    private lateinit var toolbar: MaterialToolbar
    private lateinit var tvToolbarTitle: TextView
    private lateinit var btnLanguage: MaterialButton
    private lateinit var etSearch: TextInputEditText
    private lateinit var toggleMode: MaterialButtonToggleGroup
    private lateinit var switchHardwareCrypto: MaterialSwitch
    private lateinit var switchLockscreenPay: MaterialSwitch
    private lateinit var switchFaceHint: MaterialSwitch
    private lateinit var tvFaceHintStatus: TextView
    private lateinit var btnAllowLiveUpdates: MaterialButton
    private lateinit var switchCloneFaceKeys: MaterialSwitch
    private lateinit var bottomNav: BottomNavigationView
    private lateinit var appsHeader: View
    private lateinit var pageApps: View
    private lateinit var pageSettings: View

    /** Switches currently being changed from code, so their listeners do not react. */
    private val switchesUpdatedByCode = mutableSetOf<MaterialSwitch>()
    private lateinit var chipGroupFilter: ChipGroup
    private lateinit var tvCount: TextView
    private lateinit var rvApps: RecyclerView
    private lateinit var loadingIndicator: LoadingIndicator
    private lateinit var llEmpty: View

    private lateinit var adapter: AppAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        ConfigManager.init(this)

        initViews()
        applyEdgeToEdgeInsets()
        setupListeners()
        setupBottomNav(savedInstanceState?.getInt(STATE_TAB) ?: R.id.nav_apps)
        loadApps()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_TAB, bottomNav.selectedItemId)
    }

    private fun setupBottomNav(initialTab: Int) {
        bottomNav.setOnItemSelectedListener { item ->
            showTab(item.itemId)
            true
        }
        bottomNav.selectedItemId = initialTab
        showTab(initialTab)
    }

    /** Apps tab: search, mode, filters and the app list. Settings tab: the feature toggles. */
    private fun showTab(tabId: Int) {
        val apps = tabId != R.id.nav_settings
        appsHeader.visibility = if (apps) View.VISIBLE else View.GONE
        pageApps.visibility = if (apps) View.VISIBLE else View.GONE
        pageSettings.visibility = if (apps) View.GONE else View.VISIBLE
        appBar.setExpanded(true, false)
        invalidateOptionsMenu()
    }

    private fun initViews() {
        appBar = findViewById(R.id.app_bar)
        toolbar = findViewById(R.id.toolbar)
        setSupportActionBar(toolbar)
        supportActionBar?.setDisplayShowTitleEnabled(false)

        tvToolbarTitle = findViewById(R.id.tv_toolbar_title)
        btnLanguage = findViewById(R.id.btn_language)
        etSearch = findViewById(R.id.et_search)
        toggleMode = findViewById(R.id.toggle_mode)
        switchHardwareCrypto = findViewById(R.id.switch_hardware_crypto)
        switchLockscreenPay = findViewById(R.id.switch_lockscreen_pay)
        switchFaceHint = findViewById(R.id.switch_face_hint)
        tvFaceHintStatus = findViewById(R.id.tv_face_hint_status)
        btnAllowLiveUpdates = findViewById(R.id.btn_allow_live_updates)
        switchCloneFaceKeys = findViewById(R.id.switch_clone_face_keys)
        bottomNav = findViewById(R.id.bottom_nav)
        appsHeader = findViewById(R.id.apps_header)
        pageApps = findViewById(R.id.page_apps)
        pageSettings = findViewById(R.id.page_settings)
        chipGroupFilter = findViewById(R.id.chip_group_filter)
        tvCount = findViewById(R.id.tv_count)
        rvApps = findViewById(R.id.rv_apps)
        loadingIndicator = findViewById(R.id.progress_bar)
        llEmpty = findViewById(R.id.ll_empty)

        adapter =
            AppAdapter {
                saveCurrentSelection()
                updateCountText()
            }

        rvApps.layoutManager = LinearLayoutManager(this)
        rvApps.adapter = adapter

        // Set initial mode toggle
        val currentMode = ConfigManager.getMode(this)
        if (currentMode == ConfigManager.MODE_BLACKLIST) {
            toggleMode.check(R.id.btn_blacklist)
        } else {
            toggleMode.check(R.id.btn_whitelist)
        }

        // Set initial hardware crypto & lockscreen pay toggle states
        switchHardwareCrypto.isChecked = ConfigManager.isHardwareCryptoEnabled(this)
        switchLockscreenPay.isChecked = ConfigManager.isLockscreenPayEnabled(this)
        switchFaceHint.isChecked = ConfigManager.isFaceHintEnabled(this)
        refreshCloneFaceKeysSwitch()

        // Set initial filter chip
        chipGroupFilter.check(R.id.chip_all)
    }

    private fun applyEdgeToEdgeInsets() {
        val baseAppBarLeft = appBar.paddingLeft
        val baseAppBarTop = appBar.paddingTop
        val baseAppBarRight = appBar.paddingRight
        val baseListLeft = rvApps.paddingLeft
        val baseListRight = rvApps.paddingRight
        val baseSettingsLeft = pageSettings.paddingLeft
        val baseSettingsRight = pageSettings.paddingRight

        // The bottom navigation bar sits below the content and takes the bottom inset itself.
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root_container)) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            appBar.updatePadding(
                left = baseAppBarLeft + bars.left,
                top = baseAppBarTop + bars.top,
                right = baseAppBarRight + bars.right,
            )
            rvApps.updatePadding(
                left = baseListLeft + bars.left,
                right = baseListRight + bars.right,
            )
            pageSettings.updatePadding(
                left = baseSettingsLeft + bars.left,
                right = baseSettingsRight + bars.right,
            )
            insets
        }
    }

    private fun setupListeners() {
        tvToolbarTitle.setOnLongClickListener {
            showAboutDialog()
            true
        }

        btnLanguage.setOnClickListener {
            toggleLanguage()
        }

        etSearch.addTextChangedListener { text ->
            adapter.setQuery(text?.toString() ?: "")
            updateCountText()
            checkEmptyState()
        }

        toggleMode.addOnButtonCheckedListener { _, _, isChecked ->
            if (isChecked) {
                saveCurrentSelection()
                updateCountText()
            }
        }

        bindConfirmedSwitch(
            switchHardwareCrypto,
            R.string.hardware_crypto_warning_title,
            R.string.hardware_crypto_warning,
            isOn = { ConfigManager.isHardwareCryptoEnabled(this) },
            setOn = { ConfigManager.setHardwareCryptoEnabled(this, it) },
            afterChange = { refreshCloneFaceKeysSwitch() },
        )

        switchLockscreenPay.setOnCheckedChangeListener { _, isChecked ->
            ConfigManager.setLockscreenPayEnabled(this, isChecked)
        }

        switchFaceHint.setOnCheckedChangeListener { _, isChecked ->
            ConfigManager.setFaceHintEnabled(this, isChecked)
            if (isChecked) {
                FaceHintNotifications.ensureChannel(this)
                if (FaceHintNotifications.blocker(this) == FaceHintNotifications.Blocker.NOTIFICATIONS) {
                    requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
                }
            }
            updateFaceHintStatus()
        }

        tvFaceHintStatus.setOnClickListener {
            when (FaceHintNotifications.blocker(this)) {
                FaceHintNotifications.Blocker.NOTIFICATIONS -> {
                    requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
                }

                FaceHintNotifications.Blocker.LIVE_UPDATES -> {
                    openLiveUpdateSettings()
                }

                FaceHintNotifications.Blocker.NONE -> {
                    Unit
                }
            }
        }

        btnAllowLiveUpdates.setOnClickListener { allowLiveUpdates() }

        bindConfirmedSwitch(
            switchCloneFaceKeys,
            R.string.clone_face_keys_warning_title,
            R.string.clone_face_keys_warning,
            isOn = { ConfigManager.isCloneFaceKeysEnabled(this) },
            setOn = { ConfigManager.setCloneFaceKeysEnabled(this, it) },
        )

        chipGroupFilter.setOnCheckedStateChangeListener { _, checkedIds ->
            val filter =
                when (checkedIds.firstOrNull()) {
                    R.id.chip_user -> AppAdapter.FILTER_USER
                    R.id.chip_system -> AppAdapter.FILTER_SYSTEM
                    R.id.chip_all -> AppAdapter.FILTER_ALL
                    else -> AppAdapter.FILTER_ALL
                }
            adapter.setFilter(filter)
            updateCountText()
            checkEmptyState()
        }
    }

    override fun onResume() {
        super.onResume()
        if (ConfigManager.isFaceHintEnabled(this)) FaceHintNotifications.ensureChannel(this)
        updateFaceHintStatus()
    }

    @Deprecated("Deprecated in Java")
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_NOTIFICATIONS) updateFaceHintStatus()
    }

    /** Shows what the user still has to allow for the Fluid Cloud hint, if anything. */
    private fun updateFaceHintStatus() {
        val blocker =
            if (ConfigManager.isFaceHintEnabled(this)) FaceHintNotifications.blocker(this) else FaceHintNotifications.Blocker.NONE
        when (blocker) {
            FaceHintNotifications.Blocker.NONE -> {
                tvFaceHintStatus.visibility = View.GONE
            }

            FaceHintNotifications.Blocker.NOTIFICATIONS -> {
                tvFaceHintStatus.setText(R.string.face_hint_needs_notifications)
                tvFaceHintStatus.visibility = View.VISIBLE
            }

            FaceHintNotifications.Blocker.LIVE_UPDATES -> {
                tvFaceHintStatus.setText(R.string.face_hint_needs_live_updates)
                tvFaceHintStatus.visibility = View.VISIBLE
            }
        }
        btnAllowLiveUpdates.visibility =
            if (blocker == FaceHintNotifications.Blocker.LIVE_UPDATES) View.VISIBLE else View.GONE
    }

    /**
     * Asks the module's system_server hook to turn on Live updates for this app (signature-protected
     * broadcast). Falls back to the system setting if it is still off shortly after.
     */
    private fun allowLiveUpdates() {
        btnAllowLiveUpdates.isEnabled = false
        sendBroadcast(
            Intent(FaceHintNotifications.ACTION_ALLOW_LIVE_UPDATES).setPackage("android"),
            FaceHintNotifications.PERMISSION_MODULE_CONTROL,
        )
        btnAllowLiveUpdates.postDelayed({
            btnAllowLiveUpdates.isEnabled = true
            if (FaceHintNotifications.blocker(this) == FaceHintNotifications.Blocker.LIVE_UPDATES) {
                Toast.makeText(this, R.string.face_hint_allow_failed, Toast.LENGTH_SHORT).show()
                openLiveUpdateSettings()
            }
            updateFaceHintStatus()
        }, 600)
    }

    /** Mirrors the saved state; only usable while Hardware Keystore Face Unlock is on. */
    private fun refreshCloneFaceKeysSwitch() {
        setSwitchByCode(switchCloneFaceKeys, ConfigManager.isCloneFaceKeysEnabled(this))
        switchCloneFaceKeys.isEnabled = ConfigManager.isHardwareCryptoEnabled(this)
    }

    private fun setSwitchByCode(
        switch: MaterialSwitch,
        checked: Boolean,
    ) {
        switchesUpdatedByCode += switch
        switch.isChecked = checked
        switchesUpdatedByCode -= switch
    }

    /**
     * For settings whose turning on adds face to a biometric id list: apps that already protect a key with
     * fingerprint then see a "new biometric" and make the user set up biometric login again, once. Turning on
     * asks first; turning off removes an id, which never invalidates keys, so it applies right away.
     */
    private fun bindConfirmedSwitch(
        switch: MaterialSwitch,
        @StringRes title: Int,
        @StringRes message: Int,
        isOn: () -> Boolean,
        setOn: (Boolean) -> Unit,
        afterChange: () -> Unit = {},
    ) {
        switch.setOnCheckedChangeListener { _, isChecked ->
            if (switch in switchesUpdatedByCode) return@setOnCheckedChangeListener
            if (!isChecked) {
                setOn(false)
                afterChange()
                return@setOnCheckedChangeListener
            }
            MaterialAlertDialogBuilder(this)
                .setTitle(title)
                .setMessage(message)
                .setPositiveButton(R.string.confirm_turn_on) { _, _ -> setOn(true) }
                .setNegativeButton(R.string.dialog_cancel, null)
                .setOnDismissListener {
                    setSwitchByCode(switch, isOn())
                    afterChange()
                }.show()
        }
    }

    private fun openLiveUpdateSettings() {
        val promotion =
            Intent(FaceHintNotifications.PROMOTION_SETTINGS_ACTION).putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
        val fallback =
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
        if (runCatching { startActivity(promotion) }.isFailure) {
            runCatching { startActivity(fallback) }
        }
    }

    private fun loadApps() {
        loadingIndicator.visibility = View.VISIBLE
        rvApps.visibility = View.GONE
        llEmpty.visibility = View.GONE

        lifecycleScope.launch(Dispatchers.IO) {
            val pm = packageManager
            val savedPackages = ConfigManager.getPackages(this@MainActivity)
            val installedPackages = pm.getInstalledPackages(PackageManager.GET_META_DATA)

            val appList = mutableListOf<AppInfo>()
            for (pkg in installedPackages) {
                if (pkg.packageName == packageName) continue

                val appInfo = pkg.applicationInfo ?: continue
                val appName = pm.getApplicationLabel(appInfo).toString()
                val isSystem = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                val icon = runCatching { pm.getApplicationIcon(appInfo) }.getOrNull()
                val isSelected = pkg.packageName in savedPackages

                appList.add(
                    AppInfo(
                        packageName = pkg.packageName,
                        appName = appName,
                        icon = icon,
                        isSystem = isSystem,
                        isSelected = isSelected,
                    ),
                )
            }

            // Sort: Selected first, then non-system first, then by name
            appList.sortWith(
                compareByDescending<AppInfo> { it.isSelected }
                    .thenBy { it.isSystem }
                    .thenBy { it.appName.lowercase() },
            )

            withContext(Dispatchers.Main) {
                loadingIndicator.visibility = View.GONE
                rvApps.visibility = View.VISIBLE
                adapter.submitList(appList)
                updateCountText()
                checkEmptyState()
            }
        }
    }

    private fun checkEmptyState() {
        llEmpty.visibility =
            if (adapter.getDisplayedCount() == 0 && loadingIndicator.visibility != View.VISIBLE) {
                View.VISIBLE
            } else {
                View.GONE
            }
    }

    private fun saveCurrentSelection() {
        val mode =
            if (toggleMode.checkedButtonId == R.id.btn_blacklist) {
                ConfigManager.MODE_BLACKLIST
            } else {
                ConfigManager.MODE_WHITELIST
            }

        val selectedPackages =
            adapter
                .getAllApps()
                .filter { it.isSelected }
                .map { it.packageName }
                .toSet()

        ConfigManager.saveConfig(this, mode, selectedPackages)
    }

    private fun updateCountText() {
        val selected = adapter.getDisplayedSelectedCount()
        val total = adapter.getDisplayedCount()
        tvCount.text = getString(R.string.selected_count_format, selected, total)
        tvCount.visibility = View.VISIBLE
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_main, menu)
        return true
    }

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        val apps = !::bottomNav.isInitialized || bottomNav.selectedItemId != R.id.nav_settings
        menu.findItem(R.id.action_select_all)?.isVisible = apps
        menu.findItem(R.id.action_deselect_all)?.isVisible = apps
        return super.onPrepareOptionsMenu(menu)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean =
        when (item.itemId) {
            R.id.action_select_all -> {
                adapter.selectAllDisplayed(true)
                saveCurrentSelection()
                updateCountText()
                true
            }

            R.id.action_deselect_all -> {
                adapter.selectAllDisplayed(false)
                saveCurrentSelection()
                updateCountText()
                true
            }

            R.id.action_export -> {
                exportConfig()
                true
            }

            R.id.action_import -> {
                showImportDialog()
                true
            }

            else -> {
                super.onOptionsItemSelected(item)
            }
        }

    private fun exportConfig() {
        val json = ConfigManager.exportToJson(this)
        copyToClipboard("BiometricBypass_Config", json)
        Toast.makeText(this, R.string.export_success, Toast.LENGTH_LONG).show()
    }

    private fun showImportDialog() {
        val dialogView = layoutInflater.inflate(R.layout.dialog_import, null)
        val editText = dialogView.findViewById<TextInputEditText>(R.id.et_import)

        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clipText =
            clipboard.primaryClip
                ?.getItemAt(0)
                ?.text
                ?.toString()
        if (clipText != null && clipText.trim().startsWith("{")) {
            editText.setText(clipText.trim())
        }

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.action_import)
            .setView(dialogView)
            .setPositiveButton(R.string.dialog_import_confirm) { _, _ ->
                val text =
                    editText.text
                        ?.toString()
                        ?.trim()
                        .orEmpty()
                if (ConfigManager.importFromJson(this, text)) {
                    Toast.makeText(this, R.string.import_success, Toast.LENGTH_SHORT).show()
                    val mode = ConfigManager.getMode(this)
                    if (mode == ConfigManager.MODE_BLACKLIST) {
                        toggleMode.check(R.id.btn_blacklist)
                    } else {
                        toggleMode.check(R.id.btn_whitelist)
                    }
                    setSwitchByCode(switchHardwareCrypto, ConfigManager.isHardwareCryptoEnabled(this))
                    switchLockscreenPay.isChecked = ConfigManager.isLockscreenPayEnabled(this)
                    switchFaceHint.isChecked = ConfigManager.isFaceHintEnabled(this)
                    refreshCloneFaceKeysSwitch()
                    loadApps()
                } else {
                    Toast.makeText(this, R.string.import_failed, Toast.LENGTH_SHORT).show()
                }
            }.setNegativeButton(R.string.dialog_cancel, null)
            .show()
    }

    private fun showAboutDialog() {
        val dialogView = layoutInflater.inflate(R.layout.dialog_about, null)
        val tvVersion = dialogView.findViewById<TextView>(R.id.tv_about_version)
        val cardRepo = dialogView.findViewById<MaterialCardView>(R.id.card_about_repo)

        tvVersion.text = getString(R.string.about_version_format, BuildConfig.VERSION_NAME)
        val repoUrl = getString(R.string.about_repo_url)

        val dialog =
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.about_title)
                .setView(dialogView)
                .create()

        cardRepo.setOnClickListener {
            dialog.dismiss()
            openRepoUrl(repoUrl)
        }
        cardRepo.setOnLongClickListener {
            copyToClipboard("ColorOSFacePass_Repo", repoUrl)
            Toast.makeText(this, R.string.about_link_copied, Toast.LENGTH_SHORT).show()
            true
        }

        dialog.show()
    }

    private fun toggleLanguage() {
        val appLocales = AppCompatDelegate.getApplicationLocales()
        val currentLang =
            if (!appLocales.isEmpty) {
                appLocales[0]?.language
            } else {
                resources.configuration.locales[0]?.language
            }
        val targetTag = if (currentLang == "en") "zh" else "en"
        AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(targetTag))
    }

    private fun openRepoUrl(url: String) {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
        val opened = runCatching { startActivity(intent) }.isSuccess
        if (!opened) {
            copyToClipboard("ColorOSFacePass_Repo", url)
            Toast.makeText(this, R.string.about_open_failed, Toast.LENGTH_SHORT).show()
        }
    }

    private fun copyToClipboard(
        label: String,
        text: String,
    ) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
    }

    private companion object {
        const val REQUEST_NOTIFICATIONS = 42
        const val STATE_TAB = "tab"
    }
}
