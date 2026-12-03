package top.niunaijun.blackboxa.bridge

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import top.niunaijun.blackbox.bridge.BridgePolicy

class BridgeRunnerActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var statusView: TextView
    private lateinit var keepAwakeBox: CheckBox
    private lateinit var autoArmBox: CheckBox

    private val refresh = object : Runnable {
        override fun run() {
            val armed = TransportService.isRunnerArmed()
            BridgePolicy.setRunnerVisible(this@BridgeRunnerActivity, armed)
            updateStatusText()
            applyWindowFlags(armed)
            if (armed) handler.postDelayed(this, 1500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT < 29) {
            finish()
            return
        }
        title = "Android test runner"
        val prefs = getSharedPreferences(EnrollmentActivity.SETTINGS, MODE_PRIVATE)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val inset = (16 * resources.displayMetrics.density).toInt()
            setPadding(inset, inset, inset, inset)
        }
        statusView = TextView(this)
        val activate = Button(this).apply {
            text = "Arm runner"
            setOnClickListener {
                TransportService.armRunner()
                ensureTransportStarted()
                handler.removeCallbacks(refresh)
                refresh.run()
            }
        }
        val disarm = Button(this).apply {
            text = "Disarm runner"
            setOnClickListener {
                TransportService.disarmRunner()
                handler.removeCallbacks(refresh)
                BridgePolicy.setRunnerVisible(this@BridgeRunnerActivity, false)
                applyWindowFlags(false)
                updateStatusText()
            }
        }
        keepAwakeBox = CheckBox(this).apply {
            text = "Dedicated lab mode (keep screen awake & dim)"
            isChecked = prefs.getBoolean("lab_keep_awake", false)
            setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean("lab_keep_awake", checked).apply()
                applyWindowFlags(TransportService.isRunnerArmed())
                updateStatusText()
            }
        }
        autoArmBox = CheckBox(this).apply {
            text = "Auto-arm on startup / reboot"
            isChecked = prefs.getBoolean("lab_auto_arm", true)
            setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean("lab_auto_arm", checked).apply()
                if (checked) {
                    TransportService.armRunner()
                    ensureTransportStarted()
                    handler.removeCallbacks(refresh)
                    refresh.run()
                } else {
                    updateStatusText()
                }
            }
        }
        val overlay = Button(this).apply {
            text = "Grant background launch (Overlay)"
            setOnClickListener {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                )
            }
        }
        val connection = Button(this).apply {
            text = "Configure VPS connection"
            setOnClickListener {
                startActivity(Intent(this@BridgeRunnerActivity, EnrollmentActivity::class.java))
            }
        }
        layout.addView(statusView)
        layout.addView(connection)
        layout.addView(activate)
        layout.addView(disarm)
        layout.addView(keepAwakeBox)
        layout.addView(autoArmBox)
        layout.addView(overlay)
        val scroll = ScrollView(this).apply { addView(layout) }
        setContentView(scroll)
        updateStatusText()
    }

    override fun onResume() {
        super.onResume()
        val armed = TransportService.isRunnerArmed()
        applyWindowFlags(armed)
        updateStatusText()
        if (armed) {
            handler.removeCallbacks(refresh)
            refresh.run()
        }
    }

    override fun onPause() {
        handler.removeCallbacks(refresh)
        BridgePolicy.setRunnerVisible(this, false)
        super.onPause()
    }

    private fun isEnrolled(): Boolean {
        val prefs = getSharedPreferences(EnrollmentActivity.SETTINGS, MODE_PRIVATE)
        val endpoint = prefs.getString("endpoint", "") ?: ""
        val deviceId = prefs.getString("device_id", "") ?: ""
        return EnrollmentActivity.validEndpoint(endpoint) != null && deviceId.isNotEmpty()
    }

    private fun ensureTransportStarted() {
        try {
            startForegroundService(Intent(this, TransportService::class.java))
        } catch (ignored: Exception) {
        }
    }

    private fun applyWindowFlags(armed: Boolean) {
        val prefs = getSharedPreferences(EnrollmentActivity.SETTINGS, MODE_PRIVATE)
        val keepAwake = prefs.getBoolean("lab_keep_awake", false)
        if (keepAwake) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                setShowWhenLocked(true)
                setTurnScreenOn(true)
            }
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                setShowWhenLocked(false)
                setTurnScreenOn(false)
            }
        }
        val params = window.attributes
        params.screenBrightness = if (keepAwake && armed) {
            0.01f
        } else {
            WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        }
        window.attributes = params
    }

    private fun updateStatusText() {
        val prefs = getSharedPreferences(EnrollmentActivity.SETTINGS, MODE_PRIVATE)
        val armed = TransportService.isRunnerArmed()
        val overlayGranted = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && Settings.canDrawOverlays(this)
        val keepAwake = prefs.getBoolean("lab_keep_awake", false)
        val autoArm = prefs.getBoolean("lab_auto_arm", true)
        val adbAddress = TransportService.getAdbListenAddress()
        val vpsStatus = TransportService.getVpsStatus()
        statusView.text = buildString {
            append(if (armed) "Runner armed." else "Runner disarmed.")
            append(" VPS enrolled: ").append(if (isEnrolled()) "yes" else "no")
            if (vpsStatus.isNotEmpty()) {
                append("\nVPS: ").append(vpsStatus)
            }
            append("\nTailscale ADB: ").append(
                if (adbAddress.isNotEmpty()) "adb connect $adbAddress" else "waiting for Tailscale"
            )
            append("\nBackground launch (Overlay): ").append(if (overlayGranted) "granted" else "not granted")
            append("\nDedicated lab keep-awake: ").append(if (keepAwake) "on" else "off")
            append("\nAuto-arm on boot/startup: ").append(if (autoArm) "on" else "off")
            if (armed) {
                append("\nAgents can install, launch, and test apps autonomously.")
            } else {
                append("\nTap Arm runner to let VPS or Tailscale ADB agents test apps in BlackBox.")
            }
        }
    }
}
