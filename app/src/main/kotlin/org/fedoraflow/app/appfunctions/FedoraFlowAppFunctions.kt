package org.fedoraflow.app.appfunctions

import android.content.Context
import android.os.Build
import org.fedoraflow.app.controller.ActionResult
import org.fedoraflow.app.controller.FedoraFlowActionController
import org.fedoraflow.app.controller.WorkspaceStatusSnapshot

/**
 * Compile-time-safe placeholder matching Android 16+ `AppFunctions` (`@AppFunction`) semantics.
 *
 * When upgrading Kotlin to match a stable `androidx.appfunctions:appfunctions-compiler` KSP release,
 * replace this annotation with `androidx.appfunctions.AppFunction` and bind the generated metadata
 * service in `AndroidManifest.xml`.
 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
annotation class FedoraFlowAppFunction(
    val name: String,
    val description: String
)

data class AppFunctionsCapability(
    val apiSupported: Boolean,
    val platformManagerPresent: Boolean,
    val exposedActions: List<String>
)

/**
 * API-level-guarded background action wrapper ready to expose FedoraFlow's headless controls
 * (`launchDesktop`, `shutdownDesktop`, `restartX11`, `retryGpu`, `getStatus`) to Android 16+
 * system assistants via [FedoraFlowActionController].
 */
class FedoraFlowAppFunctions(
    private val controller: FedoraFlowActionController
) {
    @FedoraFlowAppFunction(
        name = "launchDesktop",
        description = "Launch the Fedora ARM64 desktop session with an optional preset (xfce4 or lxqt) and renderer (virgl_vulkan or llvmpipe)."
    )
    suspend fun launchDesktop(preset: String? = null, rendererMode: String? = null): ActionResult =
        controller.launchDesktop(preset = preset, rendererMode = rendererMode)

    @FedoraFlowAppFunction(
        name = "shutdownDesktop",
        description = "Cleanly shut down PRoot Fedora, hardware bridges, and the embedded X11 host."
    )
    suspend fun shutdownDesktop(forceKill: Boolean = false): ActionResult =
        controller.shutdownDesktop(forceKill = forceKill)

    @FedoraFlowAppFunction(
        name = "restartX11",
        description = "Clear stale Display :0 locks/sockets and restart the embedded X11HostService."
    )
    fun restartX11(cleanLocks: Boolean = true): ActionResult =
        controller.restartX11(cleanLocks = cleanLocks)

    @FedoraFlowAppFunction(
        name = "retryGpu",
        description = "Reset GPU watchdog state and retry hardware acceleration or software fallback."
    )
    suspend fun retryGpu(): ActionResult =
        controller.retryGpu()

    @FedoraFlowAppFunction(
        name = "getStatus",
        description = "Return live X11 socket, PRoot PID, RAM pressure, desktop preset, and renderer status."
    )
    fun getStatus(): WorkspaceStatusSnapshot =
        controller.getStatus()

    companion object {
        val EXPOSED_ACTIONS: List<String> = listOf(
            "launchDesktop",
            "shutdownDesktop",
            "restartX11",
            "retryGpu",
            "getStatus"
        )

        fun checkCapability(context: Context): AppFunctionsCapability {
            val apiSupported = Build.VERSION.SDK_INT >= 36
            val managerPresent = if (apiSupported) {
                runCatching {
                    Class.forName("android.app.appfunctions.AppFunctionManager")
                    context.getSystemService("app_function") != null
                }.getOrDefault(false)
            } else {
                false
            }
            return AppFunctionsCapability(
                apiSupported = apiSupported,
                platformManagerPresent = managerPresent,
                exposedActions = EXPOSED_ACTIONS
            )
        }
    }
}
