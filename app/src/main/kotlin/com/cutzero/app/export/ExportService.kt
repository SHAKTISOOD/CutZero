package com.cutzero.app.export

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.cutzero.app.MainActivity
import com.cutzero.app.R
import com.cutzero.app.cutZero
import com.cutzero.app.model.Project
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

sealed interface ExportState {
    data object Idle : ExportState
    data class Running(val projectId: String, val percent: Int) : ExportState
    data class Done(val projectId: String, val video: ExportedVideo) : ExportState
    data class Failed(val projectId: String, val message: String) : ExportState
}

/** Connects the export screen to [ExportService]. One export runs at a time. */
class ExportController(private val context: Context) {
    private val _state = MutableStateFlow<ExportState>(ExportState.Idle)
    val state: StateFlow<ExportState> = _state.asStateFlow()
    private var pending: Project? = null

    // Set while an export runs, so the next launch can tell that the app was closed in the middle of one.
    private val marks = context.getSharedPreferences("export", Context.MODE_PRIVATE)

    fun start(project: Project) {
        if (_state.value is ExportState.Running) return
        pending = project
        _state.value = ExportState.Running(project.id, 0)
        marks.edit().putBoolean(RUNNING, true).apply()
        try {
            // Always called from the export screen, so a plain start is allowed. Unlike a foreground start,
            // Android does not close the app if the notification can't be shown.
            context.startService(Intent(context, ExportService::class.java))
        } catch (e: IllegalStateException) {
            Log.e("CutZero", "Could not start the export service", e)
            pending = null
            update(ExportState.Failed(project.id, "Android blocked the export from starting. Please try again."))
        }
    }

    fun cancel() {
        context.stopService(Intent(context, ExportService::class.java))
        pending = null
        update(ExportState.Idle)
    }

    fun clear() {
        if (_state.value !is ExportState.Running) _state.value = ExportState.Idle
    }

    internal fun takePending(): Project? = pending.also { pending = null }

    internal fun update(state: ExportState) {
        _state.value = state
        if (state !is ExportState.Running) marks.edit().putBoolean(RUNNING, false).apply()
    }

    /** Why the app was closed during the last export, or null when it wasn't. Answers only once. */
    fun interruption(): String? {
        if (_state.value is ExportState.Running || !marks.getBoolean(RUNNING, false)) return null
        marks.edit().putBoolean(RUNNING, false).apply()
        val exit = if (Build.VERSION.SDK_INT >= 30) {
            context.getSystemService(ActivityManager::class.java)
                .getHistoricalProcessExitReasons(null, 0, 1).firstOrNull()
        } else {
            null
        }
        val why = when (exit?.reason) {
            ApplicationExitInfo.REASON_USER_REQUESTED, ApplicationExitInfo.REASON_USER_STOPPED ->
                "CutZero was closed before the export finished."
            ApplicationExitInfo.REASON_LOW_MEMORY ->
                "Your phone ran out of memory. Close other apps, or export at 720p and 30 fps."
            ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_CRASH_NATIVE, ApplicationExitInfo.REASON_ANR ->
                "CutZero hit a problem. Try 720p at 30 fps.\n\nDetails: ${exit.description.orEmpty().take(200)}"
            else -> "The export was cut short. Please try again."
        }
        return "$why\n\nYour project is safe."
    }

    private companion object {
        const val RUNNING = "running"
    }
}

/** Keeps the export alive when the user switches apps or the screen turns off. */
class ExportService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var job: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "Video export", NotificationManager.IMPORTANCE_LOW),
        )
        try {
            // Not "media processing": androidx.core 1.17 drops that type, and Android 15+ then closes the app.
            val type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
            ServiceCompat.startForeground(this, NOTIFICATION, notification(0), type)
        } catch (e: Exception) {
            // The export still works while CutZero stays open. It only loses the protection in the background.
            Log.w("CutZero", "Exporting without a notification", e)
        }

        val exports = cutZero.exports
        val project = exports.takePending()
        if (project == null) {
            if (job?.isActive != true) stopSelf()
            return START_NOT_STICKY
        }
        job = scope.launch {
            val end = try {
                val video = Exporter(applicationContext).export(project) { percent ->
                    exports.update(ExportState.Running(project.id, percent))
                    manager.notify(NOTIFICATION, notification(percent))
                }
                ExportState.Done(project.id, video)
            } catch (e: CancellationException) {
                throw e
            } catch (e: OutOfMemoryError) {
                Log.e("CutZero", "Export ran out of memory", e)
                ExportState.Failed(project.id, "Your phone ran out of memory. Close other apps, or export at 720p and 30 fps.")
            } catch (e: Exception) {
                Log.e("CutZero", "Export failed", e)
                ExportState.Failed(
                    project.id,
                    (e as? ExportFailure)?.message ?: "The export stopped unexpectedly. Please try again.",
                )
            }
            exports.update(end)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    /** Android 15+ limits long background work. Stop cleanly instead of being killed. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        val running = cutZero.exports.state.value as? ExportState.Running
        scope.cancel()
        running?.let {
            cutZero.exports.update(
                ExportState.Failed(it.projectId, "Android stopped the export for running too long. Keep CutZero open and try again."),
            )
        }
        stopSelf()
    }

    override fun onDestroy() = scope.cancel()

    private fun notification(percent: Int): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("Exporting your video")
            .setContentText("$percent%")
            .setProgress(100, percent, percent == 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .build()
    }

    private companion object {
        const val CHANNEL = "export"
        const val NOTIFICATION = 1
    }
}
