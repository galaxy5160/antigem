package ai.antigem.data.agent.cline

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Cline choices remembered across sessions: provider, model, Plan/Act mode, and auto-approve toggle. */
class ClinePreferences(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("cline_prefs", Context.MODE_PRIVATE)

    private val _model = MutableStateFlow(prefs.getString(KEY_MODEL, "").orEmpty())
    val model: StateFlow<String> = _model.asStateFlow()

    private val _provider = MutableStateFlow(prefs.getString(KEY_PROVIDER, "").orEmpty())
    val provider: StateFlow<String> = _provider.asStateFlow()

    private val _mode = MutableStateFlow(prefs.getString(KEY_MODE, MODE_ACT) ?: MODE_ACT)
    /** [MODE_ACT] or [MODE_PLAN]. */
    val mode: StateFlow<String> = _mode.asStateFlow()

    private val _autoApprove = MutableStateFlow(prefs.getBoolean(KEY_AUTO_APPROVE, false))
    val autoApprove: StateFlow<Boolean> = _autoApprove.asStateFlow()

    fun setModel(id: String) {
        prefs.edit().putString(KEY_MODEL, id).apply()
        _model.value = id
    }

    fun setProvider(id: String) {
        prefs.edit().putString(KEY_PROVIDER, id).apply()
        _provider.value = id
    }

    fun setMode(mode: String) {
        val clean = if (mode == MODE_PLAN) MODE_PLAN else MODE_ACT
        prefs.edit().putString(KEY_MODE, clean).apply()
        _mode.value = clean
    }

    fun setAutoApprove(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_APPROVE, enabled).apply()
        _autoApprove.value = enabled
    }

    companion object {
        private const val KEY_MODEL = "model"
        private const val KEY_PROVIDER = "provider"
        private const val KEY_MODE = "mode"
        private const val KEY_AUTO_APPROVE = "auto_approve"

        const val MODE_ACT = "act"
        const val MODE_PLAN = "plan"
    }
}
