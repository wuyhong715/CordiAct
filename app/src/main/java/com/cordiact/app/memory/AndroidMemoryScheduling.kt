package com.cordiact.app.memory

import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.os.StatFs
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.cordiact.app.CordiActApplication
import com.cordiact.core.memory.DeviceConditions
import com.cordiact.core.memory.MemorySchedulingPolicy
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Reads the device conditions the scheduling policy consults.
 *
 * Deliberately has no charging field: fast charging is a major heat source, so gating
 * background model calls on it would schedule them into the hottest part of the day.
 * Thermal status is the direct measurement of what charging was standing in for.
 */
class AndroidDeviceConditions(
    private val context: Context,
    private val workspaceRoot: File,
) {

    fun read(): DeviceConditions {
        val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager

        val thermalStatus = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && power != null) {
            power.currentThermalStatus
        } else {
            0
        }

        val metered = connectivity?.activeNetwork?.let { network ->
            connectivity.getNetworkCapabilities(network)?.let { caps ->
                !caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            }
        } ?: false

        return DeviceConditions(
            freeBytes = freeBytes(workspaceRoot),
            meteredNetwork = metered,
            // isDeviceIdleMode is the public equivalent of "doze is active right now".
            dozing = power?.isDeviceIdleMode == true,
            batteryPercent = batteryPercent(power),
            thermalStatus = thermalStatus,
        )
    }

    private fun freeBytes(root: File): Long = try {
        val dir = if (root.exists()) root else root.parentFile ?: root
        StatFs(dir.absolutePath).availableBytes
    } catch (e: Exception) {
        // Unknown free space must not be reported as zero, or nothing would ever run.
        Long.MAX_VALUE
    }

    private fun batteryPercent(power: PowerManager?): Int? {
        val intent = context.registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
            ?: return null
        val level = intent.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, -1)
        if (level < 0 || scale <= 0) return null
        return level * 100 / scale
    }
}

/**
 * Builds WorkManager constraints from the scheduling policy.
 *
 * Constraints are deliberately minimal. WorkManager cannot express thermal status, so that
 * check lives in the worker itself; putting a constraint here that the platform cannot honour
 * would give a false sense of safety. Charging is not a constraint for the reason documented
 * on [AndroidDeviceConditions].
 */
object MemoryWorkConstraints {

    fun build(policy: MemorySchedulingPolicy): Constraints = Constraints.Builder()
        .setRequiresStorageNotLow(true)
        .apply {
            if (policy.requireUnmeteredNetwork) {
                setRequiredNetworkType(NetworkType.UNMETERED)
            }
        }
        .build()
}

internal class MemoryWorkScheduler(private val context: Context) {
    fun enqueue(workspaceId: String, delayMillis: Long = 0) {
        val request = OneTimeWorkRequestBuilder<MemoryExtractionWorker>()
            .setInputData(workDataOf("workspace" to workspaceId))
            .setConstraints(MemoryWorkConstraints.build(MemorySchedulingPolicy()))
            .setInitialDelay(delayMillis, TimeUnit.MILLISECONDS)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        val kind = if (delayMillis > 0) "idle" else "ready"
        WorkManager.getInstance(context).enqueueUniqueWork(
            "cordiact-memory-$kind-${fingerprint(workspaceId)}", ExistingWorkPolicy.KEEP, request,
        )
    }

    fun installReconciliation() {
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            "cordiact-memory-reconcile", ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<MemoryReconciliationWorker>(1, TimeUnit.HOURS).build(),
        )
        WorkManager.getInstance(context).enqueueUniqueWork(
            "cordiact-memory-startup", ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<MemoryReconciliationWorker>().build(),
        )
    }
}

class MemoryExtractionWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val app = applicationContext as? CordiActApplication ?: return@withContext Result.failure()
        val workspace = inputData.getString("workspace") ?: return@withContext Result.success()
        try {
            if (app.workspaceMemory.run(workspace, AndroidDeviceConditions(app, app.filesDir).read())) Result.success()
            else retryWithinBudget()
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            retryWithinBudget()
        }
    }

    private fun retryWithinBudget() = if (runAttemptCount < 7) Result.retry() else Result.failure()
}

class MemoryReconciliationWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val app = applicationContext as? CordiActApplication ?: return@withContext Result.failure()
        app.workspaceMemory.reconcile()
        Result.success()
    }
}
