package com.lumapro.camera.camera

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

data class RootHalStatus(
    val rootGranted: Boolean = false,
    val suManager: String = "غير مفحوص",
    val bootModuleActive: Boolean = false,
    val whitelistedInHal: Boolean = false,
    val dreDisabled: Boolean = false,
    val lastActionLog: String = "اضغط فحص الروت لطلب الصلاحية من Magisk / KernelSU",
)

/**
 * 100% Honest Magisk / KernelSU Root Bridge for POCO X7 Pro (rodin · Dimensity 8400-Ultra · Infinity X 4.3).
 *
 * Unlike fake "root boost" buttons, this bridge ONLY does real, verifiable actions and reports exact readback:
 * 1. Requests & verifies genuine `su` access (Magisk / KernelSU / APatch).
 * 2. Verifies whether our boot-time Magisk/KernelSU module (`LumaPro-Rodin-HAL-Unlocker.zip`) ran in
 *    `post-fs-data.sh` BEFORE `cameraserver` & `vendor.camera-provider` started (the ONLY time Android HAL
 *    reads package whitelists and MediaTek vendor props!).
 * 3. During active RAW DirectLog / 4K recording, raises CPU & I/O priority (`renice -n -12` + `ionice`)
 *    on `com.lumapro.camera`, `cameraserver`, and `camerahalserver` to prevent frame drops under 750MB/s RAW I/O.
 * 4. Exports a full live Vendor HAL & MediaTek camera property report to Downloads so we can inspect exact
 *    vendor keys on the user's ROM without guessing.
 */
object RodinRootHalBridge {

    private fun runSu(command: String, timeoutSec: Long = 5): Pair<Int, String> {
        return try {
            val proc = ProcessBuilder("su", "-c", command)
                .redirectErrorStream(true)
                .start()
            val out = StringBuilder()
            BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
                var line = reader.readLine()
                while (line != null) {
                    out.append(line).append('\n')
                    line = reader.readLine()
                }
            }
            val finished = proc.waitFor(timeoutSec, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                return -1 to "timeout"
            }
            proc.exitValue() to out.toString().trim()
        } catch (e: Throwable) {
            -1 to (e.message ?: "su not available")
        }
    }

    private fun runShell(command: String, timeoutSec: Long = 4): String {
        return try {
            val proc = ProcessBuilder("sh", "-c", command).redirectErrorStream(true).start()
            val text = proc.inputStream.bufferedReader().readText().trim()
            proc.waitFor(timeoutSec, TimeUnit.SECONDS)
            text
        } catch (_: Throwable) {
            ""
        }
    }

    fun inspectRootAndHalStatus(): RootHalStatus {
        val (idCode, idOut) = runSu("id")
        val granted = idCode == 0 && idOut.contains("uid=0")

        val suVer = if (granted) {
            val (_, v) = runSu("su -v 2>/dev/null || ksud -V 2>/dev/null || echo 'Root uid=0'")
            v.lines().firstOrNull()?.take(48).orEmpty().ifBlank { "Root uid=0" }
        } else {
            "بدون صلاحية روت"
        }

        val moduleFlag = runShell("getprop persist.lumapro.hal_unlock")
        val auxList = runShell("getprop vendor.camera.aux.packagelist") + " " +
            runShell("getprop persist.vendor.camera.privapp.list") + " " +
            runShell("getprop ro.miui.camera.aux.packagelist")
        val dreVal = runShell("getprop vendor.camera.mdp.dre.enable")

        val bootActive = moduleFlag == "1"
        val whitelisted = auxList.contains("com.lumapro.camera")
        val dreOff = dreVal == "0"

        val summary = buildString {
            if (!granted) {
                append("لم يتم منح الروت بعد — امنح الصلاحية من Magisk أو KernelSU.")
            } else if (bootActive && whitelisted) {
                append("الروت مفعّل ($suVer) + وحدة HAL Boot مفعّلة بالكامل ✓")
            } else {
                append("الروت مفعّل ($suVer). فلّش وحدة LumaPro-Rodin-HAL-Unlocker.zip في Magisk/KernelSU لتفعيل تجاوز الـ HAL عند الإقلاع.")
            }
        }

        return RootHalStatus(
            rootGranted = granted,
            suManager = suVer,
            bootModuleActive = bootActive,
            whitelistedInHal = whitelisted,
            dreDisabled = dreOff,
            lastActionLog = summary,
        )
    }

    /**
     * Real runtime optimization during 4K / RAW DirectLog recording:
     * Boosts scheduling & realtime I/O priority of camera pipeline processes and returns real verified count.
     */
    fun applyRecordingPriorityBoost(): String {
        val cmd = """
            COUNT=0
            for p in com.lumapro.camera cameraserver camerahalserver android.hardware.camera.provider; do
              for pid in $(pidof "${'$'}p" 2>/dev/null); do
                renice -n -12 -p "${'$'}pid" 2>/dev/null && COUNT=$((COUNT+1))
                ionice -c 1 -n 0 -p "${'$'}pid" 2>/dev/null
              done
            done
            echo "BOOSTED=${'$'}COUNT"
        """.trimIndent()
        val (code, out) = runSu(cmd, timeoutSec = 4)
        return if (code == 0 && out.contains("BOOSTED=")) {
            val n = out.substringAfter("BOOSTED=").trim().toIntOrNull() ?: 0
            "أولوية الروت الحقيقية: تم رفع أولوية $n عمليات كاميرا (renice -12 / RT-IO) ✓"
        } else {
            "تعذر رفع الأولوية: $out"
        }
    }

    /**
     * Builds the complete Phase 1 diagnostic report combining:
     * 1. Live Camera2 runtime HAL probe (RAW10/RAW_SENSOR/MaxRes sizes, Reprocessing pairs,
     *    CameraExtensionCharacteristics, ALL non-android.* vendor tags, and Vulkan hardware compute level).
     * 2. Kernel/getprop/vendor camera process dump (with root if granted, non-root fallback otherwise).
     */
    fun buildFullDiagnosticReport(context: Context): Pair<DeviceHalReport, String> {
        val halReport = SensorInspector.inspectDeviceHalCapabilities(context)
        val text = buildString {
            append(SensorInspector.formatHalReportText(halReport))
            appendLine("=====================================================================")
            appendLine("Vendor HAL Shell, Kernel & Properties Dump")
            appendLine("=====================================================================")
            val (code, out) = runSu(
                """
                echo "--- KERNEL ---"
                uname -a
                echo "--- CAMERA & MTK PROPS ---"
                getprop | grep -iE 'camera|mtkcam|isp|raw|hevc|hdr|media\.stagefright|aux\.package|privapp|dre|vulkan|apu|nnapi' | sort
                echo "--- /vendor/etc/camera ---"
                ls -la /vendor/etc/camera 2>/dev/null || echo "(none)"
                echo "--- /vendor/etc/media_profiles* ---"
                ls -la /vendor/etc/media_profiles* 2>/dev/null || echo "(none)"
                echo "--- CAMERA PROCESSES ---"
                ps -A | grep -iE 'camera|isp|media|apu|neuron' | head -n 40
                """.trimIndent(),
                timeoutSec = 8
            )
            if (code == 0) {
                appendLine(out)
            } else {
                appendLine("Root not granted ($out). Non-root getprop fallback:")
                appendLine(runShell("getprop | grep -iE 'camera|mtkcam|isp|aux|privapp|dre|vulkan|apu' | sort"))
            }
        }
        return halReport to text
    }

    /**
     * Exports BOTH human-readable (`LumaPro_Rodin_HAL_Report.txt`) and machine-parseable
     * (`LumaPro_Rodin_HAL_Report.json`) Phase 1 capability reports into `Downloads/`.
     */
    fun exportHalDiagnosticReport(context: Context): Pair<String, String> {
        val (halReport, textReport) = buildFullDiagnosticReport(context)
        val jsonReport = SensorInspector.formatHalReportJson(halReport)

        fun writeDownload(fileName: String, mime: String, content: String): Boolean {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                }
            }
            val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return false
            context.contentResolver.openOutputStream(uri)?.use { it.write(content.toByteArray()) }
            return true
        }

        return try {
            val txtOk = writeDownload("LumaPro_Rodin_HAL_Report.txt", "text/plain", textReport)
            val jsonOk = writeDownload("LumaPro_Rodin_HAL_Report.json", "application/json", jsonReport)
            val msg = when {
                txtOk && jsonOk -> "تم حفظ تقرير Phase 1 (.txt + .json) في Downloads ✓ (${halReport.compactBadgeSummary()})"
                txtOk -> "تم حفظ LumaPro_Rodin_HAL_Report.txt في Downloads ✓"
                else -> "تعذر إنشاء ملف التقرير في Downloads"
            }
            msg to textReport
        } catch (e: Exception) {
            "خطأ في حفظ التقرير: ${e.message}" to textReport
        }
    }
}
