package com.cutzero.app.export

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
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

    fun start(project: Project) {
        if (_state.value is ExportState.Running) return
        pending = project
        _state.value = ExportState.Running(project.id, 0)
        try {
            ContextCompat.startForegroundService(context, Intent(context, ExportService::class.java))
        } catch (e: IllegalStateException) {
            Log.e("CutZero", "Could not start the export service", e)
            pending = null
            _state.value = ExportState.Failed(project.id, "Android blocked the export from starting. Please try again.")
        }
    }

    fun cancel() {
        context.stopService(Intent(context, ExportService::class.java))
        pending = null
        _state.value = ExportState.Idle
    }

    fun clear() {
        if (_state.value !is ExportState.Running) _state.value = ExportState.Idle
    }

    internal fun takePending(): Project? = pending.also { pending = null }

    internal fun update(state: ExportState) {
        _state.value = state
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
        val type = when {
            android.os.Build.VERSION.SDK_INT >= 35 -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
            android.os.Build.VERSION.SDK_INT >= 29 -> ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            else -> 0
        }
        ServiceCompat.startForeground(this, NOTIFICATION, notification(0), type)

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
