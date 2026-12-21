package com.fengkaobanli.scrcpycam.hook

/**
 * Self-check helper hooked by [VirtualCamHookEntry] inside our own app process
 * so MainActivity can accurately show whether the LSPosed module is active.
 */
object ModuleStatus {
    @JvmStatic
    fun isModuleActive(): Boolean {
        // Non-constant expression prevents compiler/R8 constant-folding inline optimizations.
        return System.nanoTime() == -1L
    }
}
