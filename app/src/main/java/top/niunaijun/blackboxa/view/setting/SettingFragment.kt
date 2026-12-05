package top.niunaijun.blackboxa.view.setting

import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import top.niunaijun.blackbox.BlackBoxCore
import top.niunaijun.blackbox.bridge.scripts.BridgeScriptStore
import top.niunaijun.blackboxa.R
import top.niunaijun.blackboxa.app.AppManager
import top.niunaijun.blackboxa.bridge.BridgeRunnerActivity
import top.niunaijun.blackboxa.util.toast

class SettingFragment : PreferenceFragmentCompat() {

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        setPreferencesFromResource(R.xml.setting, rootKey)

        findPreference<Preference>("check_app_update")?.setOnPreferenceClickListener {
            (requireActivity() as SettingActivity).appUpdates.checkNow()
            true
        }

        invalidHideState {
            val rootHidePreference: Preference = (findPreference("root_hide")!!)
            val hideRoot = AppManager.mBlackBoxLoader.hideRoot()
            rootHidePreference.setDefaultValue(hideRoot)
            rootHidePreference
        }

        invalidHideState {
            val daemonPreference: Preference = (findPreference("daemon_enable")!!)
            val mDaemonEnable = AppManager.mBlackBoxLoader.daemonEnable()
            daemonPreference.setDefaultValue(mDaemonEnable)
            daemonPreference
        }

        invalidHideState {
            val disableFlagSecurePreference: Preference = (findPreference("disable_flag_secure")!!)
            val mDisableFlagSecure = AppManager.mBlackBoxLoader.disableFlagSecure()
            disableFlagSecurePreference.setDefaultValue(mDisableFlagSecure)
            disableFlagSecurePreference
        }

        invalidHideState {
            val sfiAuditPreference: Preference = (findPreference("sfi_audit_enable")!!)
            val mSfiAuditEnable = AppManager.mBlackBoxLoader.sfiAuditEnable()
            sfiAuditPreference.setDefaultValue(mSfiAuditEnable)
            sfiAuditPreference
        }

        findPreference<androidx.preference.SwitchPreferenceCompat>("script_floating_toggle")?.apply {
            isChecked = BridgeScriptStore.isOverlayEnabled(requireContext())
            setOnPreferenceChangeListener { _, newValue ->
                BridgeScriptStore.setOverlayEnabled(requireContext(), newValue == true)
                true
            }
        }

        findPreference<Preference>("test_runner")?.apply {
            isVisible = Build.VERSION.SDK_INT >= 29
            setOnPreferenceClickListener {
                startActivity(Intent(requireContext(), BridgeRunnerActivity::class.java))
                true
            }
        }
        initSendLogs()
    }

    private fun invalidHideState(block: () -> Preference) {
        val pref = block()
        pref.setOnPreferenceChangeListener { preference, newValue ->
            val tmpHide = (newValue == true)
            when (preference.key) {
                "root_hide" -> {

                    AppManager.mBlackBoxLoader.invalidHideRoot(tmpHide)
                }
                "daemon_enable" -> {
                    AppManager.mBlackBoxLoader.invalidDaemonEnable(tmpHide)
                }
                "disable_flag_secure" -> {
                    AppManager.mBlackBoxLoader.invalidDisableFlagSecure(tmpHide)
                }
                "sfi_audit_enable" -> {
                    AppManager.mBlackBoxLoader.invalidSfiAuditEnable(tmpHide)
                }
            }

            toast(R.string.restart_module)
            return@setOnPreferenceChangeListener true
        }
    }
    private fun initSendLogs() {
        val sendLogsPreference: Preference? = findPreference("send_logs")
        sendLogsPreference?.setOnPreferenceClickListener {
            it.isEnabled = false
            BlackBoxCore.get()
                    .sendLogs(
                            "Manual Log Upload from Settings",
                            true,
                            object : BlackBoxCore.LogSendListener {
                                override fun onSuccess() {
                                    activity?.runOnUiThread { sendLogsPreference.isEnabled = true }
                                }

                                override fun onFailure(error: String?) {
                                    activity?.runOnUiThread { sendLogsPreference.isEnabled = true }
                                }
                            }
                    )
            toast("Sending logs... (Check notifications for status)")
            true
        }
    }
}
