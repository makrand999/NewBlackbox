package top.niunaijun.blackboxa.update

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import top.niunaijun.blackboxa.R
import java.io.File

internal class AppUpdateUi(
    private val activity: AppCompatActivity,
    private val automatic: Boolean = false
) : DefaultLifecycleObserver {
    private val savedState = activity.savedStateRegistry.consumeRestoredStateForKey(SAVED_STATE)
    private var awaitingPermission = savedState?.getString(PENDING_APK)
    private var permissionGrantedFor = savedState?.getString(PERMITTED_APK)
    private val permissionSettings = activity.registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        val name = awaitingPermission
        awaitingPermission = null
        if (name != null && canInstall()) {
            permissionGrantedFor = name
            presentUpdate()
        }
    }

    init {
        activity.savedStateRegistry.registerSavedStateProvider(SAVED_STATE) {
            Bundle().apply {
                putString(PENDING_APK, awaitingPermission)
                putString(PERMITTED_APK, permissionGrantedFor)
            }
        }
        activity.lifecycle.addObserver(this)
        AppUpdates.result.observe(activity) { presentUpdate() }
    }

    override fun onResume(owner: LifecycleOwner) {
        presentUpdate()
        if (automatic) AppUpdates.check(activity)
    }

    fun checkNow() {
        toast(R.string.update_checking)
        AppUpdates.check(activity, manual = true)
    }

    private fun presentUpdate() {
        if (!activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) || activity.isFinishing) return
        val permittedApk = permissionGrantedFor
        if (permittedApk != null) {
            permissionGrantedFor = null
            install(AppUpdates.cachedApk(activity, permittedApk))
            return
        }
        val result = AppUpdates.result.value ?: return
        AppUpdates.result.value = null
        when (result) {
            is AppUpdates.Result.Ready -> offer(result.apk)
            AppUpdates.Result.Current -> toast(R.string.update_current)
            AppUpdates.Result.Failed -> toast(R.string.update_failed)
        }
    }

    private fun offer(apk: File) {
        if (canInstall()) {
            install(apk)
            return
        }
        AppUpdates.rememberOffer(activity, apk)
        AlertDialog.Builder(activity)
            .setTitle(R.string.update_ready)
            .setMessage(R.string.update_permission_message)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.update_open_settings) { _, _ ->
                awaitingPermission = apk.name
                try {
                    permissionSettings.launch(
                        Intent(
                            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.fromParts("package", activity.packageName, null)
                        )
                    )
                } catch (e: RuntimeException) {
                    awaitingPermission = null
                    showInstallerError(e)
                }
            }
            .show()
    }

    private fun canInstall(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || activity.packageManager.canRequestPackageInstalls()

    @Suppress("DEPRECATION")
    private fun install(apk: File) {
        if (!apk.isFile) {
            toast(R.string.update_failed)
            return
        }
        try {
            val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.updates", apk)
            activity.startActivity(
                Intent(Intent.ACTION_INSTALL_PACKAGE, uri)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            )
            AppUpdates.rememberOffer(activity, apk)
        } catch (e: RuntimeException) {
            showInstallerError(e)
        }
    }

    private fun showInstallerError(error: RuntimeException) {
        Log.w("AppUpdates", "Cannot open the Android installer", error)
        toast(R.string.update_installer_failed)
    }

    private fun toast(message: Int) = Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()

    private companion object {
        const val SAVED_STATE = "blackbox_updater"
        const val PENDING_APK = "pending_apk"
        const val PERMITTED_APK = "permitted_apk"
    }
}

class UpdateFileProvider : FileProvider()
