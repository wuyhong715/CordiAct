package com.cordiact.app.mission

import android.content.Context
import com.cordiact.core.mission.MissionStateSnapshot
import com.cordiact.core.mission.MissionStateStore
import com.google.gson.Gson

/**
 * Small durable adapter for the Mission control plane.
 *
 * The control-plane contract stays platform-neutral. Android stores one bounded JSON snapshot so
 * a process restart can recover plans, leases, artifacts and the event cursor before SQLite
 * tables are introduced for high-volume mission history.
 */
class AndroidMissionStateStore(context: Context) : MissionStateStore {
    private val preferences = context.applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
    private val gson = Gson()

    @Synchronized
    override fun load(): MissionStateSnapshot? {
        val encoded = preferences.getString(KEY, null) ?: return null
        return runCatching { gson.fromJson(encoded, MissionStateSnapshot::class.java) }
            .getOrNull()
            ?.also { require(it.nextEventSequence > 0) { "Mission snapshot sequence must be positive" } }
    }

    @Synchronized
    override fun save(snapshot: MissionStateSnapshot) {
        val encoded = gson.toJson(snapshot)
        require(encoded.toByteArray(Charsets.UTF_8).size <= MAX_BYTES) {
            "Mission state snapshot exceeds the durable size limit"
        }
        check(preferences.edit().putString(KEY, encoded).commit()) {
            "Mission state snapshot could not be committed"
        }
    }

    private companion object {
        const val PREFERENCES = "cordiact.missions.v1"
        const val KEY = "snapshot"
        const val MAX_BYTES = 1_500_000
    }
}
