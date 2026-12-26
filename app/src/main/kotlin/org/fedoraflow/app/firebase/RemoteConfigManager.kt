package org.fedoraflow.app.firebase

import android.content.Context
import android.util.Log
import com.google.firebase.Firebase
import com.google.firebase.FirebaseApp
import com.google.firebase.remoteconfig.remoteConfig
import com.google.firebase.remoteconfig.remoteConfigSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.fedoraflow.app.R
import org.fedoraflow.core.model.DesktopEnvironment

/**
 * Snapshot of runtime knobs managed by Firebase Remote Config with verified local defaults.
 */
data class RemoteRuntimeConfig(
    val fedora44Xfce4Packages: String = DEFAULT_XFCE4_PACKAGES,
    val fedora44LxqtPackages: String = DEFAULT_LXQT_PACKAGES,
    val prootExtraFlags: String = "",
    val virglAngleEnvJson: String = DEFAULT_VIRGL_ANGLE_ENV_JSON,
    val aiModelName: String = DEFAULT_AI_MODEL_NAME,
    val aiSystemInstruction: String = DEFAULT_AI_SYSTEM_INSTRUCTION,
    val autoHealMaxRetries: Int = DEFAULT_AUTO_HEAL_MAX_RETRIES,
    val source: String = "defaults"
) {
    companion object {
        const val KEY_XFCE4_PACKAGES = "fedora44_xfce4_packages"
        const val KEY_LXQT_PACKAGES = "fedora44_lxqt_packages"
        const val KEY_PROOT_EXTRA_FLAGS = "proot_extra_flags"
        const val KEY_VIRGL_ANGLE_ENV_JSON = "virgl_angle_env_json"
        const val KEY_AI_MODEL_NAME = "ai_model_name"
        const val KEY_AI_SYSTEM_INSTRUCTION = "ai_system_instruction"
        const val KEY_AUTO_HEAL_MAX_RETRIES = "auto_heal_max_retries"

        const val DEFAULT_XFCE4_PACKAGES =
            "xfce4-session xfwm4 xfce4-panel xfdesktop xfce4-terminal xfce4-settings xfce4-appfinder " +
                "thunar xfce4-notifyd dbus-x11 xrandr xrdb xset xsetroot xhost xmodmap xdpyinfo xprop " +
                "xwininfo dejavu-sans-fonts dejavu-sans-mono-fonts adwaita-icon-theme xdg-utils"

        const val DEFAULT_LXQT_PACKAGES =
            "lxqt-session lxqt-panel lxqt-runner lxqt-config lxqt-notificationd lxqt-qtplugin openbox " +
                "pcmanfm-qt qterminal dbus-x11 xrandr xrdb xset xsetroot xhost xmodmap xdpyinfo xprop " +
                "xwininfo dejavu-sans-fonts dejavu-sans-mono-fonts adwaita-icon-theme xdg-utils"

        const val DEFAULT_VIRGL_ANGLE_ENV_JSON =
            """{"GALLIUM_DRIVER":"virpipe","ANGLE_DEFAULT_PLATFORM":"vulkan","EGL_PLATFORM":"x11","VTEST_SOCKET_NAME":"/tmp/.virgl_test","LIBGL_DRI3_DISABLE":"1"}"""

        const val DEFAULT_AI_MODEL_NAME = "gemini-2.5-flash"

        const val DEFAULT_AI_SYSTEM_INSTRUCTION =
            "You are FedoraFlow's autonomous Android/Linux supervisor running on ARM64 Android tablets " +
                "(Mali/Adreno, 90Hz high-DPI). Inspect workspace state and Stage Console logs using your " +
                "tools before acting. Fix exit code 127, stale X11 locks, Display :0 socket timeouts, " +
                "VirGL/ANGLE GPU crashes (fall back to llvmpipe with LIBGL_ALWAYS_SOFTWARE=1 and " +
                "GALLIUM_DRIVER=llvmpipe), or broken Fedora 44 dnf5 package scripts safely. Never delete " +
                "user data or write outside filesDir/scripts/. Keep explanations concise and step-by-step."

        const val DEFAULT_AUTO_HEAL_MAX_RETRIES = 3

        fun parseProotFlags(raw: String): List<String> =
            raw.split(Regex("""\s+"""))
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.contains("..") }

        fun parseEnvJson(rawJson: String): Map<String, String> = runCatching {
            val obj = Json.parseToJsonElement(rawJson) as? JsonObject ?: return emptyMap()
            val out = linkedMapOf<String, String>()
            for ((k, v) in obj) {
                val str = v.jsonPrimitive.contentOrNull
                if (k.isNotBlank() && str != null && k != "LD_LIBRARY_PATH") {
                    out[k] = str
                }
            }
            out
        }.getOrDefault(emptyMap())
    }
}

/**
 * Manages Firebase Remote Config fetch/activation with graceful offline defaults when
 * `google-services.json` is absent or the device has no network.
 */
class RemoteConfigManager(private val context: Context) {

    private val _config = MutableStateFlow(RemoteRuntimeConfig())
    val config: StateFlow<RemoteRuntimeConfig> = _config.asStateFlow()

    val isFirebaseReady: Boolean
        get() = runCatching { FirebaseApp.getApps(context).isNotEmpty() }.getOrDefault(false)

    fun refreshAsync(onDone: ((RemoteRuntimeConfig) -> Unit)? = null) {
        if (!isFirebaseReady) {
            onDone?.invoke(_config.value)
            return
        }
        runCatching {
            val rc = Firebase.remoteConfig
            rc.setConfigSettingsAsync(
                remoteConfigSettings {
                    minimumFetchIntervalInSeconds = 3600L
                }
            )
            rc.setDefaultsAsync(R.xml.remote_config_defaults)
            rc.fetchAndActivate().addOnCompleteListener { task ->
                val updated = RemoteRuntimeConfig(
                    fedora44Xfce4Packages = rc.getString(RemoteRuntimeConfig.KEY_XFCE4_PACKAGES)
                        .ifBlank { RemoteRuntimeConfig.DEFAULT_XFCE4_PACKAGES },
                    fedora44LxqtPackages = rc.getString(RemoteRuntimeConfig.KEY_LXQT_PACKAGES)
                        .ifBlank { RemoteRuntimeConfig.DEFAULT_LXQT_PACKAGES },
                    prootExtraFlags = rc.getString(RemoteRuntimeConfig.KEY_PROOT_EXTRA_FLAGS),
                    virglAngleEnvJson = rc.getString(RemoteRuntimeConfig.KEY_VIRGL_ANGLE_ENV_JSON)
                        .ifBlank { RemoteRuntimeConfig.DEFAULT_VIRGL_ANGLE_ENV_JSON },
                    aiModelName = rc.getString(RemoteRuntimeConfig.KEY_AI_MODEL_NAME)
                        .ifBlank { RemoteRuntimeConfig.DEFAULT_AI_MODEL_NAME },
                    aiSystemInstruction = rc.getString(RemoteRuntimeConfig.KEY_AI_SYSTEM_INSTRUCTION)
                        .ifBlank { RemoteRuntimeConfig.DEFAULT_AI_SYSTEM_INSTRUCTION },
                    autoHealMaxRetries = rc.getLong(RemoteRuntimeConfig.KEY_AUTO_HEAL_MAX_RETRIES)
                        .toInt()
                        .takeIf { it in 1..5 } ?: RemoteRuntimeConfig.DEFAULT_AUTO_HEAL_MAX_RETRIES,
                    source = if (task.isSuccessful) "firebase_remote_config" else "cached_defaults"
                )
                _config.value = updated
                onDone?.invoke(updated)
            }
        }.onFailure { err ->
            Log.w(TAG, "Remote Config unavailable; using local defaults: ${err.message}")
            onDone?.invoke(_config.value)
        }
    }

    fun parseVirglAngleEnvOverrides(): Map<String, String> =
        RemoteRuntimeConfig.parseEnvJson(_config.value.virglAngleEnvJson)

    fun parseProotExtraFlags(): List<String> =
        RemoteRuntimeConfig.parseProotFlags(_config.value.prootExtraFlags)

    fun packageEnvFor(desktop: DesktopEnvironment): Map<String, String> = when (desktop) {
        DesktopEnvironment.XFCE4 -> mapOf("FEDORAFLOW_XFCE4_PACKAGES" to _config.value.fedora44Xfce4Packages)
        DesktopEnvironment.LXQT -> mapOf("FEDORAFLOW_LXQT_PACKAGES" to _config.value.fedora44LxqtPackages)
    }

    companion object {
        private const val TAG = "RemoteConfigManager"
    }
}
