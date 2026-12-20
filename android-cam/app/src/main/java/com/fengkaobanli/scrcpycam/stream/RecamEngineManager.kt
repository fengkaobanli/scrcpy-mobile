package com.fengkaobanli.scrcpycam.stream

import android.content.Context
import android.os.Build
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Manages the Root-level system cameraserver ReCam engine lifecycle:
 * - Extracts bundled arm64-v8a `recam` & `librecam.so` from APK assets into `/data/local/tmp/scrcpy_recam/`.
 * - Runs `recam inject`, `recam feed --no-test-pattern`, `recam filter`, `recam clear`, `recam stop`, `recam status`.
 * - Tracks and cleans up the feeder process cleanly so no orphan processes remain.
 */
object RecamEngineManager {
    private const val TAG = "ScrcpyCam-ReCam"
    private const val ASSET_DIR = "recam/arm64-v8a"
    private const val REMOTE_DIR = "/data/local/tmp/scrcpy_recam"
    private const val REMOTE_BIN = "$REMOTE_DIR/recam"
    private const val REMOTE_LIB = "$REMOTE_DIR/librecam.so"
    private const val REMOTE_FEED_LOG = "$REMOTE_DIR/feed.log"
    private const val REMOTE_FEED_PID = "$REMOTE_DIR/feed.pid"
    private const val REMOTE_FEED_PORT = "$REMOTE_DIR/feed.port"
    private const val REMOTE_HAPTIC_CONTROL = "$REMOTE_DIR/haptic_sync"
    private const val REMOTE_VERSION_FILE = "$REMOTE_DIR/.bundle_sha256"

    private val lifecycleLock = Any()

    data class CmdResult(val exitCode: Int, val stdout: String, val stderr: String)

    fun isArm64Device(): Boolean = Build.SUPPORTED_ABIS.any { it == "arm64-v8a" }

    fun checkRootAvailable(): Boolean {
        val r = runSu("id", timeoutMs = 4000L)
        return r.exitCode == 0 && r.stdout.contains("uid=0")
    }

    /**
     * Ensures bundled `recam` and `librecam.so` are staged at [REMOTE_DIR] with 0755 permissions.
     */
    fun ensureDeployed(context: Context): Pair<Boolean, String?> {
        if (!isArm64Device()) {
            return false to "当前设备不支持 arm64-v8a，无法运行系统级 ReCam 引擎"
        }
        return try {
            val privateDir = File(context.filesDir, "recam")
            if (!privateDir.exists()) privateDir.mkdirs()

            val localBin = File(privateDir, "recam")
            val localLib = File(privateDir, "librecam.so")

            val binHash = extractAsset(context, "$ASSET_DIR/recam", localBin)
            val libHash = extractAsset(context, "$ASSET_DIR/librecam.so", localLib)
            val bundleStamp = "$binHash:$libHash"

            val existing = runSu(
                "cat '$REMOTE_VERSION_FILE' 2>/dev/null; [ -x '$REMOTE_BIN' ] && [ -f '$REMOTE_LIB' ] && echo OK",
                timeoutMs = 4000L,
            )
            if (existing.exitCode == 0 &&
                existing.stdout.contains(bundleStamp) &&
                existing.stdout.contains("OK")
            ) {
                return true to null
            }

            // Stop any running feeder before overwriting the executable to avoid ETXTBSY.
            killExistingFeederLocked()

            val installCmd = buildString {
                append("mkdir -p '$REMOTE_DIR' && ")
                append("cp '${localBin.absolutePath}' '$REMOTE_BIN.tmp' && ")
                append("cp '${localLib.absolutePath}' '$REMOTE_LIB.tmp' && ")
                append("chmod 755 '$REMOTE_BIN.tmp' '$REMOTE_LIB.tmp' && ")
                append("mv -f '$REMOTE_BIN.tmp' '$REMOTE_BIN' && ")
                append("mv -f '$REMOTE_LIB.tmp' '$REMOTE_LIB' && ")
                append("printf '%s\\n' '$bundleStamp' > '$REMOTE_VERSION_FILE'")
            }
            val res = runSu(installCmd, timeoutMs = 8000L)
            if (res.exitCode != 0) {
                Log.e(TAG, "Deploy failed rc=${res.exitCode} err=${res.stderr}")
                false to "释放 ReCam 系统引擎文件失败：${res.stderr.ifBlank { res.stdout }.take(120)}"
            } else {
                Log.i(TAG, "Deployed ReCam binaries to $REMOTE_DIR (stamp=${bundleStamp.take(16)})")
                true to null
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Deploy exception: ${t.message}", t)
            false to "部署 ReCam 文件异常：${t.message}"
        }
    }

    /**
     * Injects ReCam into `cameraserver` and launches `recam feed --no-test-pattern --scam-port <listenPort>`
     * in its own detached root session (`setsid`) so OEM background freezing/killing never breaks streaming.
     */
    fun startEngine(
        context: Context,
        listenPort: Int,
        initialFilter: LensFilterMode,
        initialEnabled: Boolean = true,
        initialRotationDegrees: Int = VirtualCamConfig.ROTATION_AUTO,
        initialMirrorHorizontal: Boolean = false,
        initialHapticSyncEnabled: Boolean = true,
        forceRestart: Boolean = false,
    ): RecamRuntimeStatus {
        synchronized(lifecycleLock) {
            if (!checkRootAvailable()) {
                return RecamRuntimeStatus(
                    rootAvailable = false,
                    errorMessage = "未检测到 Root 权限，请授权本应用 Root 或切换为 LSPosed 模式",
                )
            }

            val (deployed, deployErr) = ensureDeployed(context)
            if (!deployed) {
                return RecamRuntimeStatus(
                    rootAvailable = true,
                    errorMessage = deployErr ?: "无法部署 ReCam 引擎文件",
                )
            }

            if (!forceRestart) {
                val existingStatus = queryStatusInternal(rootKnown = true)
                val existingPort = readRunningPortLocked()
                if (existingStatus.active &&
                    existingStatus.hooksInstalled > 0 &&
                    existingStatus.feederRunning &&
                    existingPort == listenPort
                ) {
                    applyLensFilter(initialFilter)
                    setSubstituteEnabled(initialEnabled)
                    applyTransform(initialRotationDegrees, initialMirrorHorizontal)
                    setHapticSyncEnabled(initialHapticSyncEnabled)
                    val synced = queryStatusInternal(rootKnown = true)
                    Log.i(
                        TAG,
                        "Attached to existing ReCam daemon on port $listenPort " +
                            "(hooks=${synced.hooksInstalled}, filter=${synced.lensFilter.wireValue})",
                    )
                    return synced
                }
            }

            // Clean any stale feeder before re-injecting / starting a fresh feeder.
            killExistingFeederLocked()

            val injectRes = runSu("'$REMOTE_BIN' inject", timeoutMs = 12_000L)
            if (injectRes.exitCode != 0) {
                Log.e(TAG, "recam inject failed rc=${injectRes.exitCode} out=${injectRes.stdout} err=${injectRes.stderr}")
                val status = queryStatusInternal(rootKnown = true)
                if (!status.active || status.hooksInstalled <= 0) {
                    return status.copy(
                        errorMessage = "ReCam 注入 cameraserver 失败：${(injectRes.stderr + " " + injectRes.stdout).trim().take(160)}",
                    )
                }
            }

            // Apply initial lens filter, master switch, rotation/mirror, and haptic sync control.
            runSu("'$REMOTE_BIN' filter ${initialFilter.wireValue}", timeoutMs = 4000L)
            runSu("'$REMOTE_BIN' enable ${if (initialEnabled) 1 else 0}", timeoutMs = 4000L)
            applyTransform(initialRotationDegrees, initialMirrorHorizontal)
            setHapticSyncEnabled(initialHapticSyncEnabled)

            // Launch feeder in silent passthrough mode (--no-test-pattern) listening directly on SCAM port.
            val started = startFeederProcessLocked(listenPort, initialFilter, initialHapticSyncEnabled)
            if (!started) {
                val logTail = runSu("tail -n 10 '$REMOTE_FEED_LOG' 2>/dev/null", timeoutMs = 3000L).stdout.trim()
                return queryStatusInternal(rootKnown = true).copy(
                    errorMessage = "ReCam Feeder 启动失败${if (logTail.isNotEmpty()) "：$logTail" else ""}",
                )
            }

            val status = queryStatusInternal(rootKnown = true)
            Log.i(
                TAG,
                "ReCam started: active=${status.active} hooks=${status.hooksInstalled} " +
                    "feeder=${status.feederRunning} port=$listenPort filter=${status.lensFilter.wireValue} " +
                    "enabled=${status.substituteEnabled}",
            )
            return status
        }
    }

    /**
     * Hot-switches the active lens filter (`all` / `front` / `back`) without restarting `cameraserver`.
     */
    fun applyLensFilter(mode: LensFilterMode): Boolean {
        val r = runSu("'$REMOTE_BIN' filter ${mode.wireValue}", timeoutMs = 3000L)
        if (r.exitCode == 0) {
            Log.i(TAG, "Hot-switched ReCam lens filter -> ${mode.wireValue}")
            return true
        }
        Log.w(TAG, "recam filter ${mode.wireValue} failed rc=${r.exitCode} err=${r.stderr}")
        return false
    }

    /**
     * Hot-toggles virtual camera substitution (`1` = enabled, `0` = immediate physical camera passthrough).
     */
    fun setSubstituteEnabled(enabled: Boolean): Boolean {
        val flag = if (enabled) 1 else 0
        val r = runSu("'$REMOTE_BIN' enable $flag", timeoutMs = 3000L)
        if (r.exitCode == 0) {
            Log.i(TAG, "Hot-switched ReCam substituteEnabled -> $enabled")
            return true
        }
        Log.w(TAG, "recam enable $flag failed rc=${r.exitCode} err=${r.stderr}")
        return false
    }

    /**
     * Hot-updates extra rotation override (-1=auto, 0/90/180/270) and horizontal mirror (0/1).
     */
    fun applyTransform(rotationOverrideDegrees: Int, mirrorHorizontal: Boolean): Boolean {
        val rotArg = if (rotationOverrideDegrees == VirtualCamConfig.ROTATION_AUTO) {
            "-1"
        } else {
            YuvConverter.normalizeRotationDegrees(rotationOverrideDegrees).toString()
        }
        val mirrorArg = if (mirrorHorizontal) "1" else "0"
        val r = runSu("'$REMOTE_BIN' transform $rotArg $mirrorArg", timeoutMs = 3000L)
        if (r.exitCode == 0) {
            Log.i(TAG, "Hot-switched ReCam transform -> rot=$rotArg mirror=$mirrorArg")
            return true
        }
        Log.w(TAG, "recam transform $rotArg $mirrorArg failed rc=${r.exitCode} err=${r.stderr}")
        return false
    }

    /**
     * Hot-toggles SCMC real-time haptic sync to iPhone without restarting `recam feed` or camera hooks.
     */
    fun setHapticSyncEnabled(enabled: Boolean): Boolean {
        val flag = if (enabled) 1 else 0
        val cmd = "if [ -x '$REMOTE_BIN' ]; then '$REMOTE_BIN' haptic $flag; " +
            "else mkdir -p '$REMOTE_DIR' && printf '%s\\n' '$flag' > '$REMOTE_HAPTIC_CONTROL'; fi"
        val r = runSu(cmd, timeoutMs = 3000L)
        if (r.exitCode == 0) {
            Log.i(TAG, "Hot-switched ReCam hapticSyncEnabled -> $enabled")
            return true
        }
        Log.w(TAG, "recam haptic $flag failed rc=${r.exitCode} err=${r.stderr}")
        return false
    }

    /**
     * Immediately clears all published frames in the ring so the physical camera resumes with 0ms delay.
     */
    fun clearFramesImmediately(): Boolean {
        val r = runSu("'$REMOTE_BIN' clear", timeoutMs = 3000L)
        return r.exitCode == 0
    }

    /**
     * Stops the feeder cleanly and executes `recam stop` to restore `cameraserver` hooks to 0.
     */
    fun stopEngine(): RecamRuntimeStatus {
        synchronized(lifecycleLock) {
            killExistingFeederLocked()
            val stopRes = runSu("'$REMOTE_BIN' stop 2>&1 || true", timeoutMs = 10_000L)
            Log.i(TAG, "recam stop rc=${stopRes.exitCode} out=${stopRes.stdout.trim()}")
            return queryStatusInternal(rootKnown = null)
        }
    }

    fun queryStatus(): RecamRuntimeStatus = queryStatusInternal(rootKnown = null)

    private fun readRunningPortLocked(): Int? {
        val r = runSu("cat '$REMOTE_FEED_PORT' 2>/dev/null", timeoutMs = 2000L)
        return if (r.exitCode == 0) r.stdout.trim().toIntOrNull() else null
    }

    private fun startFeederProcessLocked(
        listenPort: Int,
        initialFilter: LensFilterMode,
        initialHapticSyncEnabled: Boolean,
    ): Boolean {
        val hapticFlag = if (initialHapticSyncEnabled) 1 else 0
        val launchCmd = buildString {
            append("rm -f '$REMOTE_FEED_LOG' '$REMOTE_FEED_PID' && ")
            append("printf '%s\\n' '$listenPort' > '$REMOTE_FEED_PORT' && ")
            append("printf '%s\\n' '$hapticFlag' > '$REMOTE_HAPTIC_CONTROL' && ")
            append("setsid '$REMOTE_BIN' feed --no-test-pattern --scam-port $listenPort ")
            append("--filter ${initialFilter.wireValue} --idle-timeout-ms 2800 ")
            append("--haptic-sync $hapticFlag --haptic-control-file '$REMOTE_HAPTIC_CONTROL' ")
            append(">'$REMOTE_FEED_LOG' 2>&1 </dev/null & ")
            append("echo \$! > '$REMOTE_FEED_PID'")
        }
        val spawnRes = runSu(launchCmd, timeoutMs = 5000L)
        if (spawnRes.exitCode != 0) {
            Log.e(TAG, "Failed to spawn detached feeder: rc=${spawnRes.exitCode} err=${spawnRes.stderr}")
            return false
        }

        // Wait up to 3.5 seconds for RECAM_FEED_READY or feeder.running == true
        val deadline = System.currentTimeMillis() + 3500L
        while (System.currentTimeMillis() < deadline) {
            val check = runSu("cat '$REMOTE_FEED_LOG' 2>/dev/null", timeoutMs = 2000L)
            if (check.stdout.contains("RECAM_FEED_READY")) {
                return true
            }
            if (check.stdout.contains("could not listen") || check.stdout.contains("failed")) {
                Log.w(TAG, "Feeder reported startup error: ${check.stdout.trim()}")
                return false
            }
            try {
                Thread.sleep(120L)
            } catch (_: InterruptedException) {
                break
            }
        }
        return queryStatusInternal(rootKnown = true).feederRunning
    }

    private fun killExistingFeederLocked() {
        // Kill recorded PID first, then any stray feeder matching `[r]ecam feed` (brackets avoid self-match).
        val killCmd = buildString {
            append("if [ -f '$REMOTE_FEED_PID' ]; then ")
            append("  PID=\$(cat '$REMOTE_FEED_PID' 2>/dev/null); ")
            append("  [ -n \"\$PID\" ] && kill -TERM \"\$PID\" 2>/dev/null || true; ")
            append("fi; ")
            append("pkill -TERM -f '$REMOTE_DIR/[r]ecam feed' 2>/dev/null || true; ")
            append("sleep 0.15; ")
            append("if [ -f '$REMOTE_FEED_PID' ]; then ")
            append("  PID=\$(cat '$REMOTE_FEED_PID' 2>/dev/null); ")
            append("  [ -n \"\$PID\" ] && kill -KILL \"\$PID\" 2>/dev/null || true; ")
            append("fi; ")
            append("pkill -KILL -f '$REMOTE_DIR/[r]ecam feed' 2>/dev/null || true; ")
            append("rm -f '$REMOTE_FEED_PID' '$REMOTE_FEED_PORT'")
        }
        runSu(killCmd, timeoutMs = 4000L)
    }

    private fun queryStatusInternal(rootKnown: Boolean?): RecamRuntimeStatus {
        if (rootKnown == false) {
            return RecamRuntimeStatus(rootAvailable = false)
        }
        // Combine root check and status query into a single `su` invocation to halve process forks.
        val cmd = "if [ -x '$REMOTE_BIN' ]; then '$REMOTE_BIN' status; else echo '__RECAM_ROOT_NO_BIN__'; fi"
        val res = runSu(cmd, timeoutMs = 4000L)
        if (res.stdout.contains("__RECAM_ROOT_NO_BIN__")) {
            return RecamRuntimeStatus(rootAvailable = true)
        }
        if (res.exitCode == 0 && res.stdout.contains('{')) {
            return parseStatusJson(res.stdout, rootAvailable = true)
        }
        val hasRoot = rootKnown ?: checkRootAvailable()
        return RecamRuntimeStatus(rootAvailable = hasRoot)
    }

    internal fun parseStatusJson(jsonText: String, rootAvailable: Boolean = true): RecamRuntimeStatus {
        return try {
            val start = jsonText.indexOf('{')
            val end = jsonText.lastIndexOf('}')
            if (start < 0 || end <= start) {
                return RecamRuntimeStatus(rootAvailable = rootAvailable)
            }
            val rootBody = jsonText.substring(start, end + 1)
            val payloadBody = extractJsonObjectBlock(rootBody, "payload")
            val feederBody = extractJsonObjectBlock(rootBody, "feeder")
            val hapticBody = extractJsonObjectBlock(rootBody, "haptic_sync")
            val ringBody = extractJsonObjectBlock(rootBody, "ring")
            val streamBody = ringBody?.let { extractJsonObjectBlock(it, "stream") }
            val ip = streamBody?.let { extractJsonString(it, "client_ip") }?.takeIf { it.isNotBlank() }

            RecamRuntimeStatus(
                rootAvailable = extractJsonBoolean(rootBody, "root") ?: rootAvailable,
                injected = payloadBody?.let { extractJsonBoolean(it, "injected") } ?: false,
                active = payloadBody?.let { extractJsonBoolean(it, "active") } ?: false,
                hooksInstalled = payloadBody?.let { extractJsonLong(it, "hooks_installed")?.toInt() } ?: 0,
                feederRunning = feederBody?.let { extractJsonBoolean(it, "running") } ?: false,
                lensFilter = LensFilterMode.fromWireValue(
                    ringBody?.let { extractJsonString(it, "lens_filter") } ?: "all",
                ),
                substituteEnabled = ringBody?.let { extractJsonBoolean(it, "substitute_enabled") } ?: true,
                hapticSyncEnabled = hapticBody?.let { extractJsonBoolean(it, "enabled") } ?: true,
                publishedFrames = ringBody?.let { extractJsonLong(it, "published") } ?: 0L,
                consumedFrames = ringBody?.let { extractJsonLong(it, "consumed") } ?: 0L,
                filteredOutFrames = ringBody?.let { extractJsonLong(it, "filtered_out_frames") } ?: 0L,
                streamConnected = streamBody?.let { extractJsonBoolean(it, "connected") } ?: false,
                streamActive = streamBody?.let { extractJsonBoolean(it, "active") } ?: false,
                streamCodec = streamBody?.let { extractJsonString(it, "codec") } ?: "NONE",
                streamWidth = streamBody?.let { extractJsonLong(it, "width")?.toInt() } ?: 0,
                streamHeight = streamBody?.let { extractJsonLong(it, "height")?.toInt() } ?: 0,
                streamFps = streamBody?.let { extractJsonDouble(it, "fps")?.toFloat() } ?: 0f,
                streamBitrateKbps = streamBody?.let { extractJsonLong(it, "bitrate_kbps")?.toInt() } ?: 0,
                clientIp = ip,
                jpegFallbackWarning = streamBody?.let { extractJsonBoolean(it, "jpeg_warning") } ?: false,
                errorMessage = null,
            )
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to parse recam status JSON: ${t.message}")
            RecamRuntimeStatus(rootAvailable = rootAvailable)
        }
    }

    private fun extractJsonObjectBlock(json: String, key: String): String? {
        val pattern = Regex("\"${Regex.escape(key)}\"\\s*:\\s*\\{")
        val match = pattern.find(json) ?: return null
        val openIdx = match.range.last
        var depth = 0
        var inString = false
        var escaped = false
        for (i in openIdx until json.length) {
            val c = json[i]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (c == '\\') {
                    escaped = true
                } else if (c == '"') {
                    inString = false
                }
                continue
            }
            when (c) {
                '"' -> inString = true
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return json.substring(openIdx, i + 1)
                }
            }
        }
        return null
    }

    private fun extractJsonBoolean(json: String, key: String): Boolean? {
        val m = Regex("\"${Regex.escape(key)}\"\\s*:\\s*(true|false)").find(json) ?: return null
        return m.groupValues[1] == "true"
    }

    private fun extractJsonLong(json: String, key: String): Long? {
        val m = Regex("\"${Regex.escape(key)}\"\\s*:\\s*(-?\\d+)").find(json) ?: return null
        return m.groupValues[1].toLongOrNull()
    }

    private fun extractJsonDouble(json: String, key: String): Double? {
        val m = Regex("\"${Regex.escape(key)}\"\\s*:\\s*(-?\\d+(?:\\.\\d+)?)").find(json) ?: return null
        return m.groupValues[1].toDoubleOrNull()
    }

    private fun extractJsonString(json: String, key: String): String? {
        val m = Regex("\"${Regex.escape(key)}\"\\s*:\\s*\"([^\"]*)\"").find(json) ?: return null
        return m.groupValues[1]
    }

    private fun extractAsset(context: Context, assetPath: String, target: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val tmp = File(target.parentFile, "${target.name}.tmp")
        context.assets.open(assetPath).use { input ->
            FileOutputStream(tmp).use { output ->
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    output.write(buf, 0, n)
                    digest.update(buf, 0, n)
                }
                output.flush()
            }
        }
        if (target.exists()) target.delete()
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
        target.setExecutable(true, false)
        target.setReadable(true, false)
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun runSu(command: String, timeoutMs: Long): CmdResult {
        return try {
            val proc = ProcessBuilder("su", "-c", command).start()
            val outBuf = StringBuilder()
            val errBuf = StringBuilder()
            val outThread = Thread {
                try {
                    proc.inputStream.bufferedReader().use { outBuf.append(it.readText()) }
                } catch (_: Throwable) {
                }
            }.apply { isDaemon = true; start() }
            val errThread = Thread {
                try {
                    proc.errorStream.bufferedReader().use { errBuf.append(it.readText()) }
                } catch (_: Throwable) {
                }
            }.apply { isDaemon = true; start() }

            val finished = proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                proc.destroyForcibly()
                return CmdResult(-1, outBuf.toString(), "Command timed out after ${timeoutMs}ms")
            }
            outThread.join(500L)
            errThread.join(500L)
            CmdResult(proc.exitValue(), outBuf.toString(), errBuf.toString())
        } catch (t: Throwable) {
            CmdResult(-1, "", t.message ?: "su execution failed")
        }
    }
}
