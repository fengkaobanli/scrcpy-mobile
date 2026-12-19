package com.fengkaobanli.scrcpycam.hook

import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodReplacement
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage

/**
 * LSPosed / Xposed entry point registered in `assets/xposed_init`.
 */
class VirtualCamHookEntry : IXposedHookLoadPackage {

    companion object {
        private const val SELF_PACKAGE = "com.fengkaobanli.scrcpycam"
        private val SKIPPED_SYSTEM_PACKAGES = setOf(
            "android",
            "com.android.systemui",
            "com.android.providers.settings",
        )
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        val pkg = lpparam.packageName ?: return

        if (pkg == SELF_PACKAGE) {
            HookLogger.safeHook("SelfCheck") {
                XposedHelpers.findAndHookMethod(
                    ModuleStatus::class.java.name,
                    lpparam.classLoader,
                    "isModuleActive",
                    XC_MethodReplacement.returnConstant(true),
                )
                HookLogger.info("Activated self-check inside $SELF_PACKAGE")
            }
            return
        }

        if (pkg in SKIPPED_SYSTEM_PACKAGES) {
            return
        }

        HookLogger.info("Installing virtual camera hooks into $pkg")
        Camera1Hook.install(lpparam.classLoader)
        Camera2Hook.install(lpparam.classLoader)
    }
}
