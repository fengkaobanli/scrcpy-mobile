package com.fengkaobanli.scrcpycam.hook

import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodReplacement
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.util.concurrent.atomic.AtomicBoolean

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
            "com.google.android.webview",
            "com.android.webview",
        )

        private val selfCheckInstalled = AtomicBoolean(false)
        private val hooksInstalled = AtomicBoolean(false)
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        val pkg = lpparam.packageName ?: return

        if (pkg == SELF_PACKAGE) {
            if (!selfCheckInstalled.compareAndSet(false, true)) return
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

        // Camera1 / Camera2 / ImageReader live in the process-wide BootClassLoader.
        // Apps like Alipay or WeChat trigger handleLoadPackage multiple times inside the same
        // process (e.g. when loading WebView or dynamic APKs); installing hooks twice would
        // double-invoke createCaptureSession callbacks and destroy the first hijacked session.
        if (!hooksInstalled.compareAndSet(false, true)) {
            return
        }

        HookLogger.info("Installing virtual camera hooks into $pkg (process=${lpparam.processName})")
        Camera1Hook.install(lpparam.classLoader)
        Camera2Hook.install(lpparam.classLoader)
    }
}
