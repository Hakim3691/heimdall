package com.heimdall.service

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.content.ContextCompat
import com.heimdall.AppGraph
import com.heimdall.HeimdallApplication
import com.heimdall.R
import com.heimdall.engine.vlm.InterventionGate
import com.heimdall.engine.vlm.NativeVlmEngine
import com.heimdall.engine.vlm.PromptBuilder
import com.heimdall.engine.vlm.VlmEngine
import com.heimdall.engine.vlm.VlmException
import com.heimdall.engine.vlm.VlmRequest
import com.heimdall.model.Anchor
import com.heimdall.model.GateResult
import com.heimdall.model.Intervention
import com.heimdall.model.OverlayPolicy
import com.heimdall.model.RgbImage
import com.heimdall.model.VlmConfig
import com.heimdall.model.VlmOutcome
import com.heimdall.ui.OnboardingActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The ambient pipeline (FR-04): projection frames → cascade → VLM → overlay.
 *
 * Platform reality that shapes this class:
 * * `MediaProjection` consent is per session. The token arrives in the start intent, and capture can
 *   never be restarted from a boot receiver — the platform forbids it. Hence START_NOT_STICKY.
 * * Android 14+ requires a `mediaProjection` foreground service that is started *before* the
 *   projection is used, with a visible notification. That ordering is enforced here.
 * * The projection callback must be registered before `createVirtualDisplay`, otherwise the
 *   platform throws.
 *
 * Everything expensive (frame conversion, hashing, inference) runs on [Dispatchers.Default]; only
 * the overlay touch happens on the main thread.
 */
class HeimdallCaptureService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var graph: AppGraph
    private lateinit var gate: InterventionGate

    private var captureJob: Job? = null
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    /** Created off the main thread (opening the weights and importing the projector touch disk). */
    @Volatile
    private var engine: VlmEngine? = null
    private var gyro: GyroMonitor? = null
    private var engineWaitLogged = false
    private var thermalListener: PowerManager.OnThermalStatusChangedListener? = null
    private var powerManager: PowerManager? = null

    /** TEMP TEST BYPASS: keeps the ignored-thermal-pause warning to one line per session. */
    private var thermalPauseBypassLogged = false

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            graph.log.info(TAG, "projection stopped by the system or the user")
            stopAmbient("projection revoked")
        }
    }

    override fun onCreate() {
        super.onCreate()
        graph = (application as HeimdallApplication).graph
        gate = InterventionGate(graph.config.vlm, graph.config.overlay)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_START
        if (action == ACTION_STOP) {
            stopAmbient("stop requested from notification")
            return START_NOT_STICKY
        }

        // A second consent can arrive while a session is live (e.g. the user taps Start again).
        // Starting another projection would overwrite the fields below and the old callback would
        // then tear down the new session, so an extra start is ignored outright.
        if (isRunning) {
            graph.log.info(TAG, "capture already running; ignoring a second start request")
            startForegroundNotification(getString(R.string.notification_text))
            return START_NOT_STICKY
        }

        startForegroundNotification(getString(R.string.notification_title))

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            ?: Activity.RESULT_CANCELED
        val data = intent?.projectionData()
        if (resultCode != Activity.RESULT_OK || data == null) {
            graph.log.warn(TAG, "start without projection consent (code=$resultCode)")
            stopAmbient("missing projection consent")
            return START_NOT_STICKY
        }
        beginCapture(resultCode, data)
        // Projection tokens are not re-deliverable; a restart without consent is impossible.
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        releaseResources()
        super.onDestroy()
    }

    // ---- startup ---------------------------------------------------------------------------

    private fun beginCapture(resultCode: Int, data: Intent) {
        // Defensive: never stack a second virtual display on top of a live session.
        if (isRunning) {
            graph.log.warn(TAG, "beginCapture ignored: a capture session is already active")
            return
        }
        val manager = getSystemService(MediaProjectionManager::class.java)
        if (manager == null) {
            stopAmbient("no MediaProjectionManager")
            return
        }
        val mediaProjection = runCatching { manager.getMediaProjection(resultCode, data) }
            .onFailure { graph.log.error(TAG, "getMediaProjection failed", it) }
            .getOrNull()
        if (mediaProjection == null) {
            stopAmbient("projection token rejected")
            return
        }
        projection = mediaProjection
        // Must be registered before the virtual display is created (Android 14+ requirement).
        mediaProjection.registerCallback(projectionCallback, mainHandler)

        val metrics = resources.displayMetrics
        // Mirror at the size the pipeline actually consumes. The compositor scales the mirror in
        // hardware and one small buffer is queued per frame, instead of a 1440x3216 RGBA frame
        // (~18 MB) being produced, copied and then thrown away by the converter's nearest-neighbour
        // downscale. The analysis edge is the same one the cascade and the VLM are fed from.
        val analysisEdge = graph.config.capture.analysisMaxEdgePx
        val screenWidth = metrics.widthPixels.coerceAtLeast(1)
        val screenHeight = metrics.heightPixels.coerceAtLeast(1)
        val scale = minOf(1f, analysisEdge.toFloat() / maxOf(screenWidth, screenHeight))
        val width = (screenWidth * scale).toInt().coerceAtLeast(1)
        val height = (screenHeight * scale).toInt().coerceAtLeast(1)
        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        imageReader = reader

        virtualDisplay = mediaProjection.createVirtualDisplay(
            "Heimdall",
            width,
            height,
            metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            mainHandler,
        )

        graph.session.reset()
        engineWaitLogged = false
        // Accessibility is optional: when its service is not connected, the cascade derives
        // interactions from frame changes instead of silently never leaving the hesitation gate.
        graph.cascade.interactionEventsAvailable = HeimdallAccessibilityService.connected
        // TEMP TEST BYPASS: force the cascade open as soon as capture starts.
        graph.cascade.bypassGates = TEMP_TEST_BYPASS_PIPELINE

        gyro = GyroMonitor(this, graph.cascade, graph.log).also { it.start() }
        registerThermalListener()
        graph.settings.hasStartedCapture = true
        isRunning = true

        // Engine creation and the warm-up both happen off the main thread: the first load opens the
        // multi-gigabyte document descriptor and, on a new pick, imports the projector (~1 GB).
        // Frames seen before the engine exists are simply skipped; it stays lazy, so a failure only
        // disables inference.
        serviceScope.launch {
            // Reuses the engine the setup screen already loaded and tested; loading it here only
            // happens when the model was never brought up before the session started.
            val createdEngine = graph.acquireEngine()
            if (!isRunning) {
                // The session stopped while the weights were being opened. The engine stays in
                // AppGraph for the next session instead of being mapped again from scratch.
                return@launch
            }
            engine = createdEngine
            (createdEngine as? NativeVlmEngine)?.ensureInitialised()
            graph.session.engineStatus = createdEngine.backendDescription
            graph.log.info(TAG, "engine status=${graph.session.engineStatus}")
        }

        captureJob = serviceScope.launch { captureLoop() }
        graph.log.info(
            TAG,
            "capture started ${width}x$height mirroring ${screenWidth}x$screenHeight " +
                "(engine loading in background)",
        )
    }

    // ---- pipeline --------------------------------------------------------------------------

    private suspend fun captureLoop() {
        val captureConfig = graph.config.capture
        val vlmConfig = graph.config.vlm
        while (currentCoroutineContext().isActive) {
            delay(captureConfig.captureIntervalMs)
            // TEMP TEST BYPASS: start — the pause/duty checks below are skipped while testing.
            if (graph.governor.isExecutionPaused && !TEMP_TEST_BYPASS_PIPELINE) continue
            if (graph.governor.isExecutionPaused && !thermalPauseBypassLogged) {
                thermalPauseBypassLogged = true
                graph.log.warn(
                    TAG,
                    "thermal pause ignored by the test bypass: ${graph.thermalSummary()}",
                )
            }
            // TEMP TEST BYPASS: end

            val image = acquireFrame() ?: continue
            val analysis = try {
                ScreenFrameConverter.toRgbImage(image, captureConfig.analysisMaxEdgePx)
            } finally {
                image.close()
            } ?: continue

            val observation = graph.cascade.onFrame(analysis)
            graph.session.onFrameObserved()
            if (graph.session.frames == 1L) {
                graph.log.info(TAG, "first frame analysed; cascade is being evaluated every ${captureConfig.captureIntervalMs}ms")
            }
            // The first frame only establishes the baseline; stability needs two consecutive frames.
            if (observation.hammingDistance == null) continue

            val gateResult = graph.cascade.evaluate()
            graph.session.onGateEvaluated(gateResult, motionDetail())
            if (gateResult !is GateResult.Passed) continue
            if (graph.session.gatePasses == 1L) {
                graph.log.info(TAG, "cascade opened for the first time: handheld, hesitating and frame-stable")
            }
            // TEMP TEST BYPASS: start — no duty-cycle spacing between test runs.
            if (!TEMP_TEST_BYPASS_PIPELINE && !graph.governor.canRunNow()) {
                graph.log.debug(TAG, "frame held back by the thermal governor")
                continue
            }
            // TEMP TEST BYPASS: end

            evaluateFrame(analysis, vlmConfig)
        }
    }

    private fun acquireFrame(): Image? = runCatching { imageReader?.acquireLatestImage() }
        .onFailure { graph.log.warn(TAG, "acquireLatestImage failed", it) }
        .getOrNull()

    /** Explains a motion refusal with the numbers the user would otherwise have to guess. */
    private fun motionDetail(): String {
        val motion = graph.cascade.motion
        if (motion.assumesHandheld) return "no gyroscope, assuming handheld"
        return "variance=${format(motion.lastVariance)} peak=${format(motion.lastPeak)} " +
            "band=${format(graph.config.trigger.gyroVarianceMin)}..${format(graph.config.trigger.gyroVarianceMax)}"
    }

    private fun format(value: Float): String = String.format(java.util.Locale.ROOT, "%.4f", value)

    private suspend fun evaluateFrame(analysis: RgbImage, vlmConfig: VlmConfig) {
        // Until the engine exists every frame is dropped; say so once instead of looking hung.
        val currentEngine = engine
        if (currentEngine == null) {
            if (!engineWaitLogged) {
                engineWaitLogged = true
                graph.log.info(TAG, "frame dropped: the engine is still loading the weights")
            }
            return
        }
        val square = ScreenFrameConverter.toSquare(
            analysis,
            vlmConfig.imageSize,
            CAPTURE_CROP_VERTICAL_BIAS,
        )
        val request = VlmRequest(
            image = square,
            prompt = PromptBuilder.chat(graph.config.overlay),
        )

        graph.session.onInferenceStarted()
        // The decode is a blocking JNI call, so a plain withTimeout would only return once the
        // native work finished anyway. Running it in its own job lets the timeout be real: the job
        // is abandoned, the native token loop is asked to stop, and the capture loop moves on.
        val pending = serviceScope.async { currentEngine.evaluate(request) }
        val response = try {
            withTimeoutOrNull(vlmConfig.inferenceTimeoutMs) { pending.await() }
        } catch (cancelled: CancellationException) {
            pending.cancel()
            throw cancelled
        } catch (failure: VlmException) {
            graph.log.error(TAG, "inference failed", failure)
            pending.cancel()
            graph.governor.onInferenceConsumed()
            graph.session.onInferenceAbandoned("engine error: ${failure.message}")
            return
        }

        graph.governor.onInferenceConsumed()
        if (response == null) {
            (currentEngine as? NativeVlmEngine)?.cancelInFlight()
            pending.cancel()
            graph.session.onInferenceAbandoned("no answer within ${vlmConfig.inferenceTimeoutMs} ms")
            graph.log.warn(
                TAG,
                "inference abandoned after ${vlmConfig.inferenceTimeoutMs}ms; native decode asked to stop",
            )
            return
        }
        graph.session.onInferenceFinished(response.text, response.latencyMs)

        when (val outcome = gate.gate(response.text)) {
            is VlmOutcome.Intervene -> {
                graph.session.onVerdict("intervention: ${outcome.intervention.text}")
                val spec = OverlayPolicy.specFor(outcome.intervention, graph.config.overlay)
                val shown = withContext(Dispatchers.Main) { graph.overlay.show(spec) }
                if (shown) {
                    graph.cascade.onInterventionRendered()
                    graph.session.onInterventionRendered()
                    graph.log.info(
                        TAG,
                        "intervention shown in ${response.latencyMs}ms (${response.backend})",
                    )
                } else {
                    // The verdict and the counter used to disagree silently: a refused window left
                    // "hints 0" with no trace of an intervention ever having been produced.
                    graph.log.warn(
                        TAG,
                        "intervention not drawn: the overlay window refused it after " +
                            "${response.latencyMs}ms (permission revoked, or another window is on top)",
                    )
                }
            }

            is VlmOutcome.Silent -> {
                // The gate reason alone hid frames where the model said something unexpected. What
                // it actually said is the one fact a screenshot of the live line has to carry.
                val said = response.text.replace('\n', ' ').trim().take(SAID_LIMIT)
                val verdict = "silent: ${outcome.reason}${outcome.detail?.let { " - $it" }.orEmpty()}" +
                    " | model said: ${said.ifEmpty { "<nothing>" }}"
                graph.session.onVerdict(verdict)
                // The first silent answer is usually the whole story of a session; make it visible.
                if (graph.session.inferences == 1L) {
                    graph.log.info(TAG, "first verdict: $verdict")
                } else {
                    graph.log.debug(TAG, verdict)
                }

                // TEMP TEST BYPASS: start — render a fixed pill so OverlayWindowController is
                // exercised even when the model's answer does not pass the schema gate.
                if (TEMP_TEST_BYPASS_FORCE_OVERLAY) {
                    val testSpec = OverlayPolicy.specFor(
                        Intervention(text = TEST_OVERLAY_TEXT, confidence = 1f, anchor = Anchor.BOTTOM),
                        graph.config.overlay,
                    )
                    val testShown = withContext(Dispatchers.Main) { graph.overlay.show(testSpec) }
                    if (testShown) {
                        graph.session.onInterventionRendered()
                        graph.log.info(TAG, "overlay test bypass: pill shown for the silent answer")
                    } else {
                        graph.log.warn(
                            TAG,
                            "overlay test bypass: the window refused the pill " +
                                "(overlay permission revoked, or another window is on top)",
                        )
                    }
                }
                // TEMP TEST BYPASS: end
            }
        }
    }

    // ---- thermal ---------------------------------------------------------------------------

    private fun registerThermalListener() {
        val manager = getSystemService(PowerManager::class.java) ?: return
        powerManager = manager
        val listener = PowerManager.OnThermalStatusChangedListener { status ->
            graph.noteThermalStatus(status)
            graph.log.info(TAG, "thermal status=$status tier=${graph.governor.tier}")
            if (graph.governor.isExecutionPaused) {
                // The notification says this too, but only the log explains why the overlay went quiet.
                graph.log.warn(TAG, "inference paused by heat: ${graph.thermalSummary()}")
            }
            updateNotification()
        }
        thermalListener = listener
        runCatching { manager.addThermalStatusListener(ContextCompat.getMainExecutor(this), listener) }
            .onFailure { graph.log.warn(TAG, "thermal listener unavailable", it) }
    }

    private fun unregisterThermalListener() {
        val manager = powerManager
        val listener = thermalListener
        if (manager != null && listener != null) {
            runCatching { manager.removeThermalStatusListener(listener) }
        }
        thermalListener = null
        powerManager = null
    }

    // ---- teardown --------------------------------------------------------------------------

    private fun stopAmbient(reason: String) {
        graph.log.info(TAG, "stopping ambient service: $reason")
        releaseResources()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun releaseResources() {
        captureJob?.cancel()
        captureJob = null
        gyro?.stop()
        gyro = null
        unregisterThermalListener()
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { imageReader?.close() }
        imageReader = null
        projection?.let { active ->
            runCatching { active.unregisterCallback(projectionCallback) }
            runCatching { active.stop() }
        }
        projection = null
        // The model is process-scoped on purpose: stopping a session must not throw away a load that
        // took minutes, so it stays resident and AppGraph.closeEngine() is the only thing that frees
        // it (selection change, a failed load, or process death).
        engine = null
        graph.overlay.dismiss()
        graph.cascade.reset()
        graph.governor.reset()
        isRunning = false
    }

    // ---- notification ----------------------------------------------------------------------

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.notification_channel_description)
            setShowBadge(false)
            enableVibration(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification {
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, OnboardingActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, HeimdallCaptureService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setOngoing(true)
            .setShowWhen(false)
            .setContentIntent(contentIntent)
            .addAction(
                Notification.Action.Builder(null, getString(R.string.notification_stop), stopIntent).build(),
            )
            .build()
    }

    private fun startForegroundNotification(text: String) {
        val notification = buildNotification(text)
        startForeground(
            graph.config.capture.notificationId,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
        )
    }

    private fun updateNotification() {
        val text = if (graph.governor.isExecutionPaused) {
            getString(R.string.thermal_paused)
        } else {
            getString(R.string.notification_text)
        }
        val manager = getSystemService(NotificationManager::class.java) ?: return
        runCatching { manager.notify(graph.config.capture.notificationId, buildNotification(text)) }
    }

    /** Reads the parcelable projection token across the API 33 split without a deprecation warning. */
    @Suppress("DEPRECATION")
    private fun Intent.projectionData(): Intent? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            getParcelableExtra(EXTRA_DATA, Intent::class.java)
        } else {
            getParcelableExtra(EXTRA_DATA)
        }

    companion object {
        private const val TAG = "HeimdallCapture"
        private const val CHANNEL_ID = "ambient_capture"

        /**
         * Which part of the tall analysis frame is cropped for the VLM: 0.72 keeps the lower part,
         * where dialogs, primary buttons and form errors live on a phone screen.
         */
        private const val CAPTURE_CROP_VERTICAL_BIAS = 0.72f

        /** Enough of the model's answer to recognise a refusal without flooding the live line. */
        private const val SAID_LIMIT = 160

        /**
         * TEMP TEST BYPASS: flip this (and [TEMP_TEST_BYPASS_FORCE_OVERLAY]) to false, or delete the
         * marked blocks, to restore the real cascade, thermal and overlay gates.
         */
        private const val TEMP_TEST_BYPASS_PIPELINE = true

        /** TEMP TEST BYPASS: show a fixed pill after every silent answer, bypassing the schema gate. */
        private const val TEMP_TEST_BYPASS_FORCE_OVERLAY = true

        /** TEMP TEST BYPASS: the text rendered by the forced pill. */
        private const val TEST_OVERLAY_TEXT = "Overlay bypass active"

        const val ACTION_START = "com.heimdall.action.START_CAPTURE"
        const val ACTION_STOP = "com.heimdall.action.STOP_CAPTURE"
        const val EXTRA_RESULT_CODE = "com.heimdall.extra.RESULT_CODE"
        const val EXTRA_DATA = "com.heimdall.extra.PROJECTION_DATA"

        /** True while a capture session is alive; projection consent cannot outlive it. */
        @Volatile
        var isRunning: Boolean = false
            private set

        /** Builds the service start intent carrying a freshly granted projection token. */
        fun startIntent(context: Context, resultCode: Int, data: Intent): Intent =
            Intent(context, HeimdallCaptureService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_DATA, data)
            }
    }
}
