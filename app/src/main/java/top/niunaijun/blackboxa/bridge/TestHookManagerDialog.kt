package top.niunaijun.blackboxa.bridge

import android.os.Bundle
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import top.niunaijun.blackboxa.R
import top.niunaijun.blackboxa.databinding.DialogTestHooksBinding
import top.niunaijun.blackboxa.databinding.RowTestHookBinding

class TestHookManagerDialog : BottomSheetDialogFragment() {
    private var binding: DialogTestHooksBinding? = null
    private lateinit var broker: TestHookClient
    private var state = JSONObject()
    private var changing = false
    private var changeSequence = 0L

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        return DialogTestHooksBinding.inflate(inflater, container, false).also { binding = it }.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val screen = checkNotNull(binding)
        changing = false
        broker = TestHookClient(requireContext())
        broker.bind()
        screen.closeHooks.setOnClickListener { dismiss() }
        screen.restartGuest.setOnClickListener { promptRestart() }
        screen.stopGuest.setOnClickListener { promptStop() }
        screen.locationHook.hookName.setText(R.string.test_hook_location)
        screen.locationHook.hookEnabled.setText(R.string.test_hook_location_switch)
        screen.locationHook.hookConfigure.isVisible = true
        screen.locationHook.hookConfigure.setOnClickListener { editLocation() }
        screen.offlineHook.hookName.setText(R.string.test_hook_offline)
        screen.offlineHook.hookDetails.setText(R.string.test_hook_offline_details)
        screen.offlineHook.hookEnabled.setText(R.string.test_hook_offline_switch)

        viewLifecycleOwner.lifecycleScope.launch {
            while (isActive) {
                if (isResumed && !changing && broker.connected()) {
                    val readSequence = changeSequence
                    val result = call("test_hooks.list", JSONObject())
                    if (!changing && readSequence == changeSequence && result?.has("available") == true) {
                        state = result
                        render()
                    } else if (!changing && readSequence == changeSequence) {
                        showConnectionState(R.string.test_hooks_disconnected)
                    }
                } else if (isResumed && !changing && state.length() > 0) {
                    showConnectionState(R.string.test_hooks_disconnected)
                }
                delay(1_500)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        (dialog as? BottomSheetDialog)?.behavior?.state = BottomSheetBehavior.STATE_EXPANDED
    }

    override fun onDestroyView() {
        broker.unbind()
        binding = null
        super.onDestroyView()
    }

    private fun showConnectionState(message: Int) {
        state = JSONObject()
        binding?.hookCards?.isVisible = false
        binding?.targetApp?.setText(message)
    }

    private fun render() {
        val screen = binding ?: return
        val available = state.optBoolean("available")
        screen.hookCards.isVisible = available
        if (!available) {
            screen.targetApp.setText(R.string.test_hooks_empty)
            return
        }
        screen.targetApp.text = getString(
            R.string.test_hooks_app, state.optString("package_name"), state.optInt("user_id")
        )
        val nextLaunch = state.optJSONObject("next_launch") ?: JSONObject()
        val processes = state.optJSONArray("processes") ?: JSONArray()
        val point = nextLaunch.optJSONObject("saved_location")
        screen.locationHook.hookDetails.text = if (point == null) {
            getString(R.string.test_hook_location_empty)
        } else {
            getString(R.string.test_hook_coordinates, point.optString("latitude"), point.optString("longitude"))
        }
        bindRow(screen.locationHook, "mock_location", nextLaunch, processes)
        bindRow(screen.offlineHook, "offline", nextLaunch, processes)
        screen.restartPending.isVisible = state.optBoolean("restart_pending")
        screen.restartGuest.setText(
            if (processes.length() == 0) R.string.test_hooks_start else R.string.test_hooks_restart
        )
        screen.restartGuest.isEnabled = !changing
        screen.stopGuest.isVisible = processes.length() > 0
        screen.stopGuest.isEnabled = !changing
    }

    private fun bindRow(row: RowTestHookBinding, key: String, next: JSONObject, processes: JSONArray) {
        var ready = 0
        var enabled = 0
        for (index in 0 until processes.length()) {
            val process = processes.optJSONObject(index) ?: continue
            if (process.optBoolean("ready")) {
                ready++
                if (process.optBoolean(key)) enabled++
            }
        }
        row.hookRuntime.text = when {
            processes.length() == 0 -> getString(R.string.test_hook_not_running)
            ready == 0 -> getString(R.string.test_hook_starting)
            ready == processes.length() && enabled == ready -> getString(R.string.test_hook_running_on)
            ready == processes.length() && enabled == 0 -> getString(R.string.test_hook_running_off)
            else -> getString(R.string.test_hook_running_partial, enabled, processes.length())
        }
        row.hookEnabled.setOnCheckedChangeListener(null)
        row.hookEnabled.isChecked = next.optBoolean(key)
        row.hookEnabled.isEnabled = !changing
        row.hookConfigure.isEnabled = !changing
        row.hookEnabled.setOnCheckedChangeListener { button, checked ->
            if (key == "mock_location" && checked && next.optJSONObject("saved_location") == null) {
                button.setOnCheckedChangeListener(null)
                render()
                editLocation()
            } else {
                setHook(state.optString("scope"), key, checked)
            }
        }
    }

    private fun editLocation() {
        val scope = state.optString("scope")
        val point = state.optJSONObject("next_launch")?.optJSONObject("saved_location")
        val fields = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            val inset = (24 * resources.displayMetrics.density).toInt()
            setPadding(inset, 8, inset, 0)
        }
        fun coordinate(label: Int, key: String): TextInputEditText {
            val input = TextInputLayout(requireContext()).apply { hint = getString(label) }
            val field = TextInputEditText(input.context).apply {
                inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or
                    InputType.TYPE_NUMBER_FLAG_SIGNED
                setText(point?.optString(key))
            }
            input.addView(field, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            fields.addView(input)
            return field
        }
        val latitude = coordinate(R.string.test_hook_latitude, "latitude")
        val longitude = coordinate(R.string.test_hook_longitude, "longitude")
        val editor = MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.test_hook_edit_location)
            .setView(fields)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.test_hook_save_location, null)
            .show()
        editor.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
            val lat = latitude.text.toString().replace(',', '.').toDoubleOrNull()
            val lon = longitude.text.toString().replace(',', '.').toDoubleOrNull()
            if (lat == null || lon == null || lat !in -90.0..90.0 || lon !in -180.0..180.0) {
                val invalid = if (lat == null || lat !in -90.0..90.0) latitude else longitude
                invalid.error = getString(R.string.test_hook_invalid_coordinates)
                return@setOnClickListener
            }
            editor.dismiss()
            setHook(scope, "mock_location", true, JSONObject().put("latitude", lat).put("longitude", lon))
        }
    }

    private fun setHook(scope: String, key: String, enabled: Boolean, location: JSONObject? = null) {
        val args = JSONObject().put("scope", scope).put("hook", key).put("enabled", enabled)
        if (location != null) args.put("location", location)
        perform("test_hooks.set", args, R.string.test_hooks_saving, R.string.test_hooks_saved)
    }

    private fun promptRestart() {
        val args = JSONObject().put("scope", state.optString("scope"))
        val start = {
            perform("test_hooks.restart", args, R.string.test_hooks_launching, R.string.test_hooks_started)
        }
        if ((state.optJSONArray("processes")?.length() ?: 0) > 0) {
            MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.test_hooks_restart)
                .setMessage(R.string.test_hooks_restart_message)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.test_hooks_restart) { _, _ -> start() }
                .show()
        } else {
            start()
        }
    }

    private fun promptStop() {
        val args = JSONObject().put("scope", state.optString("scope"))
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.test_hooks_stop)
            .setMessage(R.string.test_hooks_stop_message)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.test_hooks_stop) { _, _ ->
                perform("test_hooks.stop", args, R.string.test_hooks_stopping, R.string.test_hooks_stopped)
            }
            .show()
    }

    private fun perform(method: String, args: JSONObject, progress: Int, success: Int) {
        if (changing) return
        changeSequence++
        changing = true
        binding?.hookFeedback?.setText(progress)
        render()
        viewLifecycleOwner.lifecycleScope.launch {
            val result = call(method, args)
            if (result?.has("available") == true) state = result
            if (result?.optString("error") == "test_hook_target_changed") state = JSONObject()
            changing = false
            render()
            val message = when {
                result == null -> R.string.test_hooks_error
                result.optString("error") == "test_hook_target_changed" -> R.string.test_hooks_changed
                result.has("error") -> R.string.test_hooks_error
                else -> success
            }
            binding?.hookFeedback?.setText(message)
        }
    }

    private suspend fun call(method: String, args: JSONObject): JSONObject? = withContext(Dispatchers.IO) {
        try {
            val result = broker.request(method, args)
            result.getString("error")?.let { JSONObject().put("error", it) }
                ?: result.getString("json")?.let { JSONObject(it) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }
}
