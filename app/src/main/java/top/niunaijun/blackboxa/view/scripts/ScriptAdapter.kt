package top.niunaijun.blackboxa.view.scripts

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import org.json.JSONObject
import top.niunaijun.blackboxa.databinding.ItemScriptBinding

class ScriptAdapter(
    private val onToggle: (String, Boolean) -> Unit,
    private val onSelect: (JSONObject) -> Unit
) : RecyclerView.Adapter<ScriptAdapter.ViewHolder>() {

    private val items = mutableListOf<JSONObject>()
    private var liveHits: Map<String, Long> = emptyMap()
    private var liveErrors: Map<String, String> = emptyMap()
    private var appRunning = false
    private var restartRequired = false

    fun submit(
        scripts: List<JSONObject>,
        hits: Map<String, Long>,
        errors: Map<String, String>,
        running: Boolean,
        restartNeeded: Boolean
    ) {
        items.clear()
        items.addAll(scripts)
        liveHits = hits
        liveErrors = errors
        appRunning = running
        restartRequired = restartNeeded
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemScriptBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(items[position])
    }

    override fun getItemCount(): Int = items.size

    inner class ViewHolder(private val b: ItemScriptBinding) : RecyclerView.ViewHolder(b.root) {
        fun bind(script: JSONObject) {
            val id = script.optString("id")
            val name = script.optString("name", id)
            val version = script.optString("version", "1.0.0")
            val pkg = script.optString("package_name", "*")
            val desc = script.optString("description", "")
            val enabled = script.optBoolean("enabled", true)

            val caps = mutableListOf<String>()
            val capsArr = script.optJSONArray("capabilities")
            if (capsArr != null) {
                for (i in 0 until capsArr.length()) {
                    val c = capsArr.optString(i)
                    if (c.isNotEmpty()) caps.add(c.uppercase())
                }
            }
            val targetLabel = if (pkg == "*") "All Apps" else pkg
            b.scriptName.text = name
            b.scriptVersion.text = "v$version"
            b.scriptTarget.text = if (caps.isEmpty()) targetLabel else "$targetLabel  ·  ${caps.joinToString(" · ")}"
            b.scriptDescription.text = if (desc.isEmpty()) "Runtime customization script" else desc

            val err = liveErrors[id]
            val hits = liveHits[id] ?: 0L
            b.scriptStatus.text = when {
                !enabled -> "Disabled"
                err != null -> "Error: $err"
                appRunning && restartRequired && script.optBoolean("restart_required_on_toggle") ->
                    "Restart app to apply"
                appRunning -> if (hits > 0) "Active · $hits hits" else "Active in running app"
                else -> "Enabled · runs on app launch"
            }

            b.scriptEnabled.setOnCheckedChangeListener(null)
            b.scriptEnabled.isChecked = enabled
            b.scriptEnabled.setOnCheckedChangeListener { _, isChecked ->
                onToggle(id, isChecked)
            }

            b.root.setOnClickListener {
                onSelect(script)
            }
        }
    }
}
