package com.flowdictation.android

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.annotation.SuppressLint
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Foreground service owning the dictation pipeline: microphone capture
 * ([AudioCapture]), offline transcription ([Transcriber]), history
 * ([HistoryStore]) and the floating bubble ([BubbleManager]).
 *
 * Commands arrive as start intents (see companion builders). State, levels,
 * results and errors are published via [DictationEvents]. Heavy work (model
 * load, capture stop/join, transcription) always runs on [bg], never on the
 * main thread.
 *
 * Foreground types: idle runs untyped (API 29-33) or specialUse (API 34+);
 * the MICROPHONE type is used only while actually recording, after the
 * permission check and before capture starts — starting mic-type foreground without
 * RECORD_AUDIO throws SecurityException on Android 14+.
 */
class DictationService : Service(), DictationListener {

    private lateinit var transcriber: Transcriber
    private lateinit var history: HistoryStore
    private lateinit var prefs: Prefs
    private lateinit var bubbles: BubbleManager
    private lateinit var notifications: NotificationManager

    private val bg: ExecutorService = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val idlePolicy = IdleUnloadPolicy()

    /**
     * "Only my voice" verifier (see VoiceVerifier). Chosen once via the
     * factory; in this version that is the marked placeholder pass-through,
     * so the gate in [finishRecording] never drops a take yet.
     */
    private val voiceVerifier: VoiceVerifier = VoiceVerificationFactory.create()
    private var bubbleWasVisible = false

    /**
     * P0-FLICKER: display hysteresis between the eligibility signal and
     * the bubble window (see [BubbleDisplayLatch]). [bubbleHideCheck]
     * re-runs [refreshBubble] when a pending hide matures, so a genuine
     * leave hides on time even if no further signal arrives.
     */
    private val bubbleLatch = BubbleDisplayLatch()
    private val bubbleHideCheck = Runnable { if (!destroyed) refreshBubble() }

    /**
     * A12 (Round 15): consecutive show() failures in the current
     * refresh cycle, and the bounded-retry re-run (see
     * [ShowFailurePolicy]). A transient window-add failure retries
     * with backoff and never writes prefs.bubbleEnabled again.
     */
    private var showFailureAttempts = 0
    private val showFailureRetry = Runnable { if (!destroyed) refreshBubble() }
    private val flowVisibilityChanged: () -> Unit = { main.post { refreshBubble() } }
    @Volatile private var warming = false
    private val unloadIdle = Runnable {
        if (!destroyed) bg.execute {
            if (!destroyed && idlePolicy.shouldUnload(SystemClock.elapsedRealtime(), prefs.idleUnloadMinutes,
                    busy || warming || DictationEvents.state != DictState.IDLE)) {
                transcriber.release()
                main.post { if (!destroyed && !prefs.bubbleEnabled && !busy) stopSelf() }
            }
        }
    }

    /** True while preparing, recording or transcribing; guards double-start. */
    @Volatile
    private var busy = false

    @Volatile
    private var destroyed = false

    /**
     * Stop/cancel requested while PREPARING. The bg prepare block checks it
     * after every slow step and aborts before opening the mic, so releasing
     * hold-to-talk during model load never starts unattended recording.
     */
    @Volatile
    private var stopRequested = false

    /** Like [stopRequested], but discard instead of transcribe on the edge. */
    @Volatile
    private var cancelRequested = false

    /** An explicit Discard (with Undo) was requested while PREPARING. */
    @Volatile
    private var discardRequested = false

    // Discarded takes kept only for their Undo interval, then deleted.
    private val discardSlots = DiscardUndoSlots()
    private val discardedAudio = mutableMapOf<Long, ShortArray>()
    private var discardSequence = 0L
    private val discardExpiry = Runnable { expireActiveDiscard() }

    @Volatile
    private var capture: AudioCapture? = null

    /**
     * The active take's silence auto-stop clock, or null when the setting
     * is off (see [armSilenceTracker]). Created fresh per take, fed per
     * captured frame from [newCapture]'s speech-frame callback, and on
     * firing it takes the ordinary [handleStop] path — an auto-stopped
     * take is delivered exactly like a Finish tap.
     */
    @Volatile
    private var silenceTracker: SilenceTracker? = null

    /**
     * Round 4 (OWN-1): set only by the silence tracker's firing block,
     * immediately before it takes [handleStop]; [handleStop] snapshots and
     * clears it, and the snapshot rides to the history save so an
     * auto-stopped take is recorded as one. Every other stop path (Finish
     * tap, notification Finish, the 5-minute cap) leaves it false.
     */
    @Volatile
    private var stopByAutoStop = false

    /**
     * C11 (Round 15, Stream C): true once the live take has produced at
     * least one speech frame (the monitor's per-frame verdict). Reset in
     * [armSilenceTracker] — called from both take-start paths — and read
     * once at finish by the empty-take safeguard.
     */
    @Volatile
    private var takeHadSpeechFrame = false
    private var takeSequence = 0L // Allocated on main; zero means no live take.
    @Volatile private var activeTakeId = 0L
    /**
     * Whether the active take streams chunks to the incremental recognizer.
     * Set from beginUtterance()'s verdict during PREPARING, before the
     * capture can produce a chunk; seeded/restored takes keep it false.
     */
    @Volatile private var activeStreamEnabled = false
    /**
     * Live preview (Round 4, wC): the "Show words as I speak" choice as
     * it stood at this take's start, frozen for the take like
     * [activeStreamEnabled]. Read on the background executor by the
     * transcriber's segment callback; when false, decoded mid-take
     * phrases are never forwarded to [DictationEvents] at all.
     */
    @Volatile private var livePreviewTakeEnabled = false
    @Volatile
    private var autoTargetId: Long? = null
    private val autoInputChanged: () -> Unit = { refreshBubble() }

    // Stream E (Round 15): dictation earcons + haptics. The player is
    // fire-and-forget and failure-silent; the begin feedback hangs off
    // this one state dispatch (the same dispatch that flips the glyph),
    // and the end feedback off the one delivery site in finishRecording.
    private val earconPlayer by lazy { EarconPlayer(applicationContext) }
    private var feedbackPrevState: DictState = DictState.IDLE

    /**
     * E4: maps the delivery site's own result onto the feedback outcome.
     * VERIFIED_DELIVERED requires the strict INSERTED result — the same
     * evidence bar as the DELIVERED check (an inserted-but-unconfirmed
     * cursor is held, never delivered). A manual in-app result
     * (delivery == null) finished but inserted nothing: held.
     */
    private fun earconOutcome(delivery: DeliveryResult?): TakeOutcome = when {
        delivery == null -> TakeOutcome.FINISHED_NOT_INSERTED
        delivery.result == AutoInputResult.INSERTED -> TakeOutcome.VERIFIED_DELIVERED
        delivery.result == AutoInputResult.INSERTED_CURSOR_UNCONFIRMED ||
            delivery.result == AutoInputResult.INSERTION_UNCONFIRMED ->
            TakeOutcome.INSERTED_UNCONFIRMED
        else -> TakeOutcome.COPIED_NOT_INSERTED
    }

    private fun earconSettings(): EarconSettings = EarconSettings(
        soundsEnabled = prefs.dictationSoundsEnabled,
        vibrationEnabled = prefs.dictationVibrationEnabled,
        playSoundsOnSilent = prefs.dictationSoundsOnSilent,
    )

    override fun onStateChanged(state: DictState) {
        // E3: tone + tick fire on the transition INTO RECORDING (mic
        // actually live) — the planner ignores every other transition,
        // so a tap, a PREPARING dwell and a failed start stay silent.
        earconPlayer.onStateTransition(feedbackPrevState, state, earconSettings())
        feedbackPrevState = state
        if (state == DictState.IDLE) maybePromoteDiscarded()
        if (DictationEvents.state == DictState.IDLE && !busy && !warming) scheduleIdleUnload()
        else {
            idlePolicy.beginWork()
            main.removeCallbacks(unloadIdle)
        }
        refreshBubble()
    }

    private fun scheduleIdleUnload() {
        if (destroyed || busy || warming) return
        idlePolicy.beginIdle(SystemClock.elapsedRealtime())
        main.removeCallbacks(unloadIdle)
        val remaining = idlePolicy.remainingMs(SystemClock.elapsedRealtime(), prefs.idleUnloadMinutes) ?: return
        main.postDelayed(unloadIdle, remaining)
    }

    private fun prewarm() {
        if (destroyed || warming || busy || ModelImportJob.isRunning) return
        warming = true
        idlePolicy.beginWork()
        main.removeCallbacks(unloadIdle)
        bg.execute {
            if (!destroyed && !ModelImportJob.isRunning) transcriber.ensureLoaded(prefs.modelId)
            main.post {
                warming = false
                if (!destroyed && !busy) scheduleIdleUnload()
            }
        }
    }

    private fun refreshBubble() {
        if (destroyed || !::bubbles.isInitialized) return
        val automatic = prefs.autoInputEnabled
        val show = AutoBubblePolicy.shouldShow(
            prefs.bubbleEnabled, automatic, AutoInputBridge.eligible,
            autoTargetId != null && DictationEvents.state != DictState.IDLE,
        ) && !FlowUiVisibility.isVisible
        // P0-FLICKER: the raw signal above oscillates in busy surfaces
        // (verdicts flip with the event mix, and every re-show replays
        // the arrival fade). The latch applies shows at once but makes
        // a hide persist before the window may disappear; only the
        // window is latched — capture/delivery keep the live signal.
        when (bubbleLatch.onSignal(show, SystemClock.elapsedRealtime())) {
            BubbleDisplayLatch.Action.SHOW_NOW -> {
                main.removeCallbacks(bubbleHideCheck)
                if (!bubbles.show(automatic, AutoInputBridge.keyboardTop)) {
                    // A12 (Round 15): classify BEFORE touching any
                    // preference. The pre-fix code wrote
                    // prefs.bubbleEnabled = false on ANY failure, so a
                    // transient window-add failure silently disabled
                    // the user's bubble. Now (see ShowFailurePolicy):
                    // proven permission loss (canShow() is exactly the
                    // permission check show() made first) disables —
                    // surfaced as a state, with its reason recorded —
                    // and everything else retries with backoff, then
                    // surfaces as a plain transient error, with the
                    // preference untouched either way. The permission
                    // message's way back is Pellin's own switch:
                    // turning it on runs the existing allow flow, which
                    // deep-links to ACTION_MANAGE_OVERLAY_PERMISSION.
                    val verdict = ShowFailurePolicy.decide(
                        canDrawOverlays = bubbles.canShow(),
                        consecutiveFailures = showFailureAttempts,
                    )
                    when (verdict.action) {
                        ShowFailurePolicy.Action.RETRY -> {
                            showFailureAttempts++
                            main.removeCallbacks(showFailureRetry)
                            main.postDelayed(showFailureRetry, verdict.retryDelayMs)
                        }
                        ShowFailurePolicy.Action.DISABLE_AND_SURFACE -> {
                            showFailureAttempts = 0
                            prefs.bubbleEnabled = false
                            prefs.bubbleDisabledReason = verdict.disabledReason
                            PellinQuickSettingsTileService.requestRefresh(this)
                            DictationEvents.emitError(
                                getString(R.string.bubble_off_overlay_permission_removed))
                        }
                        ShowFailurePolicy.Action.SURFACE_TRANSIENT -> {
                            showFailureAttempts = 0
                            DictationEvents.emitError(
                                getString(R.string.bubble_show_failed))
                        }
                    }
                } else {
                    showFailureAttempts = 0
                    main.removeCallbacks(showFailureRetry)
                    if (prefs.bubbleDisabledReason != null) {
                        prefs.bubbleDisabledReason = null
                    }
                    bubbles.updatePlacement(if (automatic) AutoInputBridge.keyboardTop else null)
                    if (!bubbleWasVisible) prewarm()
                }
                bubbleWasVisible = prefs.bubbleEnabled
            }
            BubbleDisplayLatch.Action.HIDE_NOW -> {
                bubbles.hide()
                bubbleWasVisible = false
            }
            BubbleDisplayLatch.Action.HOLD -> {
                bubbleLatch.pendingHideDueMs()?.let { due ->
                    main.removeCallbacks(bubbleHideCheck)
                    main.postDelayed(
                        bubbleHideCheck,
                        (due - SystemClock.elapsedRealtime()).coerceAtLeast(0),
                    )
                }
            }
        }
        maybeStop()
    }

    private fun clearAutoTarget() {
        val target = autoTargetId ?: return
        autoTargetId = null
        if (Looper.myLooper() == Looper.getMainLooper()) AutoInputBridge.clearTarget(target)
        else main.post { AutoInputBridge.clearTarget(target) }
    }

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        transcriber = Transcriber(applicationContext)
        // wC: forward phrases decoded mid-take to the preview bus only.
        // This callback is the whole connection between the recognizer
        // and the preview — it writes nothing back, and finishRecording
        // below never reads DictationEvents.livePreview, so preview text
        // cannot reach delivery, formatting or history.
        transcriber.onLiveSegmentDecoded = { segment ->
            if (LivePreviewGate.shouldForward(destroyed, livePreviewTakeEnabled, activeStreamEnabled)) {
                DictationEvents.emitLivePreviewSegment(segment)
            }
        }
        history = HistoryStore(applicationContext)
        prefs = Prefs(applicationContext)
        bubbles = BubbleManager(applicationContext)
        bubbles.onPause = { setCapturePaused(true) }
        bubbles.onResume = { setCapturePaused(false) }
        notifications =
            applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        DictationEvents.register(this)
        AutoInputBridge.addListener(autoInputChanged)
        FlowUiVisibility.addListener(flowVisibilityChanged)
        notifications.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel),
                NotificationManager.IMPORTANCE_LOW,
            ),
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 2.3.20: a service start is an automatic-update-check trigger.
        // The persisted ~20 h throttle inside decides whether a check
        // actually runs; a find announces by notification only (there
        // is no UI here). Inert in the Play flavour.
        UpdateAutoCheck.onServiceStart(this)
        when (intent?.action) {
            ACTION_START -> handleStart(intent.getLongExtra(EXTRA_AUTO_TARGET, 0L).takeIf { it != 0L })
            ACTION_REFRESH_AUTO_BUBBLE -> {
                val recording = DictationEvents.state == DictState.RECORDING
                foreground(getString(if (recording) R.string.notif_recording else R.string.notif_ready, Brand.NAME), mic = recording)
                refreshBubble()
            }
            ACTION_STOP -> handleStop()
            ACTION_CANCEL -> handleCancel()
            ACTION_DISCARD -> handleDiscard()
            ACTION_RESTORE_DISCARD -> handleRestoreDiscard()
            ACTION_EXTEND_DISCARD_UNDO -> extendDiscardUndo()
            ACTION_PAUSE -> setCapturePaused(true)
            ACTION_RESUME -> setCapturePaused(false)
            ACTION_SET_BUBBLE -> handleSetBubble(
                intent.getBooleanExtra(EXTRA_BUBBLE_ENABLED, false),
            )
            ACTION_AUTO_START_IDLE -> {
                // ADR-005: boot/update/accessibility revival preserves any active recording/decode
                // FGS type and notification, and only runs idle specialUse when truly IDLE.
                val state = DictationEvents.state
                val recording = state == DictState.RECORDING
                val title = when (state) {
                    DictState.RECORDING -> getString(R.string.notif_recording, Brand.NAME)
                    DictState.PREPARING -> getString(R.string.notif_preparing)
                    DictState.TRANSCRIBING -> getString(R.string.notif_working)
                    DictState.DISCARDING -> getString(R.string.notif_discarding)
                    DictState.IDLE -> getString(R.string.notif_ready, Brand.NAME)
                }
                foreground(title, mic = recording)
                refreshBubble()
                if (state == DictState.IDLE) {
                    if (!prefs.bubbleEnabled && !busy && !warming) {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    } else {
                        maybeStop()
                    }
                }
            }
            else -> {
                // Process restart with a null intent: restore the bubble if
                // it was enabled, otherwise stop. Idle foreground type only.
                foreground(getString(R.string.notif_ready, Brand.NAME))
                refreshBubble()
                maybeStop()
            }
        }
        // With no bubble there is nothing to restore after a kill; a sticky
        // restart would only spin up a mic-type service from the background.
        return if (prefs.bubbleEnabled) START_STICKY else START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        // ADR-005: swiping Pellin from Recents must never kill an enabled floating capsule.
        PellinServiceReviver.onTaskRemoved(applicationContext)
    }

    override fun onDestroy() {
        isRunning = false
        destroyed = true
        activeTakeId = 0
        DictationEvents.unregister(this)
        AutoInputBridge.removeListener(autoInputChanged)
        FlowUiVisibility.removeListener(flowVisibilityChanged)
        clearAutoTarget()
        synchronized(discardSlots) {
            discardSlots.clearAll()
            discardedAudio.clear()
        }
        main.removeCallbacks(discardExpiry)
        main.removeCallbacks(unloadIdle)
        main.removeCallbacks(bubbleHideCheck)
        main.removeCallbacks(showFailureRetry)
        bubbleLatch.reset()
        idlePolicy.beginWork()
        val cap = capture
        capture = null
        cap?.requestStop()
        bubbles.hide()
        // Never join AudioRecord or wait for the recognizer lock on the main thread.
        // Serial executor runs cleanup after any in-flight transcription returns.
        bg.execute {
            try { cap?.stop() } catch (_: Exception) {}
            transcriber.release()
        }
        bg.shutdown()
        DictationEvents.emitState(DictState.IDLE)
        super.onDestroy()
    }

    private fun handleStart(targetId: Long?) {
        if (destroyed || busy || DictationEvents.state != DictState.IDLE) {
            targetId?.let { AutoInputBridge.clearTarget(it) }
            return
        }
        if (ModelImportJob.isRunning) {
            targetId?.let { AutoInputBridge.clearTarget(it) }
            foreground(getString(R.string.notif_ready, Brand.NAME))
            DictationEvents.emitError("Finish installing the speech model before recording.")
            maybeStop()
            return
        }
        autoTargetId = targetId
        val takeId = ++takeSequence
        activeTakeId = takeId
        // wC: a fresh take starts with an empty preview, gated by the
        // toggle as it stands now.
        livePreviewTakeEnabled = prefs.livePreviewEnabled
        DictationEvents.beginLivePreview(livePreviewTakeEnabled)
        // BUG-15: mark the take in progress before capture starts; every
        // normal terminal path below clears it, so a mark left standing
        // means the process died mid-take (see TakeInProgressMarker).
        TakeInProgressMarker.markStarted(applicationContext)
        armSilenceTracker()
        busy = true
        idlePolicy.beginWork()
        main.removeCallbacks(unloadIdle)
        stopRequested = false
        cancelRequested = false
        discardRequested = false
        // Must become foreground promptly after startForegroundService().
        // Idle type: the mic type comes later, once capture actually starts.
        DictationEvents.emitState(DictState.PREPARING)
        foreground(getString(R.string.notif_preparing))
        bg.execute {
            if (stopRequested || destroyed) {
                abortPrepare()
                return@execute
            }
            if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                fail(getString(R.string.need_mic_permission))
                return@execute
            }
            if (stopRequested || destroyed) {
                abortPrepare()
                return@execute
            }
            // Mic pre-warm (Batch D, I-084): this take is armed — the user
            // explicitly started it and we are in PREPARING — so open the
            // microphone now, ahead of the model load, and roll the ~1 s
            // pre-roll that beginTake() prepends when recording commits.
            // The mic is held only inside this armed window (PREPARING →
            // the take's end); it never opens on field focus or bubble
            // display alone. A failed warm falls back to the cold start
            // below, byte-identical to before.
            val newCap = newCapture(takeId)
            capture = newCap
            val warmed = newCap.warmUp()
            if (!transcriber.ensureLoaded(prefs.modelId)) {
                // D3-02: a cancel that landed during the load takes the
                // same silent abort as every sibling branch — the load
                // error is only for a load the user is still waiting on.
                // abortPrepare() stops the warmed capture itself.
                if (stopRequested || destroyed) {
                    abortPrepare()
                    return@execute
                }
                capture = null
                try { newCap.stop() } catch (_: Exception) {}
                fail(transcriber.lastError ?: "The speech model could not load. Try again, or choose another model in Settings.")
                return@execute
            }
            if (stopRequested || destroyed) {
                abortPrepare()
                return@execute
            }
            // Parakeet can decode completed pause-separated phrases during capture.
            // Other models keep their existing whole-take path.
            val incremental = transcriber.beginUtterance()
            activeStreamEnabled = incremental
            // Set the foreground-service microphone type before AudioRecord starts.
            try {
                foreground(getString(R.string.notif_recording, Brand.NAME), mic = true)
            } catch (e: Exception) {
                capture = null
                try { newCap.stop() } catch (_: Exception) {}
                // D5 (Round 15, Stream D §1): name the failure's cause.
                val diagnosis = MicStartFailure.classify(
                    MicStartFailure.Site.SERVICE_TYPE, null,
                    micPermissionGranted(), startedFromBackground = autoTargetId != null,
                )
                noteBackgroundStartRefused(diagnosis)
                fail(diagnosis.message)
                return@execute
            }
            if (warmed) {
                // The pre-roll reaches the recognizer as the take's first
                // chunk (beginTake), ahead of every live chunk.
                newCap.beginTake()
            } else if (!newCap.start()) {
                capture = null
                foreground(getString(R.string.notif_ready, Brand.NAME))
                fail(
                    MicStartFailure.classify(
                        MicStartFailure.Site.CAPTURE, newCap.lastError,
                        micPermissionGranted(), startedFromBackground = autoTargetId != null,
                    ).message,
                )
                return@execute
            }
            if (stopRequested || destroyed) {
                try { newCap.stop() } catch (_: Exception) {}
                capture = null
                foreground(getString(R.string.notif_ready, Brand.NAME))
                abortPrepare()
                return@execute
            }
            // Commit RECORDING on main. This serializes capture failures and
            // release requests that arrive while the state is still PREPARING.
            main.post {
                if (destroyed || capture !== newCap) return@post
                updateNotification(getString(R.string.notif_recording, Brand.NAME))
                DictationEvents.emitState(DictState.RECORDING)
                if (stopRequested) {
                    when {
                        discardRequested -> handleDiscard()
                        cancelRequested -> handleCancel()
                        else -> handleStop()
                    }
                }
            }
        }
    }

    private fun handleStop() {
        when (DictationEvents.state) {
            DictState.RECORDING -> {
                val stoppedAt = SystemClock.elapsedRealtime()
                val takeId = activeTakeId
                // OWN-1: snapshot the ending attribution with the take.
                val endedByAutoStop = stopByAutoStop
                stopByAutoStop = false
                // Let the in-flight phrase finish, but skip queued feed jobs. The
                // finalizer reconciles their unprocessed suffix from the full take.
                activeTakeId = 0
                val cap = capture
                cap?.requestStop()
                capture = null
                DictationEvents.emitState(DictState.TRANSCRIBING)
                updateNotification(getString(R.string.notif_working))
                stopRequested = false
                cancelRequested = false
                discardRequested = false
                bg.execute { finishRecording(cap, takeId, stoppedAt, endedByAutoStop) }
            }
            // Released during model load: the bg block aborts before capture.
            DictState.PREPARING -> stopRequested = true
            DictState.TRANSCRIBING, DictState.DISCARDING, DictState.IDLE -> Unit
        }
    }

    /**
     * Arms a fresh auto-stop clock for the take that is starting, from
     * the settings as they stand now; while the setting is off there is
     * no clock and frames are never fed. Called on the main thread from
     * both take-start paths (a fresh start and a restored discard).
     */
    private fun armSilenceTracker() {
        // OWN-1: a fresh take starts unattributed; only the tracker's own
        // firing block may set the flag for this take.
        stopByAutoStop = false
        // C11: a fresh take has heard nothing yet.
        takeHadSpeechFrame = false
        silenceTracker = if (prefs.autoStopSilenceEnabled) {
            SilenceTracker(prefs.autoStopSilenceSeconds * 1000L).also {
                it.reset(SystemClock.elapsedRealtime())
            }
        } else {
            null
        }
    }

    private fun setCapturePaused(paused: Boolean) {
        if (DictationEvents.state != DictState.RECORDING) return
        val cap = capture ?: return
        if (!paused) {
            // Resuming restarts the silence run: while paused the mic was
            // closed and no frames were fed, so the tracker could not
            // fire — and the pause itself must not count as quiet time
            // once frames flow again.
            silenceTracker?.restartSilence(SystemClock.elapsedRealtime())
        }
        cap.setPaused(paused)
        DictationEvents.emitPaused(paused)
        if (paused) DictationEvents.emitQuiet(false)
        updateNotification(getString(if (paused) R.string.bubble_paused else R.string.notif_recording, Brand.NAME))
    }

    private fun handleCancel() {
        when (DictationEvents.state) {
            DictState.RECORDING -> {
                // Block Finish/repeated Discard while microphone cleanup runs.
                DictationEvents.emitState(DictState.DISCARDING)
                updateNotification(getString(R.string.notif_discarding))
                // Discard the partial utterance (no transcription).
                val cap = capture
                capture = null
                activeTakeId = 0
                cap?.requestStop()
                stopRequested = false
                cancelRequested = false
                discardRequested = false
                bg.execute {
                    try {
                        cap?.stop()
                    } catch (_: Exception) {
                    }
                    transcriber.cancelUtterance()
                    clearAutoTarget()
                    // BUG-15: cancel is a normal terminal path — clear
                    // the in-progress marker.
                    TakeInProgressMarker.clear(applicationContext)
                    busy = false
                    if (destroyed) return@execute
                    DictationEvents.emitState(DictState.IDLE)
                    foreground(getString(R.string.notif_ready, Brand.NAME))
                    updateNotification(getString(R.string.notif_ready, Brand.NAME))
                    maybeStop()
                }
            }
            // Cancelled during model load: the bg block aborts silently,
            // which discards (there is nothing to transcribe yet).
            DictState.PREPARING -> {
                stopRequested = true
                cancelRequested = true
            }
            // Native decoding is not interruptible; commands are only offered
            // while preparing/recording. Stale notification commands are harmless.
            DictState.TRANSCRIBING, DictState.DISCARDING, DictState.IDLE -> Unit
        }
    }

    /** Builds capture with the standard level/status/error wiring for one take. */
    private fun newCapture(
        takeId: Long,
        seedPcm: ShortArray? = null,
        startPaused: Boolean = false,
    ): AudioCapture {
        lateinit var cap: AudioCapture
        cap = AudioCapture(
            onLevel = DictationEvents::emitLevel,
            boostQuietVoice = prefs.boostQuietVoice,
            onAudioStatus = { status -> main.post {
                if (!destroyed && capture === cap && DictationEvents.state == DictState.RECORDING && !cap.isPaused) {
                    DictationEvents.emitAudioStatus(status)
                }
            } },
            onQuiet = { quiet -> main.post {
                if (!destroyed && capture === cap && DictationEvents.state == DictState.RECORDING) {
                    DictationEvents.emitQuiet(quiet && !cap.isPaused)
                }
            } },
            // Silence auto-stop: AudioCapture calls this on its capture
            // thread for every accepted live frame (never for warm or
            // paused frames — pausing closes the mic, so a paused take
            // cannot fire). isSpeech is the monitor's own per-frame
            // verdict: the frame was not quiet by its db < -47 floor.
            // Frames count only while this capture is the live one and
            // the take is RECORDING and unpaused. On firing, the stop
            // goes through handleStop() — the same path as a Finish tap
            // or the notification's Finish action.
            onSpeechFrame = { isSpeech ->
                // C11 (Round 15, Stream C): per-take speech presence for
                // the empty-take safeguard — set on any speech frame of
                // the live take; reset where each take starts.
                if (isSpeech) takeHadSpeechFrame = true
                val tracker = silenceTracker
                if (tracker != null && !destroyed && capture === cap &&
                    DictationEvents.state == DictState.RECORDING && !cap.isPaused &&
                    tracker.onFrame(isSpeech, SystemClock.elapsedRealtime())
                ) {
                    main.post {
                        if (!destroyed && capture === cap &&
                            DictationEvents.state == DictState.RECORDING && !cap.isPaused
                        ) {
                            // OWN-1: attribute this ending to the auto-stop;
                            // handleStop snapshots the flag for the save.
                            stopByAutoStop = true
                            handleStop()
                        }
                    }
                }
                Unit
            },
            onCapReached = { main.post {
                if (!destroyed) {
                    // D3-07: the cap is a stop the user did not choose —
                    // say so before the take transcribes as if finished.
                    Toast.makeText(applicationContext, "Recording stopped at the 5-minute limit.", Toast.LENGTH_LONG).show()
                    handleStop()
                }
            } },
            onError = { message -> main.post {
                if (!destroyed) handleCaptureError(cap, message)
            } },
            // Streaming is gated by [activeStreamEnabled], not by whether
            // this lambda exists: a warmed capture (I-084) is built before
            // beginUtterance() decides, and its pre-roll chunk must reach
            // the same seam as every live chunk once the take begins.
            onSamples = { samples ->
                if (!destroyed && activeTakeId == takeId && activeStreamEnabled) runCatching {
                    bg.execute {
                        if (!destroyed && activeTakeId == takeId && activeStreamEnabled) {
                            transcriber.acceptUtteranceAudio(FloatArray(samples.size) { samples[it] / 32768.0f })
                        }
                    }
                }
                Unit
            },
            debugAudioFile = if (BuildConfig.DEBUG) {
                java.io.File(filesDir, "debug-audio-source.wav")
            } else null,
            seedPcm = seedPcm,
            startPaused = startPaused,
        )
        return cap
    }

    /**
     * Explicit Discard: like cancel, but the take's audio is kept in memory for the
     * Undo interval so it can be restored paused. Accidental-drag cancels keep using
     * [handleCancel] and delete at once.
     */
    private fun handleDiscard() {
        when (DictationEvents.state) {
            DictState.RECORDING -> {
                DictationEvents.emitState(DictState.DISCARDING)
                updateNotification(getString(R.string.notif_discarding))
                val cap = capture
                capture = null
                activeTakeId = 0
                cap?.requestStop()
                stopRequested = false
                cancelRequested = false
                discardRequested = false
                
                bg.execute {
                    val pcm = try { cap?.stopPcm() ?: ShortArray(0) } catch (_: Exception) { ShortArray(0) }
                    transcriber.cancelUtterance()
                    clearAutoTarget()
                    // BUG-15: discard is a normal terminal path — clear
                    // the in-progress marker. (A later Undo restore is a
                    // new take and marks itself again at its start.)
                    TakeInProgressMarker.clear(applicationContext)
                    busy = false
                    if (destroyed) return@execute
                    if (pcm.size >= MIN_SAMPLES) retainDiscarded(pcm)
                    DictationEvents.emitState(DictState.IDLE)
                    foreground(getString(R.string.notif_ready, Brand.NAME))
                    updateNotification(getString(R.string.notif_ready, Brand.NAME))
                    maybeStop()
                }
            }
            DictState.PREPARING -> {
                stopRequested = true
                cancelRequested = true
                discardRequested = true
            }
            DictState.TRANSCRIBING, DictState.DISCARDING, DictState.IDLE -> Unit
        }
    }

    private fun retainDiscarded(pcm: ShortArray) {
        synchronized(discardSlots) {
            val id = ++discardSequence
            discardedAudio[id] = pcm
            discardSlots.offer(id)?.let { dropped -> discardedAudio.remove(dropped) }
            if (discardSlots.active == id) scheduleDiscardExpiryLocked()
        }
    }

    /** Caller must hold the discardSlots monitor. */
    private fun scheduleDiscardExpiryLocked() {
        main.removeCallbacks(discardExpiry)
        if (discardSlots.active == null) {
            DictationEvents.emitDiscardUndoChanged(0L)
            return
        }
        val windowMs = UndoTiming.recommendedWindowMs(applicationContext)
        DictationEvents.emitDiscardUndoChanged(SystemClock.uptimeMillis() + windowMs)
        main.postDelayed(discardExpiry, windowMs)
    }

    private fun expireActiveDiscard() {
        synchronized(discardSlots) {
            val expired = discardSlots.expireActive() ?: return
            discardedAudio.remove(expired)
            if (DictationEvents.state == DictState.IDLE) discardSlots.promoteIfFree()
            scheduleDiscardExpiryLocked()
        }
    }

    private fun maybePromoteDiscarded() {
        synchronized(discardSlots) {
            if (discardSlots.promoteIfFree() != null) scheduleDiscardExpiryLocked()
        }
    }

    /** The chip is being read (accessibility focus): restart its window. */
    private fun extendDiscardUndo() {
        synchronized(discardSlots) {
            if (discardSlots.active != null) scheduleDiscardExpiryLocked()
        }
    }

    /**
     * Undoes a discard: the kept audio becomes a take again, paused and never live.
     * In automatic mode the target field is captured afresh at restore time, so a
     * later Done can only insert into the field as it stands now; the discard-time
     * target is never reused.
     */
    private fun handleRestoreDiscard() {
        if (destroyed || busy || DictationEvents.state != DictState.IDLE) return
        val pcm: ShortArray
        synchronized(discardSlots) {
            val id = discardSlots.takeActiveForRestore() ?: return
            main.removeCallbacks(discardExpiry)
            pcm = discardedAudio.remove(id) ?: run {
                DictationEvents.emitDiscardUndoChanged(0L)
                return
            }
            DictationEvents.emitDiscardUndoChanged(0L)
        }
        autoTargetId = if (prefs.autoInputEnabled) AutoInputBridge.captureTarget() else null
        val takeId = ++takeSequence
        activeTakeId = takeId
        // wC: a restored take never streams (see below), so it gets no
        // live preview even on the incremental model.
        livePreviewTakeEnabled = false
        DictationEvents.beginLivePreview(false)
        // BUG-15: a restored discard is a take again — mark it like a
        // fresh start (its terminal paths clear it the same way).
        TakeInProgressMarker.markStarted(applicationContext)
        armSilenceTracker()
        busy = true
        idlePolicy.beginWork()
        main.removeCallbacks(unloadIdle)
        stopRequested = false
        cancelRequested = false
        discardRequested = false
        
        DictationEvents.emitState(DictState.PREPARING)
        foreground(getString(R.string.notif_preparing))
        // A restored take never streams and never warms (Batch A contract):
        // streaming stays off for the whole take.
        activeStreamEnabled = false
        bg.execute {
            fun failKeepingTake(message: String) {
                retainDiscarded(pcm)
                fail(message)
            }
            if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                failKeepingTake(getString(R.string.need_mic_permission))
                return@execute
            }
            if (!transcriber.ensureLoaded(prefs.modelId)) {
                // D3-02: same gate as the normal prepare path — a cancel
                // that landed during the load aborts silently instead of
                // surfacing the load error. The discarded take is kept
                // (re-retained) exactly as failKeepingTake would keep it;
                // no capture exists yet on this path, so abortPrepare()'s
                // cleanup is just the silent idle tail.
                if (stopRequested) {
                    retainDiscarded(pcm)
                    abortPrepare()
                    return@execute
                }
                failKeepingTake(transcriber.lastError ?: "The speech model could not load. Try again, or choose another model in Settings.")
                return@execute
            }
            // A seeded take never runs the incremental path: AudioCapture
            // preloads the seed into the retained take but streams only the
            // post-restore speech, so an incremental session would be fed
            // the suffix and reconcile by count into re-ordered, duplicated
            // audio. With no session started, finishUtterance takes the
            // batch path over the full capture (seed first, in order).
            transcriber.cancelUtterance()
            try {
                foreground(getString(R.string.notif_recording, Brand.NAME), mic = true)
            } catch (e: Exception) {
                // D5 (Round 15, Stream D §1): name the failure's cause.
                val diagnosis = MicStartFailure.classify(
                    MicStartFailure.Site.SERVICE_TYPE, null,
                    micPermissionGranted(), startedFromBackground = autoTargetId != null,
                )
                noteBackgroundStartRefused(diagnosis)
                failKeepingTake(diagnosis.message)
                return@execute
            }
            val newCap = newCapture(takeId, seedPcm = pcm, startPaused = true)
            capture = newCap
            if (!newCap.start()) {
                capture = null
                foreground(getString(R.string.notif_ready, Brand.NAME))
                failKeepingTake(
                    MicStartFailure.classify(
                        MicStartFailure.Site.CAPTURE, newCap.lastError,
                        micPermissionGranted(), startedFromBackground = autoTargetId != null,
                    ).message,
                )
                return@execute
            }
            main.post {
                if (destroyed || capture !== newCap) return@post
                DictationEvents.emitState(DictState.RECORDING)
                newCap.setPaused(true)
                DictationEvents.emitPaused(true)
                updateNotification(getString(R.string.bubble_paused))
                if (stopRequested) {
                    when {
                        discardRequested -> handleDiscard()
                        cancelRequested -> handleCancel()
                        else -> handleStop()
                    }
                }
            }
        }
    }

    /** Stop path tail on [bg]. History is saved only after text has been delivered. */
    private fun finishRecording(cap: AudioCapture?, takeId: Long, stoppedAt: Long, endedByAutoStop: Boolean = false) {
        val workerStartedAt = SystemClock.elapsedRealtime()
        val samples = try {
            cap?.stop() ?: FloatArray(0)
        } catch (e: Exception) {
            fail("Could not stop the microphone. Try again.")
            return
        }
        val audioReadyAt = SystemClock.elapsedRealtime()
        // Mic pre-roll this take actually began with (I-084); 0 when the
        // warm did not happen or had nothing to give.
        val preRollMs = cap?.preRollDurationMs ?: 0L
        if (destroyed) return
        foreground(getString(R.string.notif_working))
        val durationMs = cap?.capturedDurationMs ?: 0L
        if (samples.size < MIN_SAMPLES) {
            fail("Recording too short. Speak for a little longer, then finish.")
            return
        }
        // "Only my voice" gate: the one point every take passes before any
        // recognizer runs. It sits ahead of finishUtterance/transcribe, so
        // incremental decoding and the whole-take fallback behind them are
        // gated identically — a rejected take cannot return via a retry.
        if (!passesVoiceGate(samples)) {
            dropRejectedTake()
            return
        }
        try {
            // C11 (Round 15, Stream C): the empty-take safeguard — a
            // speech-bearing take whose first decode comes back empty is
            // decoded once more. The voice gate above stays ahead of it:
            // a rejected take never reaches this point.
            val rawText = EmptyTakeSafeguardPolicy.transcribe(
                audioHadSpeechLevels = takeHadSpeechFrame,
                decode = { transcriber.finishUtterance(samples) },
                onSafeguardFired = {
                    // The firing is recorded so its rate is measurable.
                    // (Integration choice: a log line, not C's emitError
                    // placeholder — a recovered take must not surface an
                    // error message for an error the user never saw.)
                    android.util.Log.i(
                        "PellinDictation",
                        "Empty-take safeguard fired: speech-bearing take decoded empty once; re-decoding.",
                    )
                },
            )
            if (activeTakeId == takeId) activeTakeId = 0
            val recognizedAt = SystemClock.elapsedRealtime()
            val vocabulary = runCatching { VocabularyStore(applicationContext).load() }.getOrElse {
                DictationEvents.emitError("Vocabulary could not be read. Your transcript is available without vocabulary corrections.")
                emptyList()
            }
            val snippets = runCatching { SnippetStore(applicationContext).load() }.getOrElse { emptyList() }
            if (destroyed) return
            if (rawText.isBlank() || NonSpeechArtifacts.isArtifactOnly(rawText)) {
                // C9 (Round 15): an artifact-only take ("[ Silence ]",
                // F-07) is a silent take — same path as blank output:
                // never delivered, never saved, never counted.
                fail("No speech was recognized. The recording was not kept. Record again and speak a little louder.") // COPY-11
                return
            }
            val settings = prefs.pipelineSettings
            val saveHistory = prefs.historyEnabled
            val modelId = transcriber.currentModelId ?: prefs.modelId
            main.post {
                if (!destroyed) {
                    val target = autoTargetId
                    // Resolve the actual destination after recognition. A field/app switch
                    // changes both formatting and insertion; no focus is ever restored.
                    val (text, delivery) = if (target != null) {
                        AutoInputDelivery.deliverFormatted(applicationContext, target, rawText, vocabulary, settings, snippets)
                    } else {
                        FormattingPipeline.run(rawText, vocabulary, settings, null, snippets).text to null
                    }
                    val processedAt = SystemClock.elapsedRealtime()
                    DictationEvents.originalResult = text to rawText
                    // E4/E7: end tone (+ delivery tick) from the same
                    // verified evidence as the DELIVERED check. Discard
                    // and failure paths never reach this site: silence.
                    earconPlayer.onOutcome(earconOutcome(delivery), earconSettings())
                    if (delivery == null) {
                        DictationEvents.emitResult(text, durationMs) { !destroyed }
                    } else {
                        DictationEvents.emitAutoResult(text, durationMs, delivery.inserted)
                        // COPY-7: a cursor-unconfirmed insert gets its own
                        // chip wording and no delivered check on the bubble.
                        if (delivery.result == AutoInputResult.INSERTED_CURSOR_UNCONFIRMED) {
                            DictationEvents.emitAutoResultCursorUnconfirmed(text, durationMs)
                        }
                        // C6 (Round 15, Stream C): a copied outcome gets
                        // the durable chip, not just the toast below.
                        if (delivery.copied) {
                            DictationEvents.emitAutoResultCopied(text, durationMs, delivery.reason)
                        }
                        clearAutoTarget()
                        if (delivery.result != AutoInputResult.INSERTED) {
                            Toast.makeText(applicationContext, delivery.message, Toast.LENGTH_LONG).show()
                        }
                    }
                    val timing = StopToTextTiming(stoppedAt, workerStartedAt, audioReadyAt,
                        recognizedAt, processedAt, SystemClock.elapsedRealtime())
                    // Ready again as soon as the text is delivered. The history
                    // save below rewrites the whole history file (hundreds of ms
                    // at the 200-entry cap); holding TRANSCRIBING for it left the
                    // bubble reading "Transcribing…" and ignoring taps after the
                    // words were already on screen. It still runs only after
                    // delivery, so writes cannot delay typing or block the open
                    // editor's history lookup, and announces itself when done.
                    // BUG-15: the take finished and its text was delivered
                    // — clear the in-progress marker. (The 5-minute cap
                    // ends here too, through handleStop.)
                    TakeInProgressMarker.clear(applicationContext)
                    busy = false
                    DictationEvents.emitState(DictState.IDLE)
                    foreground(getString(R.string.notif_ready, Brand.NAME))
                    maybeStop()
                    bg.execute {
                        val historyStartedAt = SystemClock.elapsedRealtime()
                        val saved = if (saveHistory) runCatching {
                            // I-082: an automatic delivery that did not insert
                            // is flagged on its history entry; in-app results
                            // (delivery == null) were never an insertion.
                            // SEED-11: with "Keep the original words
                            // too" off, the new entry stores no original
                            // text; entries already saved keep theirs.
                            history.add(text, durationMs, modelId,
                                if (prefs.historyKeepOriginalText) rawText else "",
                                notInserted = delivery != null && !delivery.inserted,
                                // C7 (Round 15): the not-inserted reason
                                // in plain words, same as the chip's.
                                notInsertedReason = delivery?.takeIf { !it.inserted }?.reason
                                    ?.let { CopiedReasonWords.text(it) },
                                // OWN-1: an auto-stopped take says so in History.
                                endedByAutoStop = endedByAutoStop,
                                // I-086: record the detected language only
                                // when the opt-in Auto setting actually ran.
                                detectedLanguage = ModelCatalog.spec(modelId)?.let {
                                    LanguagePolicy.detectedToRecord(
                                        prefs.languageForModel(modelId), it, transcriber.lastDetectedLanguage,
                                    )
                                })
                        }.onFailure {
                            DictationEvents.emitError("Text is ready, but history could not be saved. Copy or export it.")
                        }.getOrNull() else null
                        prefs.lastDictationTiming = timing.describe(SystemClock.elapsedRealtime() - historyStartedAt) +
                            if (preRollMs > 0) "\nMic pre-roll: $preRollMs ms of warm audio prepended" else ""
                        if (saved != null) {
                            // D3-03: the retention sweep also runs after a
                            // service-side save — this block is where every
                            // bubble dictation is saved, and a bubble-only
                            // user may not cold-open Main (the app-start
                            // sweep) for a long time. Keep forever never
                            // reaches the store; a later Main/Settings sweep
                            // then finds nothing left to report.
                            val retention = HistoryRetention.fromDays(prefs.historyRetentionDays)
                            if (retention != HistoryRetention.FOREVER) {
                                val deleted = runCatching {
                                    HistoryRetentionSweep.sweep(history, retention, System.currentTimeMillis()) {
                                        HistoryAudioFiles.deleteFor(filesDir, it)
                                    }
                                }.getOrDefault(0)
                                if (deleted > 0) main.post {
                                    if (!destroyed) Toast.makeText(
                                        applicationContext,
                                        if (deleted == 1) "Deleted 1 old dictation (history is kept for ${retention.label})."
                                        else "Deleted $deleted old dictations (history is kept for ${retention.label}).",
                                        Toast.LENGTH_LONG,
                                    ).show()
                                }
                            }
                            main.post {
                                if (!destroyed) DictationEvents.emitHistorySaved(text, saved.id)
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            fail("Transcription failed. The recording was not kept. Record again to try again.") // COPY-11
        }
    }

    /**
     * "Only my voice" decision for one finished take, on [bg]. Fail-open by
     * construction (see VoiceGate): setting off, no enrolled profile, a
     * profile from another verifier, a short take, an uncertain verdict or
     * any verifier failure all return true. The whole take is judged as one
     * segment — a deliberate v1 choice: per-phrase verdicts would need the
     * recognizer's VAD segments, which only the Parakeet path has, and the
     * gate must behave identically for every model. The cost is that a take
     * mixing the user and a bystander is judged as a whole (and, with the
     * lenient thresholds, transcribed); separating mixed speech is future
     * work, not something a speaker check alone can do.
     */
    private fun passesVoiceGate(samples: FloatArray): Boolean {
        if (!prefs.onlyMyVoice) return true
        val profile = try {
            voiceVerifier.enrolledProfile(applicationContext)
        } catch (_: Throwable) {
            // A broken profile read must never block dictation.
            null
        }
        return try {
            VoiceGate.shouldTranscribeTake(
                enabled = true,
                profile = profile,
                verifier = voiceVerifier,
                samples = samples,
            ) { enrolled ->
                voiceVerifier.verify(applicationContext, enrolled, samples, 16000)
            }
        } catch (_: Throwable) {
            // Fail open: verification trouble (including a future verifier's
            // JNI errors) never eats the user's dictation.
            true
        }
    }

    /**
     * Voice-gate rejection tail on [bg]: the same cleanup as [fail], but
     * silent — no error, no toast, no history entry, nothing inserted. The
     * take is simply not transcribed, which is the feature working as
     * promised; a log line (verifier id only, never audio or text) keeps the
     * drop diagnosable during on-device testing.
     */
    private fun dropRejectedTake() {
        Log.i("FlowVoiceGate", "Take not transcribed: Only my voice (verifier=${voiceVerifier.id})")
        activeTakeId = 0
        // BUG-15: the gate's drop is a normal terminal path, not an
        // interruption — clear the in-progress marker.
        TakeInProgressMarker.clear(applicationContext)
        transcriber.cancelUtterance()
        clearAutoTarget()
        stopRequested = false
        cancelRequested = false
        discardRequested = false
        busy = false
        if (destroyed) return
        DictationEvents.emitState(DictState.IDLE)
        foreground(getString(R.string.notif_ready, Brand.NAME))
        maybeStop()
    }

    /** User stopped during PREPARING: silent return to idle. Runs on [bg]. */
    private fun abortPrepare() {
        activeTakeId = 0
        // BUG-15: a prepare-time stop/cancel/discard ends the take
        // normally — clear the in-progress marker.
        TakeInProgressMarker.clear(applicationContext)
        activeStreamEnabled = false
        // A warmed capture (I-084) may already hold the microphone here;
        // stopping it discards the pre-roll — an aborted take keeps nothing.
        val cap = capture
        capture = null
        if (cap != null) {
            try { cap.stop() } catch (_: Exception) {}
        }
        transcriber.cancelUtterance()
        clearAutoTarget()
        stopRequested = false
        cancelRequested = false
        discardRequested = false
        busy = false
        if (destroyed) return
        DictationEvents.emitState(DictState.IDLE)
        foreground(getString(R.string.notif_ready, Brand.NAME))
        maybeStop()
    }

    private fun handleSetBubble(enabled: Boolean) {
        prefs.bubbleEnabled = enabled
        // A12: turning the bubble back on clears the recorded reason
        // for the app-side disable — the user has answered it.
        if (enabled) prefs.bubbleDisabledReason = null
        val recording = DictationEvents.state == DictState.RECORDING
        foreground(
            getString(if (recording) R.string.notif_recording else R.string.notif_ready, Brand.NAME),
            mic = recording,
        )
        refreshBubble()
        updateNotification(getString(
            if (DictationEvents.state == DictState.RECORDING) R.string.notif_recording
            else R.string.notif_ready,
            Brand.NAME,
        ))
        PellinQuickSettingsTileService.requestRefresh(this)
        maybeStop()
    }

    private fun handleCaptureError(cap: AudioCapture, message: String) {
        if (capture !== cap) return
        capture = null
        activeTakeId = 0
        cap.requestStop()
        if (DictationEvents.state != DictState.RECORDING &&
            DictationEvents.state != DictState.PREPARING
        ) return
        DictationEvents.emitState(DictState.TRANSCRIBING)
        foreground(getString(R.string.notif_working))
        bg.execute {
            try { cap.stop() } catch (_: Exception) {}
            transcriber.cancelUtterance()
            fail(message)
        }
    }

    /** D5 (Round 15, Stream D §1): the mic permission as it stands at the moment of failure. */
    private fun micPermissionGranted(): Boolean =
        checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED

    /**
     * D5 (Round 15, Stream D §1): records a background-start refusal
     * against the running version, in the update-experience prefs file,
     * so D4's post-update self-check can tell a cure from a plain pass.
     * The key literal is UpdateExperienceState's
     * KEY_BACKGROUND_START_REFUSED_VERSION — keep the two in step.
     */
    private fun noteBackgroundStartRefused(diagnosis: MicStartFailure.Diagnosis) {
        if (diagnosis.cause != MicStartFailure.Cause.BACKGROUND_START_REFUSED) return
        val version = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrNull() ?: return
        getSharedPreferences(UpdatedNoticePolicy.PREFS_FILE, android.content.Context.MODE_PRIVATE)
            .edit()
            .putString("update_exp_background_refused_version", version)
            .apply()
    }

    /** Reports a failure and returns the service to idle. Runs on [bg]. */
    private fun fail(message: String) {
        activeTakeId = 0
        // BUG-15: every error ending goes through here (too short, no
        // speech, transcription failure, mic/model errors, capture
        // errors, the 5-minute cap's failed finish) — the take ended,
        // so clear the in-progress marker.
        TakeInProgressMarker.clear(applicationContext)
        transcriber.cancelUtterance()
        val automatic = autoTargetId != null
        clearAutoTarget()
        stopRequested = false
        cancelRequested = false
        discardRequested = false
        busy = false
        if (destroyed) return
        if (automatic) main.post {
            if (!destroyed) Toast.makeText(applicationContext, message, Toast.LENGTH_LONG).show()
        } else DictationEvents.emitError(message)
        DictationEvents.emitState(DictState.IDLE)
        foreground(getString(R.string.notif_ready, Brand.NAME))
        maybeStop()
    }

    /**
     * Keeps the service until the configured idle model deadline. An enabled bubble keeps
     * its service alive even while automatic visibility is temporarily false.
     */
    private fun maybeStop() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { if (!destroyed) maybeStop() }
            return
        }
        if (DictationEvents.state == DictState.IDLE && !busy && !warming) scheduleIdleUnload()
    }

    // InlinedApi is safe here: the FGS type constants are compile-time ints
    // and each use is SDK-guarded (mic >= 29, specialUse >= 34).
    // When `mic = true` (or `rethrowOnError = true`), exceptions propagate to
    // handleStart/handleRestoreDiscard so MicStartFailure.classify + failKeepingTake
    // abort before AudioCapture opens. Idle specialUse starts catch and stopSelf cleanly.
    @SuppressLint("InlinedApi")
    private fun foreground(text: String, mic: Boolean = false, rethrowOnError: Boolean = mic) {
        if (destroyed) return
        val notification = buildNotification(text)
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                val type = if (mic) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                } else if (Build.VERSION.SDK_INT >= 34) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                } else {
                    0
                }
                if (type == 0) {
                    startForeground(NOTIF_ID, notification)
                } else {
                    startForeground(NOTIF_ID, notification, type)
                }
            } else {
                startForeground(NOTIF_ID, notification)
            }
        } catch (err: SecurityException) {
            if (rethrowOnError) throw err
            Log.w("DictationService", "startForeground denied by SecurityException (mic=$mic): ${err.message}")
            stopSelf()
        } catch (err: IllegalStateException) {
            if (rethrowOnError) throw err
            val fgsDenied = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                err is ForegroundServiceStartNotAllowedException
            Log.w("DictationService", "startForeground blocked (fgsDenied=$fgsDenied, mic=$mic): ${err.message}")
            stopSelf()
        }
    }

    private fun updateNotification(text: String) {
        if (destroyed) return
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        notifications.notify(NOTIF_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        // Wren notification: the mark as the status icon. Its accent is the live red only
        // while the microphone is open; otherwise ink, so the shade never shows a false red.
        val live = DictationEvents.state == DictState.RECORDING && !DictationEvents.paused
        val builder = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(text)
            .setContentText(getString(R.string.tap_to_open, Brand.NAME))
            .setSmallIcon(if (live) R.drawable.ic_stat_wren_live else R.drawable.ic_stat_wren)
            .setColor(if (live) WrenColors.live(this) else WrenColors.discIdle(WrenScheme.themedContext(this)))
            .setContentIntent(openApp)
            .setOngoing(true)
        if (DictationEvents.state == DictState.RECORDING || DictationEvents.state == DictState.PREPARING) {
            builder.addAction(
                android.R.drawable.ic_media_pause,
                if (DictationEvents.state == DictState.PREPARING) {
                    getString(R.string.bubble_cancel_preparation)
                } else {
                    getString(R.string.bubble_done)
                },
                PendingIntent.getService(this, 1, stopIntent(this), PendingIntent.FLAG_IMMUTABLE),
            )
            builder.addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                getString(R.string.bubble_discard_action),
                PendingIntent.getService(this, 2, discardIntent(this), PendingIntent.FLAG_IMMUTABLE),
            )
            if (DictationEvents.state == DictState.RECORDING) {
                // B3-09: the third action slot carries Pause, or Resume
                // while paused — the same intents the bubble and Main
                // already send. PREPARING keeps its two actions: there
                // is nothing to pause yet. The notification is rebuilt
                // on every pause change (setCapturePaused), so the
                // label flips with the state.
                if (DictationEvents.paused) {
                    builder.addAction(
                        android.R.drawable.ic_media_play,
                        getString(R.string.bubble_resume_action),
                        PendingIntent.getService(this, 5, resumeIntent(this), PendingIntent.FLAG_IMMUTABLE),
                    )
                } else {
                    builder.addAction(
                        android.R.drawable.ic_media_pause,
                        getString(R.string.bubble_pause_action),
                        PendingIntent.getService(this, 4, pauseIntent(this), PendingIntent.FLAG_IMMUTABLE),
                    )
                }
            }
        }
        if (DictationEvents.state == DictState.IDLE && prefs.bubbleEnabled) {
            builder.addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                getString(R.string.disable_bubble),
                PendingIntent.getService(
                    this, 3, setBubbleIntent(this, false), PendingIntent.FLAG_IMMUTABLE,
                ),
            )
        }
        return builder.build()
    }

    companion object {
        @Volatile
        var isRunning: Boolean = false
            private set

        const val ACTION_START = "com.flowdictation.android.START"
        const val ACTION_AUTO_START_IDLE = "com.flowdictation.android.AUTO_START_IDLE"
        const val ACTION_STOP = "com.flowdictation.android.STOP"
        const val ACTION_CANCEL = "com.flowdictation.android.CANCEL"
        const val ACTION_DISCARD = "com.flowdictation.android.DISCARD"
        const val ACTION_RESTORE_DISCARD = "com.flowdictation.android.RESTORE_DISCARD"
        const val ACTION_EXTEND_DISCARD_UNDO = "com.flowdictation.android.EXTEND_DISCARD_UNDO"
        const val ACTION_PAUSE = "com.flowdictation.android.PAUSE"
        const val ACTION_RESUME = "com.flowdictation.android.RESUME"
        const val ACTION_SET_BUBBLE = "com.flowdictation.android.SET_BUBBLE"
        const val ACTION_REFRESH_AUTO_BUBBLE = "com.flowdictation.android.REFRESH_AUTO_BUBBLE"
        private const val EXTRA_AUTO_TARGET = "auto_target_id"
        const val EXTRA_BUBBLE_ENABLED = "bubble_enabled"

        private const val NOTIF_ID = 1
        internal const val CHANNEL_ID = "flow_dictation"

        /** Minimum utterance length (~0.3 s at 16 kHz). */
        private const val MIN_SAMPLES = 4800

        fun startIntent(context: Context, targetId: Long? = null): Intent =
            Intent(context, DictationService::class.java).setAction(ACTION_START).apply {
                targetId?.let { putExtra(EXTRA_AUTO_TARGET, it) }
            }

        fun refreshAutoBubbleIntent(context: Context): Intent =
            Intent(context, DictationService::class.java).setAction(ACTION_REFRESH_AUTO_BUBBLE)

        fun stopIntent(context: Context): Intent =
            Intent(context, DictationService::class.java).setAction(ACTION_STOP)

        fun cancelIntent(context: Context): Intent =
            Intent(context, DictationService::class.java).setAction(ACTION_CANCEL)

        fun discardIntent(context: Context): Intent =
            Intent(context, DictationService::class.java).setAction(ACTION_DISCARD)

        fun restoreDiscardIntent(context: Context): Intent =
            Intent(context, DictationService::class.java).setAction(ACTION_RESTORE_DISCARD)

        fun extendDiscardUndoIntent(context: Context): Intent =
            Intent(context, DictationService::class.java).setAction(ACTION_EXTEND_DISCARD_UNDO)

        fun pauseIntent(context: Context): Intent =
            Intent(context, DictationService::class.java).setAction(ACTION_PAUSE)

        fun resumeIntent(context: Context): Intent =
            Intent(context, DictationService::class.java).setAction(ACTION_RESUME)

        fun setBubbleIntent(context: Context, enabled: Boolean): Intent =
            Intent(context, DictationService::class.java)
                .setAction(ACTION_SET_BUBBLE)
                .putExtra(EXTRA_BUBBLE_ENABLED, enabled)

        fun autoStartIdleIntent(context: Context): Intent =
            Intent(context, DictationService::class.java)
                .setAction(ACTION_AUTO_START_IDLE)
    }
}
