package net.meshdrive.app

import android.content.Context

/** User settings, kept in SharedPreferences. */
class Settings(context: Context) {
    private val p = context.getSharedPreferences("meshdrive", Context.MODE_PRIVATE)

    var deviceAddress: String?
        get() = p.getString("device_address", null)
        set(v) = p.edit().putString("device_address", v).apply()

    var deviceName: String?
        get() = p.getString("device_name", null)
        set(v) = p.edit().putString("device_name", v).apply()

    /**
     * Seconds between discover probes. GUESS: 60 s default. Each repeater answers at most
     * 4 discovers per 2 minutes (shared with everyone else probing it), so going below
     * 30 s risks being rate-limited and logging false "no reply" results.
     */
    var probeIntervalS: Int
        get() = p.getInt("probe_interval_s", 60)
        set(v) = p.edit().putInt("probe_interval_s", v.coerceIn(MIN_PROBE_INTERVAL_S, 600)).apply()

    /** GUESS: how long to wait for discover replies. Repeaters add a random delay of a few seconds. */
    var probeWindowMs: Long
        get() = p.getLong("probe_window_ms", 12_000)
        set(v) = p.edit().putLong("probe_window_ms", v).apply()

    var probesEnabled: Boolean
        get() = p.getBoolean("probes_enabled", true)
        set(v) = p.edit().putBoolean("probes_enabled", v).apply()

    /** Free text about antenna setup, written into each log's session line. */
    var vehicle: String
        get() = p.getString("vehicle", "") ?: ""
        set(v) = p.edit().putString("vehicle", v).apply()

    companion object {
        const val MIN_PROBE_INTERVAL_S = 30
    }
}
