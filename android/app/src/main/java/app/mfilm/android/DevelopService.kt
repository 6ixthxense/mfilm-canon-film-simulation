package app.mfilm.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.os.IBinder
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors

object DevelopState {
    var running by mutableStateOf(false)
    var queuedCount by mutableIntStateOf(0)
    var rollNo by mutableIntStateOf(0)
    var currentFrame by mutableIntStateOf(0)
    var doneFrames by mutableIntStateOf(0)
    var totalFrames by mutableIntStateOf(0)
    var progress by mutableIntStateOf(0)       // 0..1000
    var preview by mutableStateOf<Bitmap?>(null)
    var error by mutableStateOf<String?>(null)
    var status by mutableStateOf<String?>(null)
}

private data class DevJob(
    val rollNo: Int,
    val size: Int,
    val push: Int,
    val targetFrame: Int,
    val grainPct: Int,
    val halPct: Int,
    val generation: Int,
)

class DevelopService : Service() {
    private val main = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            generation++
            queue.clear()
            DevelopState.queuedCount = 0
            stopSelf()
            return START_NOT_STICKY
        }
        val rollNo = intent?.getIntExtra(EXTRA_ROLL, -1) ?: -1
        val size = intent?.getIntExtra(EXTRA_SIZE, 0) ?: 0
        val push = intent?.getIntExtra(EXTRA_PUSH, 0) ?: 0
        val targetFrame = intent?.getIntExtra(EXTRA_FRAME, 0) ?: 0
        val grainPct = intent?.getIntExtra(EXTRA_GRAIN, 100) ?: 100
        val halPct = intent?.getIntExtra(EXTRA_HAL, 100) ?: 100
        if (rollNo <= 0) return START_NOT_STICKY

        val chId = "mfilm_darkroom"
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(chId, "Darkroom", NotificationManager.IMPORTANCE_LOW)
        )
        val notif = Notification.Builder(this, chId)
            .setContentTitle("M-Film Darkroom")
            .setContentText(
                if (targetFrame > 0) "Developing frame #%02d…".format(targetFrame)
                else "Developing roll %03d…".format(rollNo)
            )
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notif)
        }

        if (!DevelopState.running) {
            DevelopState.error = null
            DevelopState.status = null
        }
        queue.add(DevJob(rollNo, size, push, targetFrame, grainPct, halPct, generation))
        DevelopState.queuedCount = queue.size
        DevelopState.running = true
        val mine = ++starts

        // one task per start, on one thread: a task with nothing left to do just finishes
        val app = applicationContext
        worker.execute {
                var totalSaved = 0
                try {
                    val bmp = Bitmap.createBitmap(180, 120, Bitmap.Config.ARGB_8888)
                    val out = IntArray(3)
                    while (true) {
                        val job = queue.poll() ?: break
                        // Stop raises the generation: this job, and no later one, is off
                        fun cancelled() = job.generation != generation
                        DevelopState.queuedCount = queue.size
                        DevelopState.rollNo = job.rollNo
                        DevelopState.doneFrames = 0
                        DevelopState.totalFrames = 0
                        DevelopState.progress = 0

                        Native.devSetRecipe(job.grainPct, job.halPct)
                        val total = Native.devOpen(job.rollNo, job.size, job.push, job.targetFrame)
                        if (total <= 0) {
                            DevelopState.error = if (total < 0) "Cannot open roll" else "Nothing to develop"
                            Native.devClose()
                            continue
                        }
                        DevelopState.totalFrames = total
                        var lastPreviewMs = 0L
                        var frameSince = Perf.now()
                        var frameDone = 0
                        while (!cancelled()) {
                            val r = Native.devStep(120, out)
                            DevelopState.currentFrame = out[0]
                            DevelopState.doneFrames = out[1]
                            DevelopState.progress = out[2]
                            if (out[1] != frameDone) {
                                // skipped frames take no time worth listing
                                if (Perf.now() - frameSince > 100) Perf.record("develop frame, size ${"SML"[job.size.coerceIn(0, 2)]}", frameSince)
                                frameDone = out[1]
                                frameSince = Perf.now()
                            }
                            val now = System.currentTimeMillis()
                            if (r > 0 && now - lastPreviewMs > 250) {
                                lastPreviewMs = now
                                if (Native.devPreview(bmp)) {
                                    DevelopState.preview = bmp.copy(Bitmap.Config.ARGB_8888, false)
                                }
                            }
                            if (r <= 0) {
                                if (r < 0) {
                                    val err = Native.devError()
                                    DevelopState.error = err.ifBlank { "Development failed" }
                                }
                                break
                            }
                        }
                        Native.devClose()
                        val card = Card(app)
                        val prefs = app.getSharedPreferences("MainActivity", MODE_PRIVATE)
                        // also after Stop, for the frames that did finish
                        var since = Perf.now()
                        finishPrints(app, card, job.rollNo, job.targetFrame)
                        Perf.record("finish prints", since)
                        if (cancelled()) continue
                        since = Perf.now()
                        totalSaved += card.exportPrintsSync()
                        Perf.record("export prints", since)
                        val autoClean = prefs.getBoolean("auto_clean_raw", false)
                        if (autoClean && job.targetFrame == 0) {
                            val roll = parseLabRolls(Native.labRolls()).find { it.number == job.rollNo }
                            if (roll != null && roll.isDeveloped && !roll.inCamera) {
                                card.cleanRawsForRoll(job.rollNo)
                            }
                        }
                    }
                    bmp.recycle()
                    if (totalSaved > 0) {
                        DevelopState.status = "Saved $totalSaved photo${if (totalSaved == 1) "" else "s"} to Pictures/M-Film"
                    }
                } catch (t: Throwable) {
                    DevelopState.error = t.message ?: "Error"
                } finally {
                    Native.devClose()
                    // on the main thread, so a start that came in meanwhile is seen
                    main.post {
                        if (mine == starts) {
                            DevelopState.queuedCount = 0
                            DevelopState.running = false
                            DevelopState.preview = null
                        }
                        stopSelf(startId)
                    }
                }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        generation++
        queue.clear()
        super.onDestroy()
    }

    companion object {
        // one worker for the process: the darkroom session in the C code is global, so a
        // new service must not start developing while an old one's job is still closing
        private val worker = Executors.newSingleThreadExecutor()
        private val queue = ConcurrentLinkedQueue<DevJob>()
        @Volatile private var generation = 0
        private var starts = 0              // jobs started, across service instances

        /** At launch: finish (crop, effects) and export any print a job didn't get to, e.g. because
         * the app was closed mid-roll. On the worker, so it never touches a print being developed. */
        fun catchUp(context: Context) {
            val app = context.applicationContext
            worker.execute {
                try {
                    val card = Card(app)
                    for (roll in parseLabRolls(Native.labRolls())) {
                        if (roll.jpegs > 0) finishPrints(app, card, roll.number, 0)
                    }
                    card.exportPrintsSync()
                } catch (t: Throwable) {
                    Log.e(Card.TAG, "catch up", t)
                }
            }
        }

        private fun finishPrints(app: Context, card: Card, rollNo: Int, targetFrame: Int) {
            val prefs = app.getSharedPreferences("MainActivity", MODE_PRIVATE)
            card.postProcessRollPrints(
                rollNo, targetFrame,
                prefs.getInt("light_leak_mode", 0),
                prefs.getInt("dust_mode", 0),
                prefs.getBoolean("film_rebate", false),
            )
        }

        private const val NOTIF_ID = 42
        const val ACTION_STOP = "app.mfilm.android.STOP_DEV"
        const val EXTRA_ROLL = "roll"
        const val EXTRA_SIZE = "size"
        const val EXTRA_PUSH = "push"
        const val EXTRA_FRAME = "frame"
        const val EXTRA_GRAIN = "grain"
        const val EXTRA_HAL = "hal"

        fun start(
            context: Context,
            rollNo: Int,
            size: Int,
            pushStops: Int = 0,
            targetFrame: Int = 0,
            grainPct: Int = 100,
            halPct: Int = 100,
        ) {
            val i = Intent(context, DevelopService::class.java)
                .putExtra(EXTRA_ROLL, rollNo)
                .putExtra(EXTRA_SIZE, size)
                .putExtra(EXTRA_PUSH, pushStops)
                .putExtra(EXTRA_FRAME, targetFrame)
                .putExtra(EXTRA_GRAIN, grainPct)
                .putExtra(EXTRA_HAL, halPct)
            context.startForegroundService(i)
        }

        fun stop(context: Context) {
            context.startService(Intent(context, DevelopService::class.java).setAction(ACTION_STOP))
        }
    }
}
