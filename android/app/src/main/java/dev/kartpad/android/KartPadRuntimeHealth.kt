package dev.kartpad.android

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject

/** Local-only health context for the existing explicit diagnostic export. */
internal object KartPadRuntimeHealth {
    private val worker = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "KartPadHealth").apply { isDaemon = true }
    }
    private var sample: ScheduledFuture<*>? = null
    private var networkSample: ScheduledFuture<*>? = null
    private external fun nativeSampleNetworkWaits()

    // Touch state for the health line, written by KartPadOverlayView on the UI thread (#554: races
    // slow down while touch auto-accelerate holds A with no finger on the screen).
    @Volatile var lastTouchUptimeMs = -1L
    @Volatile var touchGasLocked = false
    @Volatile var touchPointers = 0

    fun start(context: Context, profile: String) {
        stop()
        var waitSamplingAvailable = true // Worker-owned; report a missing hook only once per start.
        if (BuildConfig.GAME_RUNTIME) networkSample = worker.scheduleWithFixedDelay({
            if (waitSamplingAvailable) runCatching { nativeSampleNetworkWaits() }
                .onFailure {
                    waitSamplingAvailable = false
                    Log.w("KartPadHealth", "Network wait sample unavailable")
                }
        }, 1, 1, TimeUnit.SECONDS)
        val app = context.applicationContext
        val safeProfile = if (profile == "retro_rewind") "retro_rewind" else "base"
        sample = worker.scheduleWithFixedDelay({
            runCatching { record(app, safeProfile) }
                .onFailure { Log.w("KartPadHealth", "Health sample unavailable") }
        }, 0, 10, TimeUnit.SECONDS)
    }

    fun stop() {
        networkSample?.cancel(false)
        networkSample = null
        sample?.cancel(false)
        sample = null
    }

    @Volatile private var lastPssMs: Long = Long.MIN_VALUE

    private fun samplePssOrRssKib(elapsed: Long): Long? {
        // Full Debug.getPss() walks /proc/self/smaps_rollup under mmap_lock and can cause
        // periodic 10–100 ms hitches on Vulkan/Dawn VMAs. Sample full PSS at startup and
        // every 60 s, using lock-free /proc/self/statm RSS on intermediate 10 s heartbeats.
        if (lastPssMs == Long.MIN_VALUE || elapsed - lastPssMs >= 60_000L) {
            lastPssMs = elapsed
            return runCatching { android.os.Debug.getPss() }.getOrNull()
        }
        return runCatching {
            val statm = java.io.File("/proc/self/statm").readText().trim().split(' ')
            if (statm.size >= 2) {
                val pages = statm[1].toLong()
                val pageSize = android.system.Os.sysconf(android.system.OsConstants._SC_PAGESIZE)
                (pages * pageSize) / 1024L
            } else null
        }.getOrNull() ?: runCatching { android.os.Debug.getPss() }.getOrNull()
    }

    private fun record(context: Context, profile: String) {
        val elapsed = SystemClock.elapsedRealtime()
        val power = context.getSystemService(PowerManager::class.java)
        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        // Remaining charge in µAh. The percentage barely moves over a few races; this shows the
        // power draw (#339). Some phones don't report it (MIN_VALUE or 0).
        val chargeUah = runCatching {
            context.getSystemService(BatteryManager::class.java)
                ?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)
        }.getOrNull()?.takeIf { it > 0 }
        val headroom = KartPadThermalScaler.sampleThermalHeadroom(power)
        val temp = battery?.takeIf { it.hasExtra(BatteryManager.EXTRA_TEMPERATURE) }
            ?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0)?.div(10.0)
        val memory = runCatching {
            ActivityManager.MemoryInfo().also {
                context.getSystemService(ActivityManager::class.java)?.getMemoryInfo(it)
            }
        }.getOrNull()?.takeIf { it.totalMem > 0 }
        val line = JSONObject()
            .put("schema", 2)
            .put("pid", android.os.Process.myPid())
            .put("unix_ms", System.currentTimeMillis())
            .put("pss_kib", samplePssOrRssKib(elapsed) ?: JSONObject.NULL)
            .put("physical_footprint_bytes", JSONObject.NULL)
            .put("device_ram_mib", memory?.totalMem?.div(1_048_576) ?: JSONObject.NULL)
            .put("available_ram_mib", memory?.availMem?.div(1_048_576) ?: JSONObject.NULL)
            .put("system_low_memory", memory?.lowMemory ?: JSONObject.NULL)
            .put("network", networkKind(context))
            .put("elapsed_ms", elapsed)
            .put("version_code", BuildConfig.VERSION_CODE)
            .put("api", Build.VERSION.SDK_INT)
            .put("profile", profile)
            .put("renderer_validation", KartPadRendererDiagnostics.active)
            .put("thermal_scale", "android_power_manager")
            .put("thermal_status", if (Build.VERSION.SDK_INT >= 29) power.currentThermalStatus else JSONObject.NULL)
            .put("thermal_headroom", headroom ?: JSONObject.NULL)
            .put("battery_c", temp ?: JSONObject.NULL)
            .put("battery_pct", battery?.let { intent ->
                val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
                if (level >= 0 && scale > 0) level * 100 / scale else null
            } ?: JSONObject.NULL)
            .put("battery_charge_uah", chargeUah ?: JSONObject.NULL)
            .put("plugged", battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1) ?: JSONObject.NULL)
            .put("power_save", power.isPowerSaveMode)
            .put("resolution_scale", KartPadTouchSettings.resolutionScale(context))
            .put("aspect_mode", KartPadTouchSettings.aspectMode(context))
            .put("thirty_fps_races", KartPadTouchSettings.thirtyFpsRaces(context))
            .put("simpler_computer_karts", KartPadTouchSettings.simplerComputerKarts(context))
            .put("frame_interpolation_fps", KartPadTouchSettings.activeFrameInterpolationFps(context))
            .put("touch_idle_ms", lastTouchUptimeMs.takeIf { it >= 0 }
                ?.let { SystemClock.uptimeMillis() - it } ?: JSONObject.NULL)
            .put("touch_pointers", touchPointers)
            .put("gas_locked", touchGasLocked)
            .put("cpu_mhz", cpuMhz())
            .toString()
        KartPadHealthJournal(File(context.filesDir, "KartPad/Logs/android-health.log")).append(line)
    }

    /**
     * Current clock of each CPU in MHz (null for an offline core), or null where the phone hides
     * cpufreq from apps. Compared with touch_idle_ms, it shows whether clocks drop once no finger
     * is on the screen and the phone's touch boost ends (#554).
     */
    private fun cpuMhz(): Any = runCatching {
        val cpus = File("/sys/devices/system/cpu").listFiles { file -> file.name.matches(Regex("cpu\\d+")) }
            ?.sortedBy { it.name.removePrefix("cpu").toInt() }
            ?: return@runCatching JSONObject.NULL
        val values = cpus.map { cpu ->
            runCatching { File(cpu, "cpufreq/scaling_cur_freq").readText().trim().toLong() / 1000 }.getOrNull()
        }
        if (values.all { it == null }) JSONObject.NULL else JSONArray(values.map { it ?: JSONObject.NULL })
    }.getOrDefault(JSONObject.NULL)

    /** Transport class only (wifi, cellular, vpn, ...); never addresses, SSIDs or carriers. */
    private fun networkKind(context: Context): String = runCatching {
        val manager = context.getSystemService(ConnectivityManager::class.java)
            ?: return@runCatching "unknown"
        val caps = manager.getNetworkCapabilities(manager.activeNetwork) ?: return@runCatching "none"
        val kinds = listOf(
            NetworkCapabilities.TRANSPORT_VPN to "vpn",
            NetworkCapabilities.TRANSPORT_WIFI to "wifi",
            NetworkCapabilities.TRANSPORT_CELLULAR to "cellular",
            NetworkCapabilities.TRANSPORT_ETHERNET to "ethernet",
        ).filter { caps.hasTransport(it.first) }.map { it.second }
        kinds.joinToString("+").ifEmpty { "other" }
    }.getOrDefault("unknown")
}
