package com.chipherlock.app

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.chipherlock.app.databinding.ActivityMainBinding
import com.chipherlock.app.BuildConfig
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val PERMISSIONS_REQUEST_CODE = 100

    private lateinit var loginScreen: LoginScreen
    private var startupSound: android.media.MediaPlayer? = null

    private val REQUIRED_PERMISSIONS = buildList {
        add(Manifest.permission.READ_SMS)
        add(Manifest.permission.RECEIVE_SMS)
        add(Manifest.permission.ACCESS_FINE_LOCATION)
        add(Manifest.permission.ACCESS_COARSE_LOCATION)
        add(Manifest.permission.ACCESS_WIFI_STATE)
        add(Manifest.permission.CHANGE_WIFI_STATE)
        add(Manifest.permission.READ_CONTACTS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            add(Manifest.permission.POST_NOTIFICATIONS)
        }
    }.toTypedArray()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // LEGAL GATE - until the user has read and accepted the Terms and Privacy Policy,
        // nothing else runs: no startup sound, no permission prompts, no Master Key screen.
        if (!LegalConsent.isAccepted(this)) {
            startActivity(LegalConsentActivity.intentFor(this, intent))
            finish()
            return
        }

        // Startup sound — plays on media stream, respects silent mode
        try {
            startupSound = android.media.MediaPlayer.create(this, R.raw.startup_sound)
            startupSound?.setOnCompletionListener { it.release(); startupSound = null }
            startupSound?.start()
        } catch (_: Exception) { }

        // REM-005 — block screenshots, screen recording, and Recent Apps preview.
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)

        // Phase 6 — root/tamper detection via RootBeer.
        // Warns the user if the device is rooted; does not block access because
        // legitimate power users may run rooted devices. The warning ensures
        // informed consent about the elevated risk to vault security.
        val rootBeer = com.scottyab.rootbeer.RootBeer(this)
        if (rootBeer.isRooted) {
            android.app.AlertDialog.Builder(this)
                .setTitle("Security Warning")
                .setMessage(
                    "This device appears to be rooted or tampered with.\n\n" +
                            "Rooted devices have reduced security guarantees. " +
                            "Your vault data may be accessible to other apps with root access.\n\n" +
                            "Proceed with caution."
                )
                .setPositiveButton("I Understand") { d, _ -> d.dismiss() }
                .setCancelable(false)
                .show()
        }

        // REM-006 — debug: custom crash handler. Release: Firebase Crashlytics.
        if (BuildConfig.DEBUG) {
            installCrashHandler()
        } else {
            PrivacyChoices.applyFirebase(this)   // PATCH 6: collection follows the user's choice (default off)
        }

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // REM-006 — debug: show local crash log. Release: Crashlytics handles it.
        if (BuildConfig.DEBUG) {
            showPreviousCrashIfAny()
        } else {
            // Clean up any leftover debug crash file from a previous debug build.
            File(filesDir, "last_crash.txt").takeIf { it.exists() }?.delete()
            // Log app start event to Crashlytics for session tracking.
            com.google.firebase.crashlytics.FirebaseCrashlytics.getInstance()
                .log("App started — release build")
        }

        requestAppPermissions()
        setupBottomNavigation()
        handleIncomingAlert(savedInstanceState)

        loginScreen = LoginScreen(this, binding.loginOverlay) { onSessionUnlocked() }
        if (VaultAuthManager.shouldGate()) loginScreen.show(animate = true) else openPendingTab()
    }


    private fun installCrashHandler() {
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        val crashFile = File(filesDir, "last_crash.txt")
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val sw = StringWriter()
                throwable.printStackTrace(PrintWriter(sw))
                val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
                crashFile.writeText(
                    "═══════════════════════════════════════════════\n" +
                            "CHIPHERLOCK crash at $ts\n" +
                            "Thread: ${thread.name}\n" +
                            "═══════════════════════════════════════════════\n\n" +
                            sw.toString()
                )
            } catch (_: Throwable) { /* writing failed — give up gracefully */ }
            defaultHandler?.uncaughtException(thread, throwable)
        }
    }

    private fun showPreviousCrashIfAny() {
        val crashFile = File(filesDir, "last_crash.txt")
        if (!crashFile.exists()) return
        val text = try { crashFile.readText() } catch (_: Throwable) { return }
        if (text.isBlank()) return

        // Show in a dismissable dialog so the user can read it and screenshot it.
        // The dialog is intentionally selectable text so it can be copied too.
        val tv = android.widget.TextView(this).apply {
            setText(text)
            setTextIsSelectable(true)
            textSize = 11f
            setPadding(40, 30, 40, 30)
            typeface = android.graphics.Typeface.MONOSPACE
        }
        val scroll = android.widget.ScrollView(this).apply { addView(tv) }

        android.app.AlertDialog.Builder(this)
            .setTitle("Previous crash log")
            .setView(scroll)
            .setPositiveButton("Dismiss") { d, _ -> d.dismiss() }
            .setNegativeButton("Clear log") { _, _ -> crashFile.delete() }
            .show()
    }

    // PATCH 2 — deep links carry only a short tab name. Alert text is never
    // accepted from an intent, so another app cannot feed content into the UI.
    private var pendingTabAfterUnlock: Int? = null

    private fun handleIncomingAlert(savedInstanceState: Bundle?) {
        // Only act on a fresh launch. A rotation or process restore re-delivers the
        // old intent and must not jump to a tab again.
        val openTab = if (savedInstanceState == null) intent.getStringExtra(EXTRA_OPEN_TAB) else null
        intent.removeExtra(EXTRA_OPEN_TAB)

        when (openTab) {
            TAB_HISTORY -> {
                // SmsFragment opens its History tab when this marker exists (value is a constant).
                getSharedPreferences("scam_alert_prefs", MODE_PRIVATE)
                    .edit().putString("pending_alert", "notification").apply()
            }
            // Report is vault-gated: remember it and open it after the user unlocks.
            TAB_REPORT -> pendingTabAfterUnlock = R.id.nav_report
        }

        // Always land on SMS first (the vault gate must never fire before the login screen exists).
        supportFragmentManager.beginTransaction()
            .replace(R.id.fragment_container, SmsFragment.newInstance(null))
            .commit()
        binding.bottomNavigation.selectedItemId = R.id.nav_sms
    }

    private fun openPendingTab() {
        val tab = pendingTabAfterUnlock ?: return
        pendingTabAfterUnlock = null
        binding.bottomNavigation.selectedItemId = tab
    }

    private fun setupBottomNavigation() {
        binding.bottomNavigation.setOnItemSelectedListener { item ->
            // REM-002 — vault + report need an unlocked session; the Login page provides it.
            if (isVaultTab(item.itemId) && VaultAuthManager.shouldGate()) {
                loginScreen.show(animate = true)
                loginScreen.focusInput()
                return@setOnItemSelectedListener false
            }
            showFragment(fragmentFor(item.itemId))
            true
        }
    }

    private fun isVaultTab(itemId: Int) = itemId == R.id.nav_vault || itemId == R.id.nav_report

    private fun fragmentFor(itemId: Int): androidx.fragment.app.Fragment = when (itemId) {
        R.id.nav_sms     -> SmsFragment.newInstance(null)
        R.id.nav_vault   -> VaultFragment()
        R.id.nav_network -> NetworkFragment()
        R.id.nav_coach   -> HelpDeskFragment()
        R.id.nav_report  -> ReportFragment()
        else             -> SmsFragment.newInstance(null)
    }

    private fun showFragment(fragment: androidx.fragment.app.Fragment) {
        supportFragmentManager.beginTransaction()
            .replace(R.id.fragment_container, fragment)
            .commit()
    }

    // ─── Session lock: Master Key on app open and on return from background ───
    private var vaultTabCleared = false

    private fun onSessionUnlocked() {
        val selected = binding.bottomNavigation.selectedItemId
        if (vaultTabCleared && isVaultTab(selected)) showFragment(fragmentFor(selected))
        vaultTabCleared = false
        openPendingTab()   // PATCH 2 — finish a deep link that needed the unlock
        PrivacyChoices.showIfFirstTime(this)   // PATCH 6
    }

    private fun lockSession() {
        // PATCH 10 — lock first. Nothing below may leave the vault open if it throws,
        // and onStop can run before the views exist.
        VaultAuthManager.markLocked()
        if (!::binding.isInitialized || !::loginScreen.isInitialized) return
        try {
            if (isVaultTab(binding.bottomNavigation.selectedItemId)) {
                // Drop the decrypted vault UI; it is rebuilt after the next unlock.
                supportFragmentManager.beginTransaction()
                    .replace(R.id.fragment_container, androidx.fragment.app.Fragment())
                    .commitAllowingStateLoss()
                vaultTabCleared = true
            }
        } catch (_: Exception) { /* the vault is already locked; the UI is rebuilt on unlock */ }
        try { loginScreen.show(animate = false) } catch (_: Exception) { }
    }

    override fun onStart() {
        super.onStart()
        if (::loginScreen.isInitialized && loginScreen.isShowing) loginScreen.focusInput()
    }

    // PATCH 1 — clear a leftover password clip when the app is focused again.
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        ClipboardWiper.appInForeground = hasFocus
        if (hasFocus) ClipboardWiper.wipeIfDue(this)
    }

    override fun onStop() {
        super.onStop()
        if (isChangingConfigurations) return
        // PATCH 10 — loginScreen may not exist yet; the session must still lock.
        val authBusy = ::loginScreen.isInitialized && loginScreen.authInProgress
        if (!authBusy) lockSession()
    }

    override fun onPause() {
        super.onPause()
        startupSound?.release()
        startupSound = null
    }

    private fun requestAppPermissions() {
        val missing = REQUIRED_PERMISSIONS.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(
                this,
                missing.toTypedArray(),
                PERMISSIONS_REQUEST_CODE
            )
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
    }

    companion object {
        const val EXTRA_OPEN_TAB = "open_tab"
        const val TAB_HISTORY = "history"
        const val TAB_REPORT = "report"
    }
}
