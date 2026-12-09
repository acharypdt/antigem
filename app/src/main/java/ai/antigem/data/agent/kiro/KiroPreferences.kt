package ai.antigem.data.agent.kiro

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Kiro's settings. Kiro's Linux build normally runs inside the proot-distro Ubuntu container on a phone
 * ([container]); on a server or in the Ubuntu chroot it runs directly ("").
 */
class KiroPreferences(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private val _container = MutableStateFlow(prefs.getString(KEY_CONTAINER, "") ?: "")
    /** The proot-distro container Kiro runs in ("" = the bridge's own environment). */
    val container: StateFlow<String> = _container.asStateFlow()

    private val _bin = MutableStateFlow(prefs.getString(KEY_BIN, "") ?: "")
    /** A custom kiro-cli path ("" = `kiro-cli` on PATH). */
    val bin: StateFlow<String> = _bin.asStateFlow()

    private val _model = MutableStateFlow(prefs.getString(KEY_MODEL, "") ?: "")
    val model: StateFlow<String> = _model.asStateFlow()

    private val _effort = MutableStateFlow(prefs.getString(KEY_EFFORT, "") ?: "")
    val effort: StateFlow<String> = _effort.asStateFlow()

    fun setContainer(value: String) {
        val v = value.trim()
        prefs.edit().putString(KEY_CONTAINER, v).apply()
        _container.value = v
    }

    fun setBin(value: String) {
        val v = value.trim()
        prefs.edit().putString(KEY_BIN, v).apply()
        _bin.value = v
    }

    fun setModel(value: String) {
        val v = value.trim()
        prefs.edit().putString(KEY_MODEL, v).apply()
        _model.value = v
    }

    fun setEffort(value: String) {
        val v = value.trim()
        prefs.edit().putString(KEY_EFFORT, v).apply()
        _effort.value = v
    }

    companion object {
        private const val PREFS = "kiro_prefs"
        private const val KEY_CONTAINER = "container"
        private const val KEY_BIN = "bin"
        private const val KEY_MODEL = "model"
        private const val KEY_EFFORT = "effort"

        /** The container Kiro usually needs on a phone (the one REA and the Android tools share). */
        const val DEFAULT_CONTAINER = "ubuntu"
    }
}
