package com.cutzero.app

import android.app.Application
import android.content.Context
import com.cutzero.app.data.MediaImporter
import com.cutzero.app.data.ProjectStore
import com.cutzero.app.data.Proxies
import com.cutzero.app.data.Thumbnails
import com.cutzero.app.data.Waveforms
import com.cutzero.app.export.ExportController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/** Holds the few objects shared by every screen. */
class CutZeroApp : Application() {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val store by lazy { ProjectStore(this) }
    val importer by lazy { MediaImporter(this) }
    val proxies by lazy { Proxies(this, scope) }
    val thumbnails by lazy { Thumbnails(this, scope, proxies) }
    val waveforms by lazy { Waveforms(this, scope) }
    val exports by lazy { ExportController(this) }
}

val Context.cutZero: CutZeroApp get() = applicationContext as CutZeroApp
