package com.flowdictation.android

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.switchmaterial.SwitchMaterial

class MainActivity : FlowActivity(), DictationListener {
    private lateinit var prefs: Prefs
    private lateinit var history: HistoryStore
    private lateinit var modelRepository: ModelImportRepository
    private lateinit var talk: Button
    private lateinit var liveDiscView: LiveDiscView
    private lateinit var status: TextView
    private lateinit var timer: TextView
    private lateinit var editor: EditText
    /** wC live preview surface: inside the "Your text" section, never the editor itself. */
    private lateinit var livePreviewView: TextView
    private lateinit var level: ProgressBar
    private lateinit var bubble: SwitchMaterial
    private val main = Handler(Looper.getMainLooper())
    private var updating = false
    private var dirty = false
    private var selectedId: Long? = null
    /**
     * Text of the take the editor was last filled from, whose history entry
     * is still being written (the save lands after delivery). Until
     * [onHistorySaved] supplies the entry's real id, [selectedId] stays
     * null: resolving by text here can bind the editor to an earlier
     * dictation with identical words, and a fast edit would then corrupt
     * that entry. See [editorBindingOnHistorySaved].
     */
    private var pendingHistoryText: String? = null
    /**
     * Newest history id that existed when the pending take was delivered.
     * Its own entry (written after delivery) is the first matching entry
     * ABOVE this watermark — the fallback that binds the editor at Save
     * time if the take's onHistorySaved callback was missed entirely.
     */
    private var pendingHistoryWatermark: Long = 0
    /** True only while onStart replays a result delivered while unregistered. */
    private var replayingPendingResult = false
    private var held = false
    // B5: the last readiness verdict either refresh computed; the hint
    // line and the disc-tap route read it.
    private var modelReadyNow = false
    private var pendingBubble = false
    private var historyNoticeShowing = false
    private var autoStopNoticeShowing = false
    private var updatedNoticeShowing = false
    private var interruptedTakeNoticeShowing = false
    private lateinit var updater: AppUpdater
    private lateinit var updateState: UpdateExperienceState
    /** True while the automatic check's "update available" pop-up is up. */
    private var updateOfferShowing = false
    /** True while the What's New fallback fetch of the own release notes runs. */
    private var whatsNewFetchInFlight = false
    /**
     * BUG-15: whether no interrupted take was waiting when this resume
     * began. The interrupted-take notice goes first in a resume; the
     * other one-time notices unlock only on a later resume than the one
     * it was due in, so notices never stack (the same discipline the
     * auto-stop and updated notices keep toward the history notice).
     */
    private var interruptedTakeSettledAtResumeStart = true
    /**
     * Whether the history notice had already been shown when this resume
     * began. The auto-stop notice unlocks only on a later resume than the
     * one the history notice was dismissed in (see [AutoStopNoticePolicy]).
     */
    private var historySettledAtResumeStart = false
    /**
     * Whether the auto-stop notice had already been shown when this
     * resume began. The "You're updated" notice (GAP-5) unlocks only on a
     * later resume than the one either earlier notice was due in, so the
     * three one-time notices never stack (see [UpdatedNoticePolicy]).
     */
    private var autoStopSettledAtResumeStart = false
    private var activityResumed = false
    private var askedMic = false
    private var recordingSince = 0L
    private var reviewingText: String? = null
    private var savedEditorText = ""
    private val inputListener: () -> Unit = { refreshSetup() }
    private val modelListener: () -> Unit = { refreshModelSetup() }
    private val tick = object : Runnable {
        override fun run() {
            if (DictationEvents.state == DictState.RECORDING) {
                val seconds = DictationEvents.recordingDurationMs() / 1000
                timer.text = "%d:%02d".format(seconds / 60, seconds % 60)
                main.postDelayed(this, 250)
            } else if (DictationEvents.state == DictState.PREPARING || DictationEvents.state == DictState.TRANSCRIBING) {
                val seconds = DictationEvents.processingElapsedMs() / 1000
                timer.text = "%d:%02d".format(seconds / 60, seconds % 60)
                // D2: the first-load elapsed hint is time-based, not a
                // state change — refresh the hint from the presentation
                // on the tick so the past-10 s line actually appears.
                if (DictationEvents.state == DictState.PREPARING) {
                    findViewById<TextView>(R.id.tv_hint).text =
                        recorderPresentation(DictState.PREPARING, modelReadyNow).hint
                }
                main.postDelayed(this, 250)
            }
        }
    }
    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        applyInsets()
        prefs = Prefs(this)
        history = HistoryStore(this)
        updater = AppUpdater(this)
        updateState = UpdateExperienceState(this)
        // SC-D3: the retention sweep runs once per app start — the least
        // intrusive point, since the user is opening the app anyway. Keep
        // forever (the default) never reaches the store. When a sweep
        // deletes something, its count is shown once, here; the next start
        // deletes nothing and stays silent.
        if (savedInstanceState == null) {
            val retention = HistoryRetention.fromDays(prefs.historyRetentionDays)
            if (retention != HistoryRetention.FOREVER) {
                Thread {
                    val deleted = runCatching {
                        HistoryRetentionSweep.sweep(history, retention, System.currentTimeMillis()) {
                            HistoryAudioFiles.deleteFor(filesDir, it)
                        }
                    }.getOrDefault(0)
                    if (deleted > 0) runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            android.widget.Toast.makeText(
                                this,
                                if (deleted == 1) "Deleted 1 old dictation (history is kept for ${retention.label})."
                                else "Deleted $deleted old dictations (history is kept for ${retention.label}).",
                                android.widget.Toast.LENGTH_LONG,
                            ).show()
                        }
                    }
                }.start()
            }
        }
        modelRepository = ModelImportRepository(applicationContext)
        talk = findViewById(R.id.btn_talk)
        // Resolved once (P0-1 §1.3): onLevel fires ~31x/s while recording
        // and paintDisc runs on every state change — neither may walk the
        // view tree per call.
        liveDiscView = findViewById(R.id.live_disc)
        status = findViewById(R.id.tv_status)
        timer = findViewById(R.id.tv_timer)
        editor = findViewById(R.id.transcript_editor)
        // The screen itself is a ScrollView, which would otherwise steal the
        // vertical drags meant for the transcript: past the editor's line cap
        // a long transcript could not be scrolled at all. While a touch is on
        // the editor, the parent must not intercept it; returning false keeps
        // caret and selection handling with the editor as usual.
        editor.setOnTouchListener { v, _ ->
            v.parent.requestDisallowInterceptTouchEvent(true)
            false
        }
        level = findViewById(R.id.record_level)
        livePreviewView = findViewById(R.id.live_preview_text)
        bubble = findViewById(R.id.bubble_switch)
        // The pause gesture's teaching line lives behind this ⓘ now
        // (I-023): the always-visible line named a "red button" that
        // does not exist on this screen.
        // WS12b (R-6): the ⓘ also carries C-04's mode sentence — the line
        // that used to print under the switch (manual or automatic wording
        // for the current mode, chosen at tap time). C-05's pause rule
        // comes first (the general rule), then the mode detail.
        findViewById<Button>(R.id.bubble_pause_info).setOnClickListener {
            showExplanation(getString(R.string.floating_microphone_title),
                getString(R.string.bubble_pause_explanation) + "\n\n" +
                    getString(if (prefs.autoInputEnabled) R.string.automatic_bubble_help
                        else R.string.manual_bubble_help))
        }
        findViewById<Button>(R.id.btn_pause).setOnClickListener {
            send(if (DictationEvents.paused) DictationService.resumeIntent(this)
                else DictationService.pauseIntent(this))
        }
        findViewById<TextView>(R.id.main_band_title).text = Brand.NAME
        askedMic = savedInstanceState?.getBoolean("asked_mic") ?: false
        selectedId = savedInstanceState?.getLong("selected_id")?.takeIf { it > 0 }
        pendingHistoryText = savedInstanceState?.getString("pending_history_text")
        pendingHistoryWatermark = savedInstanceState?.getLong("pending_history_watermark") ?: 0
        dirty = savedInstanceState?.getBoolean("dirty") ?: false
        if (savedInstanceState != null) editor.setText(savedInstanceState.getString("editor"))
        else runCatching { history.load() }.getOrDefault(emptyList()).firstOrNull()
            ?.let { selectedId = it.id; editor.setText(it.text) }
        savedEditorText = savedInstanceState?.getString("saved_editor") ?: editor.text.toString()
        editor.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                if (!updating) dirty = true
                updateWordCount()
                refreshActions()
                updateIdleRecorderStatus()
            }
            override fun afterTextChanged(s: Editable?) {}
        })
        talk.setOnClickListener { toggleRecording() }
        // B5: taps that fall through the disabled disc (no model yet)
        // jump straight to the setup card that fixes it.
        findViewById<View>(R.id.disc_wrap).setOnClickListener {
            if (DictationEvents.state == DictState.IDLE && !modelReadyNow) {
                val card = findViewById<View>(R.id.model_setup_card)
                card.requestRectangleOnScreen(
                    android.graphics.Rect(0, 0, card.width, card.height), false)
            }
        }
        talk.setOnTouchListener { _, event ->
            if (!prefs.holdToTalk) false else {
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        // An editing decision cannot be made during a hold gesture.
                        if (dirty && editor.text.isNotBlank()) message("Save your edits before starting a new recording.")
                        else if (DictationEvents.state == DictState.IDLE && micGranted()) {
                            held = true
                            beginRecording()
                        } else if (!micGranted()) requestMic()
                    }
                    MotionEvent.ACTION_UP -> {
                        if (held) stopRecording()
                        held = false
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        if (held) send(DictationService.cancelIntent(this))
                        held = false
                    }
                }
                true
            }
        }
        findViewById<Button>(R.id.btn_cancel).setOnClickListener {
            // COPY-4: this button (labelled "Discard now") is the in-app
            // cancel — handleCancel deletes the audio at once, with no
            // Undo, unlike the bubble's Discard. Say so after the tap.
            // Inlined instead of send() so a failed send shows only its
            // own failure line, never the discarded line as well.
            try {
                startService(DictationService.cancelIntent(this))
                message("Recording discarded. It cannot be brought back.")
            } catch (_: Exception) {
                message("Could not update recording. Reopen ${Brand.NAME} and try again.")
            }
        }
        findViewById<Button>(R.id.btn_settings).setOnClickListener { startActivity(Intent(this, SettingsActivity::class.java)) }
        findViewById<Button>(R.id.btn_automatic_typing).setOnClickListener {
            // Round 5: the Automatic typing page itself, not Settings
            // with a scroll-to extra (the mega-scroll it scrolled is gone).
            startActivity(Intent(this, SettingsTypingActivity::class.java))
        }
        // wD: "Customize floating microphone" lands on the bubble
        // customization page (size, colour, transparency, live preview).
        // BubbleControlsActivity keeps its own entry from Settings for
        // its remaining controls (transparency presets, touch and hold).
        findViewById<Button>(R.id.btn_customize_bubble).setOnClickListener {
            startActivity(Intent(this, BubbleCustomizationActivity::class.java))
        }
        findViewById<Button>(R.id.btn_history).setOnClickListener { startActivity(Intent(this, HistoryActivity::class.java)) }
        findViewById<Button>(R.id.btn_notes).setOnClickListener { startActivity(Intent(this, VoiceNotesActivity::class.java)) }
        findViewById<Button>(R.id.btn_permission).setOnClickListener { requestMic() }
        findViewById<Button>(R.id.model_setup_start).setOnClickListener { ModelImportJob.downloadRecommended(this) }
        findViewById<Button>(R.id.model_setup_cancel).setOnClickListener { ModelImportJob.cancel() }
        findViewById<Button>(R.id.btn_copy).setOnClickListener {
            // COPY-2: a failed copy says so, like the bubble's copy path;
            // silence would read as success.
            if (TextOutput.copy(this, editor.text.toString())) message("Copied. Paste into your app within a minute \u2014 the copy then clears.")
            else message("Could not copy the text. Try again.")
        }
        findViewById<Button>(R.id.btn_share).setOnClickListener {
            if (!TextOutput.share(this, editor.text.toString())) message("Could not share text.")
        }
        findViewById<Button>(R.id.btn_export).setOnClickListener { exportText(editor.text.toString(), "${Brand.NAME}-transcript.txt") }
        findViewById<Button>(R.id.btn_original).setOnClickListener {
            // SEED-11: a bound history entry is authoritative — an
            // entry that stored no original (empty originalText) reads
            // as "no original available", never as an empty dialog.
            // The in-memory fallback still serves text with no bound
            // entry, exactly as before.
            val bound = selectedId?.let { id ->
                runCatching { history.load() }.getOrDefault(emptyList())
                    .firstOrNull { it.id == id }
            }
            val original = when {
                bound != null -> bound.originalText.takeIf { it.isNotBlank() }
                else -> DictationEvents.originalResult?.takeIf { it.first == savedEditorText }?.second
                    ?.takeIf { it.isNotBlank() }
            }
            if (original == null) message("No original transcript is available for this text.")
            else MaterialAlertDialogBuilder(this).setTitle(R.string.show_original)
                .setMessage(original).setPositiveButton("Close", null).show()
        }
        findViewById<Button>(R.id.btn_save).setOnClickListener {
            if (!prefs.historyEnabled) {
                message("Turn on \u201cKeep my dictations\u201d in Settings to save edits.")
                return@setOnClickListener
            }
            try {
                val text = editor.text.toString()
                if (selectedId == null) {
                    // Last chance to bind the pending take's own entry
                    // (its save callback was missed): see
                    // editorBindingAtSaveTime for why this cannot pick a
                    // different take's entry.
                    selectedId = editorBindingAtSaveTime(
                        runCatching { history.load() }.getOrDefault(emptyList()),
                        pendingHistoryText,
                        pendingHistoryWatermark,
                    )
                }
                if (selectedId == null || !history.update(selectedId!!, text)) {
                    // SEED-11: a brand-new entry from an editor save
                    // follows the same retention switch as a dictated
                    // take (on: the saved text is its own original, as
                    // the add() default has always stored; off: none).
                    selectedId = history.add(
                        text, 0, prefs.modelId,
                        if (prefs.historyKeepOriginalText) text else "",
                    ).id
                }
                pendingHistoryText = null
                dirty = false
                message("Edits saved.")
                VocabularyLearning.offer(this, savedEditorText, text)
                savedEditorText = text
                refreshActions()
                refreshSetup()
            } catch (_: Exception) { message("Could not save edits. Copy or export your text first.") }
        }
        bubble.setOnCheckedChangeListener { _, enabled ->
            if (!updating) {
                if (enabled) enableBubble()
                else {
                    prefs.bubbleEnabled = false
                    send(DictationService.setBubbleIntent(this, false))
                    PellinQuickSettingsTileService.requestRefresh(this)
                    refreshSetup()
                }
            }
        }
        refreshActions()
        updateWordCount()
        consumeReviewIntent(intent)
        consumeShortcutIntent(intent)
    }
    override fun onStart() {
        super.onStart()
        DictationEvents.register(this)
        ModelImportJob.register(modelListener)
        DictationEvents.peekPendingResult()?.let {
            // A replayed result's history save already completed while this
            // activity was unregistered, so its onHistorySaved was missed;
            // onResult treats this case apart from a live delivery.
            replayingPendingResult = true
            try {
                onResult(it.text, it.durationMs)
            } finally {
                replayingPendingResult = false
            }
        }
    }
    override fun onStop() {
        if (held) { send(DictationService.cancelIntent(this)); held = false }
        DictationEvents.unregister(this)
        ModelImportJob.unregister(modelListener)
        main.removeCallbacks(tick)
        super.onStop()
    }
    override fun onResume() {
        super.onResume()
        activityResumed = true
        historySettledAtResumeStart = prefs.historyNoticeShown
        autoStopSettledAtResumeStart = prefs.autoStopNoticeShown
        interruptedTakeSettledAtResumeStart = !TakeInProgressMarker.isInProgress(this)
        if (pendingBubble && Settings.canDrawOverlays(this)) {
            pendingBubble = false
            enableBubble()
        }
        AutoInputBridge.addListener(inputListener)
        AutoInputBridge.refresh()
        if (prefs.bubbleEnabled && Settings.canDrawOverlays(this)) {
            try { startForegroundService(DictationService.setBubbleIntent(this, true)) }
            catch (_: Exception) { message("Could not restore the floating microphone. Try enabling it again.") }
        }
        refreshSetup()
        onStateChanged(DictationEvents.state)
        refreshActions()
        maybePlayM6DrawIn()
        // 2.3.20: the automatic update check (throttled ~20 h, persisted)
        // and the offer of an update a previous check already found.
        UpdateAutoCheck.onMainResume(this)
    }

    private var drawInAttempted = false

    /**
     * First launch only (Prefs.m6DrawInSeen, set before playing so it can
     * never repeat): the M6 head ring on the record disc draws itself in
     * once, over the idle disc, then the disc returns to its normal state.
     * Delight is rationed — it never plays again.
     */
    private fun maybePlayM6DrawIn() {
        if (drawInAttempted || prefs.m6DrawInSeen) return
        if (DictationEvents.state != DictState.IDLE) return
        drawInAttempted = true
        prefs.m6DrawInSeen = true
        liveDiscView.mode = LiveDiscMode.IDLE
        liveDiscView.visibility = View.VISIBLE
        liveDiscView.playDrawIn { paintDisc(DictationEvents.state) }
    }
    override fun onPause() {
        activityResumed = false
        AutoInputBridge.removeListener(inputListener)
        super.onPause()
    }
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("editor", editor.text.toString())
        outState.putLong("selected_id", selectedId ?: 0)
        outState.putString("pending_history_text", pendingHistoryText)
        outState.putLong("pending_history_watermark", pendingHistoryWatermark)
        outState.putBoolean("dirty", dirty)
        outState.putBoolean("asked_mic", askedMic)
        outState.putString("saved_editor", savedEditorText)
        super.onSaveInstanceState(outState)
    }
    /**
     * D1/D2: the ONE recorder presentation for [state] — header, hint
     * and disc are all read from this single object, so no pair of
     * surfaces can disagree (F-02). A load counts as a first load
     * while no model has ever loaded successfully in this install
     * (Transcriber records [Prefs.lastLoadedModel] on every successful
     * load); the elapsed clock is the shared processing clock, so the
     * past-10 s first-load hint lands on the same timebase as the
     * processing timer beside it.
     */
    private fun recorderPresentation(state: DictState, modelReady: Boolean): RecorderPresentation {
        val firstLoad = prefs.lastLoadedModel.isBlank()
        return RecorderPresentation.forState(
            state,
            DictationEvents.paused,
            modelReady,
            hasTranscript = editor.text.isNotBlank() || DictationEvents.peekPendingResult()?.text?.isNotBlank() == true,
            holdToTalk = prefs.holdToTalk,
            modelLoading = state == DictState.PREPARING && firstLoad,
            firstLoad = firstLoad,
            loadElapsedMs = DictationEvents.processingElapsedMs(),
            // D2 (Round 15): the import job's byte progress is the
            // determinate source while a first load lands; -1 (unknown)
            // stays indeterminate, as the setup bar treats it.
            loadProgressPercent = ModelImportJob.progressPercent,
        )
    }

    override fun onStateChanged(state: DictState) {
        main.removeCallbacks(tick)
        val modelReady = ModelCatalog.spec(prefs.modelId)?.let { modelRepository.isAvailable(it) } == true
        val presentation = recorderPresentation(state, modelReady)
        status.text = presentation.status
        // wC: the preview line lives only while recording; any other
        // state hides it even if a clear event was missed.
        if (state != DictState.RECORDING && ::livePreviewView.isInitialized) {
            livePreviewView.visibility = View.GONE
            livePreviewView.text = ""
        }
        val recording = state == DictState.RECORDING
        setSideControls(recording)
        modelReadyNow = modelReady
        talk.isEnabled = presentation.discEnabled
        // B5: a disabled disc must not swallow the tap — let it fall
        // through to the wrap, whose listener jumps to the setup card.
        talk.isClickable = talk.isEnabled
        findViewById<View>(R.id.processing_progress).visibility =
            if (presentation.showProcessing) View.VISIBLE else View.GONE
        level.visibility = if (recording) View.VISIBLE else View.GONE
        when (state) {
            DictState.IDLE -> {
                talk.contentDescription = if (prefs.holdToTalk) {
                    getString(R.string.hold_to_talk)
                } else {
                    getString(R.string.bubble_start)
                }
                // Round 5 (multilingual): name the language the current
                // model will actually dictate in — resolved through the
                // same policy the pipeline uses, never hardcoded.
                val spec = ModelCatalog.spec(prefs.modelId)
                timer.text = (if (spec != null) {
                    LanguagePolicy.displayName(LanguagePolicy.resolve(prefs.languageForModel(spec.id), spec))
                } else "English") + " · Offline"
                level.progress = 0
                findViewById<TextView>(R.id.tv_audio_hint).visibility = View.GONE
            }
            DictState.PREPARING -> {
                talk.contentDescription = if (prefs.holdToTalk) {
                    "Release to cancel"
                } else {
                    getString(R.string.bubble_cancel_preparation)
                }
                findViewById<TextView>(R.id.tv_audio_hint).visibility = View.GONE
                main.post(tick)
            }
            DictState.RECORDING -> {
                talk.contentDescription = if (prefs.holdToTalk) {
                    "Release to finish"
                } else {
                    getString(R.string.bubble_done)
                }
                recordingSince = DictationEvents.recordingStartedAtMs.takeIf { it > 0 } ?: SystemClock.elapsedRealtime()
                main.post(tick)
            }
            DictState.DISCARDING -> {
                talk.contentDescription = getString(R.string.notif_discarding)
                timer.text = "Previous text kept"
                level.progress = 0
            }
            DictState.TRANSCRIBING -> {
                talk.contentDescription = getString(R.string.transcribing)
                timer.text = ""
                main.post(tick)
            }
        }
        paintDisc(state)
        if (state == DictState.IDLE) recordingSince = 0
        // D1: the hint comes from the same presentation as the header.
        findViewById<TextView>(R.id.tv_hint).text = presentation.hint
    }
    /**
     * The record disc is the only control that shows the live colour, and only while the
     * microphone is open and not paused (design/2.0.1/DESIGN.md §4, §7). At rest it is the
     * scheme's disc-idle colour (ink in Wren), never the accent.
     */
    private fun paintDisc(state: DictState) {
        val live = state == DictState.RECORDING && !DictationEvents.paused
        talk.backgroundTintList = android.content.res.ColorStateList.valueOf(
            if (live) WrenColors.live(this) else WrenColors.discIdle(this))
        (talk as? com.google.android.material.button.MaterialButton)?.iconTint =
            android.content.res.ColorStateList.valueOf(if (live) WrenColors.onLive(this) else WrenColors.onDiscIdle(this))
        // B5: the disc ghosts ONLY while the engine is busy
        // (transcribing/discarding). At rest with no model it stays at
        // full strength — a washed-out disc reads as a broken app,
        // and the hint line under it now names the reason instead.
        talk.alpha = if (state == DictState.TRANSCRIBING || state == DictState.DISCARDING) 0.38f else 1f
        // The shared M6 disc covers the button face in EVERY state (P0-2
        // §4): at rest it showed the old brand mark because the overlay was
        // kept GONE until recording. Its mode is the same state-to-visual
        // map the bubble uses — IDLE at rest, LIVE while recording, PAUSED
        // while paused, THINKING while transcribing. Main has no
        // verified-insertion concept (that is the bubble's chip), so
        // DELIVERED is never claimed here: verifiedInserted = false.
        liveDiscView.visibility = View.VISIBLE
        // D2 (Round 15, Streams D+B via integration): a first load draws
        // B6's PREPARING treatment, with the determinate arc from the
        // presentation's load progress when bytes are landing; every
        // other state keeps the shared state-to-visual map.
        val presentation = recorderPresentation(
            state,
            ModelCatalog.spec(prefs.modelId)?.let { modelRepository.isAvailable(it) } == true,
        )
        if (presentation.discState == RecorderDiscState.FIRST_LOAD) {
            liveDiscView.mode = LiveDiscMode.PREPARING
            liveDiscView.preparingProgress = presentation.loadProgressPercent?.let { it / 100f }
        } else {
            liveDiscView.preparingProgress = null
            liveDiscView.mode = M6MotionPolicy.visualFor(state, DictationEvents.paused, verifiedInserted = false)
        }
        if (live) {
            talk.contentDescription = getString(
                if (prefs.holdToTalk) R.string.disc_listening_release else R.string.disc_listening_finish,
            )
        }
        timer.setCompoundDrawablesRelativeWithIntrinsicBounds(if (live) R.drawable.dot_live else 0, 0, 0, 0)
        timer.setTextAppearance(if (state == DictState.RECORDING) R.style.Wren_Num_Timer else R.style.Wren_Num)
    }
    /** Pause and Discard keep their places while hidden so the disc never moves. */
    private fun setSideControls(recording: Boolean) {
        val shown = if (recording) View.VISIBLE else View.INVISIBLE
        listOf(R.id.btn_pause, R.id.btn_pause_label, R.id.btn_cancel, R.id.btn_cancel_label).forEach {
            findViewById<View>(it).visibility = shown
        }
        updatePauseControl()
    }
    private fun updatePauseControl() {
        val paused = DictationEvents.paused
        val pauseButton = findViewById<com.google.android.material.button.MaterialButton>(R.id.btn_pause)
        val label = if (paused) {
            getString(R.string.bubble_resume_action)
        } else {
            getString(R.string.bubble_pause_action)
        }
        pauseButton.contentDescription = label
        pauseButton.setIconResource(if (paused) R.drawable.wi_play else R.drawable.wi_pause)
        findViewById<TextView>(R.id.btn_pause_label).text = label
    }
    /**
     * Live preview (Round 4, wC): draws [preview] in the dedicated
     * preview view inside the "Your text" section. It deliberately
     * never writes [editor]: the editor is the delivery surface, and
     * preview words in it would set [dirty], reroute the finished
     * result into the review dialog, and make unfinished words
     * saveable/copyable. The finished text still arrives only through
     * [onResult], unchanged. An empty preview (stop, discard, a new
     * surface joining) hides the view.
     */
    override fun onLivePreview(preview: LivePreview) {
        if (!::livePreviewView.isInitialized) return
        val show = LivePreviewPolicy.shouldShow(preview, DictationEvents.state == DictState.RECORDING)
        livePreviewView.text = if (show) getString(R.string.live_preview_label) + ": " +
            LivePreviewPolicy.mainText(preview.text) else ""
        livePreviewView.visibility = if (show) View.VISIBLE else View.GONE
    }

    override fun onLevel(level01: Float) {
        if (DictationEvents.state != DictState.RECORDING || DictationEvents.paused) return
        liveDiscView.setLevel(level01)
        val value = (level01 * 100).toInt().coerceIn(0, 100)
        val meter = level as? com.google.android.material.progressindicator.LinearProgressIndicator
        if (meter != null) meter.setProgressCompat(value, true) else level.progress = value
    }
    override fun onQuiet(quiet: Boolean) { updateListeningStatus() }
    override fun onPaused(paused: Boolean) { updateListeningStatus() }
    override fun onAudioStatus(status: AudioSignalStatus) { updateListeningStatus() }
    private fun updateListeningStatus() {
        if (DictationEvents.state != DictState.RECORDING) return
        val live = !DictationEvents.paused
        status.text = if (live) "Listening" else getString(R.string.bubble_paused)
        val audioHint = findViewById<TextView>(R.id.tv_audio_hint)
        audioHint.text = DictationEvents.audioStatus.label
        audioHint.visibility = if (live && DictationEvents.audioStatus != AudioSignalStatus.LISTENING) View.VISIBLE else View.GONE
        updatePauseControl()
        paintDisc(DictationEvents.state)
        level.visibility = if (live) View.VISIBLE else View.GONE
        if (!live) level.progress = 0
    }
    override fun onResult(text: String, durationMs: Long) {
        // Do not overwrite edits made while dictating from the bubble.
        if (dirty && editor.text.isNotBlank()) {
            reviewText(text, durationMs)
            onStateChanged(DictationEvents.state)
            return
        }
        DictationEvents.peekPendingResult()?.takeIf { it.text == text && it.durationMs == durationMs }
            ?.let { DictationEvents.acknowledgeResult(it) }
        updating = true
        editor.setText(text)
        savedEditorText = text
        updating = false
        dirty = false
        // The new entry does not exist yet (the service saves history after
        // delivery): never resolve it by text — an identical earlier
        // dictation would match instead. onHistorySaved binds the real id.
        selectedId = null
        pendingHistoryText = if (prefs.historyEnabled) text else null
        pendingHistoryWatermark = newestHistoryId()
        if (replayingPendingResult) {
            // Replayed after the save already landed (and its callback was
            // missed): the newest entry with this text IS this take's own
            // entry — the resolution the old code made, still exact here.
            selectedId = runCatching { history.load() }.getOrDefault(emptyList())
                .firstOrNull { it.text == text }?.id
        }
        refreshActions()
        refreshSetup()
        onStateChanged(DictationEvents.state)
    }

    /** Newest stored history id, or 0 when history is empty/unreadable. */
    private fun newestHistoryId(): Long =
        runCatching { history.load() }.getOrDefault(emptyList()).firstOrNull()?.id ?: 0L
    override fun onAutoResult(text: String, durationMs: Long, inserted: Boolean) {
        onResult(text, durationMs)
    }
    override fun onHistorySaved(text: String, entryId: Long) {
        editorBindingOnHistorySaved(
            pendingText = pendingHistoryText,
            editorText = editor.text.toString(),
            dirty = dirty,
            savedText = text,
            savedId = entryId,
            currentId = selectedId,
        )?.let { selectedId = it }
        if (pendingHistoryText == text) pendingHistoryText = null
        refreshActions()
        refreshSetup()
    }
    override fun onError(message: String) { message(message); refreshSetup() }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        consumeReviewIntent(intent)
        consumeShortcutIntent(intent)
    }

    /**
     * A8: the launcher's "Record a new voice note" shortcut lands here
     * (MainActivity is the exported door) and is re-routed to the
     * recorder, which starts on open as it does from Voice Notes. The
     * action extra is consumed so a later resume does not re-fire it.
     */
    private fun consumeShortcutIntent(incoming: Intent) {
        // The action string is declared in res/xml/shortcuts.xml and
        // the manifest's second MainActivity intent-filter.
        if (incoming.action != "com.flowdictation.android.action.NEW_VOICE_NOTE") return
        incoming.action = Intent.ACTION_MAIN
        startActivity(Intent(this, NoteRecorderActivity::class.java))
    }
    private fun consumeReviewIntent(incoming: Intent) {
        val text = incoming.getStringExtra("review_text") ?: return
        incoming.removeExtra("review_text")
        // A review intent is a replay like the pending-result peek: the
        // take was delivered (and possibly saved) before this activity ran.
        replayingPendingResult = true
        try {
            reviewText(text)
        } finally {
            replayingPendingResult = false
        }
    }
    private fun reviewText(text: String, durationMs: Long? = null) {
        // Capture identity now so an older review cannot clear a newer result.
        val pendingResult = DictationEvents.peekPendingResult()?.takeIf {
            it.text == text && (durationMs == null || durationMs == it.durationMs)
        }
        fun acknowledge() { pendingResult?.let { DictationEvents.acknowledgeResult(it) } }
        fun useText() {
            acknowledge()
            updating = true
            editor.setText(text)
            savedEditorText = text
            updating = false
            dirty = false
            // Same rule as onResult: the entry is bound by the id
            // onHistorySaved delivers, never by a text match.
            selectedId = null
            pendingHistoryText = if (prefs.historyEnabled) text else null
            pendingHistoryWatermark = newestHistoryId()
            if (replayingPendingResult) {
                // Arrived via a review intent after the save had already
                // landed: bind this take's own (newest matching) entry, as
                // in onResult's replay case.
                selectedId = runCatching { history.load() }.getOrDefault(emptyList())
                    .firstOrNull { it.text == text }?.id
            }
            refreshActions()
            onStateChanged(DictationEvents.state)
        }
        if (dirty && editor.text.isNotBlank()) {
            if (reviewingText == text) return
            reviewingText = text
            val dialog = MaterialAlertDialogBuilder(this).setTitle("New dictation is ready")
                .setMessage("You have unsaved edits. Copy the new dictation or replace this text.")
                .setNegativeButton("Keep editing", null)
                .setNeutralButton("Copy new text") { _, _ ->
                    // COPY-2: on failure the result stays unacknowledged
                    // and the failure is said out loud, not swallowed.
                    if (TextOutput.copy(this, text)) { acknowledge(); message("Copied. Paste into your app within a minute \u2014 the copy then clears.") }
                    else message("Could not copy the text. Try again.")
                }
                .setPositiveButton("Use new text") { _, _ -> useText() }.create()
            dialog.setOnDismissListener { reviewingText = null }
            dialog.show()
        } else useText()
    }
    private fun refreshActions() {
        val hasText = editor.text.isNotBlank()
        listOf(R.id.btn_copy, R.id.btn_share, R.id.btn_export).forEach { findViewById<Button>(it).isEnabled = hasText }
        findViewById<Button>(R.id.btn_save).isEnabled = hasText && dirty
    }

    private fun updateWordCount() {
        if (!::editor.isInitialized) return
        val text = editor.text.toString()
        // G13 (Round 15, Stream G §6): the ONE counter — the editor, the
        // review card, History and Insights all count through
        // WordCounter, so no surface can disagree with another (the old
        // inline split counted punctuation-only runs and "[ Silence ]"
        // as 3 words).
        val count = WordCounter.count(text)
        // B16: an empty editor shows no count at all ("0 words" is
        // noise for most of the screen's life); once text exists the
        // count carries characters too, the number a user needs before
        // pasting into a length-limited field.
        findViewById<TextView>(R.id.transcript_word_count).apply {
            visibility = if (count == 0) View.GONE else View.VISIBLE
            if (count > 0) {
                val words = if (count == 1) "1 word" else "$count words"
                val chars = if (text.length == 1) "1 character" else "${text.length} characters"
                this.text = "$words \u00b7 $chars"
            }
        }
    }
    private fun updateIdleRecorderStatus() {
        if (!::prefs.isInitialized || DictationEvents.state != DictState.IDLE) return
        val modelReady = ModelCatalog.spec(prefs.modelId)?.let { modelRepository.isAvailable(it) } == true
        status.text = recorderPresentation(DictState.IDLE, modelReady).status
    }
    private fun refreshSetup() {
        findViewById<View>(R.id.setup_card).visibility = if (micGranted()) View.GONE else View.VISIBLE
        // I-048: once the permission can no longer be re-prompted, the
        // button's tap opens Android's app settings (see requestMic) — the
        // label says so. First-run state keeps "Allow microphone".
        findViewById<Button>(R.id.btn_permission).setText(
            if (askedMic && !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) {
                R.string.open_app_settings
            } else {
                R.string.allow_microphone
            },
        )
        refreshModelSetup()
        updating = true
        // G5/G6 (Round 15, Stream G §3): the bubble switch renders the
        // shared presentation (preference AND live capability, plus the
        // recorded off-reason) — never the stored preference alone.
        val bubblePresentation = BubbleSwitchPresentation.present(
            BubbleSwitchPresentation.Input(
                prefEnabled = prefs.bubbleEnabled,
                overlayGranted = Settings.canDrawOverlays(this),
                disabledReason = prefs.bubbleDisabledReason,
            ),
        )
        bubble.isChecked = bubblePresentation.switchChecked
        updating = false
        findViewById<TextView>(R.id.automatic_typing_summary).setText(when {
            !prefs.autoInputEnabled -> R.string.automatic_typing_main_off
            !AutoInputBridge.isServiceEnabled(this) -> R.string.automatic_typing_main_needed
            !prefs.bubbleEnabled || !Settings.canDrawOverlays(this) -> R.string.automatic_typing_main_paused
            !AutoInputBridge.connected -> R.string.automatic_typing_connecting
            else -> R.string.automatic_typing_main_ready
        })
        // G6: when the service disabled the bubble after a permission
        // loss (A12 recorded the reason), the section's status line
        // explains it instead of the generic paused line; turning the
        // switch on runs the allow-overlay flow the presentation names
        // as the fix ("Allow floating microphone").
        if (bubblePresentation.status == BubbleSwitchPresentation.Status.OFF_PERMISSION_REMOVED) {
            findViewById<TextView>(R.id.automatic_typing_summary).text = bubblePresentation.reasonText
        }
        findViewById<Button>(R.id.btn_automatic_typing).setText(
            if (prefs.autoInputEnabled) R.string.automatic_typing_manage_setup else R.string.automatic_typing_setup
        )
        // BUG-14: the history file is parsed once per refreshSetup pass
        // and the list is handed to the notice checks below — the data
        // cannot change between two loads inside one pass, and
        // refreshSetup runs on every dictation state transition.
        val loaded = runCatching { history.load() }
        val entries = loaded.getOrDefault(emptyList())
        val count = entries.size
        findViewById<TextView>(R.id.history_summary).text =
            // D3-04: an unreadable history is not an empty one — the same
            // sentence the History page uses for this state (M2-09).
            if (loaded.isFailure) "Your saved dictations could not be read. They have not been deleted."
            else if (!prefs.historyEnabled) "History off · Saved: " + count
            else if (count == 0) "No saved dictations yet." else if (count == 1) "1 saved dictation"
            else count.toString() + " saved dictations"
        maybeShowInterruptedTakeNotice()
        maybeShowHistoryNotice(entries)
        maybeShowAutoStopNotice()
        // D4 runs before D9's notice settles the version: the check's
        // plan reads the settled version as "previous", and the notice
        // reports the check's outcome.
        maybeRunPostUpdateSelfCheck()
        maybeShowUpdatedNotice()
    }

    /** The D4 outcome for the running version, once its check has run. */
    private var postUpdateSelfCheckOutcome: PostUpdateSelfCheck.Outcome =
        PostUpdateSelfCheck.Outcome.NOT_NEEDED
    private var postUpdateSelfCheckRunning = false

    /**
     * D4: the post-update mic self-check. On the first foreground
     * launch after a version change (exactly once per version — the
     * attempt is recorded before the probe runs), warm the AudioRecord
     * path once the way a take's pre-warm does and verify it opens.
     * The foregrounding itself is what cures the post-update
     * background-start refusal (silence-dx C1); a passing probe means
     * bubble takes can start again. The outcome is kept for the
     * post-update notice (D9). No audio is kept: the warmed capture is
     * stopped immediately and never becomes a take.
     */
    private fun maybeRunPostUpdateSelfCheck() {
        if (!activityResumed || postUpdateSelfCheckRunning) return
        if (DictationEvents.state != DictState.IDLE) return
        val installedVersion = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrNull() ?: return
        val plan = PostUpdateSelfCheck.plan(
            previousVersion = updateState.settledVersion,
            installedVersion = installedVersion,
            alreadyCheckedVersion = updateState.selfCheckedVersion,
        )
        if (!plan.needed) return
        updateState.selfCheckedVersion = installedVersion
        // D5's taxonomy records a background refusal against the
        // version that suffered it; it is evidence for THIS check only.
        val backgroundRefused =
            updateState.backgroundStartRefusedVersion == installedVersion
        updateState.backgroundStartRefusedVersion = null
        if (!micGranted()) {
            postUpdateSelfCheckOutcome = PostUpdateSelfCheck.outcome(
                PostUpdateSelfCheck.Probe(
                    permissionGranted = false, micOpened = false,
                    micBusy = false, backgroundStartFailedSinceUpdate = backgroundRefused,
                ),
            )
            return
        }
        postUpdateSelfCheckRunning = true
        Thread {
            val capture = AudioCapture()
            val opened = runCatching { capture.warmUp() }.getOrDefault(false)
            val busy = capture.lastError?.contains("busy", ignoreCase = true) == true
            if (opened) runCatching { capture.stop() }
            val outcome = PostUpdateSelfCheck.outcome(
                PostUpdateSelfCheck.Probe(
                    permissionGranted = true, micOpened = opened, micBusy = busy,
                    backgroundStartFailedSinceUpdate = backgroundRefused,
                ),
            )
            main.post {
                postUpdateSelfCheckOutcome = outcome
                postUpdateSelfCheckRunning = false
            }
        }.start()
    }

    /**
     * BUG-15: the one-time interrupted-take notice (see
     * [InterruptedTakeNoticePolicy]). DictationService marks a take in
     * progress when it starts and clears the mark on every normal
     * terminal path; a mark still present at resume, with the dictation
     * state IDLE (no live take), means the process died mid-take and
     * the speech was not saved. The notice is recorded as shown and
     * the marker cleared as part of showing — before the dialog opens —
     * so it appears exactly once for that interruption, even if the
     * process dies with it on screen. It is not gated on microphone or
     * model setup: like the updated notice, it reports a finished
     * event, not a setup choice. It goes first in [refreshSetup]; the
     * other one-time notices wait for a later resume when it was due
     * at resume start ([interruptedTakeSettledAtResumeStart]).
     */
    private fun maybeShowInterruptedTakeNotice() {
        if (!activityResumed || interruptedTakeNoticeShowing) return
        if (!InterruptedTakeNoticePolicy.shouldShow(
                TakeInProgressMarker.isInProgress(this),
                DictationEvents.state,
                TakeInProgressMarker.noticeShown(this),
            )
        ) return
        interruptedTakeNoticeShowing = true
        TakeInProgressMarker.recordNoticeShown(this)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.interrupted_take_notice_title)
            .setMessage(R.string.interrupted_take_notice_message)
            .setPositiveButton(R.string.interrupted_take_notice_got_it, null)
            .setOnDismissListener {
                interruptedTakeNoticeShowing = false
                refreshSetup()
            }
            .show()
            .emphasize(android.content.DialogInterface.BUTTON_POSITIVE)
    }

    /**
     * The one-time history notice (see [HistoryNoticePolicy]): offered once
     * first-run setup is complete — microphone granted and a speech model
     * ready — so it lands after setup and before the first dictation.
     * Upgrades are offered it too: installs from before the notice existed
     * already have dictations saved under the undisclosed default. The
     * choice writes the history switch immediately; dismissing the dialog
     * any other way keeps the current setting. The shown flag is recorded
     * on dismissal either way, so the notice never appears twice.
     */
    private fun maybeShowHistoryNotice(entries: List<HistoryEntry>) {
        if (!activityResumed || historyNoticeShowing) return
        // BUG-15: an interrupted take was waiting at resume start — its
        // notice goes in this resume, this one waits for a later one.
        if (!interruptedTakeSettledAtResumeStart) return
        if (prefs.historyNoticeShown) return
        if (DictationEvents.state != DictState.IDLE) return
        if (!micGranted()) return
        val modelReady = ModelCatalog.spec(prefs.modelId)?.let { modelRepository.isAvailable(it) } == true
        if (!modelReady) return
        // BUG-14: [entries] is this refreshSetup pass's single history
        // load, handed in by the caller — no second parse here. A load
        // failure arrives as an empty list, which reads as no saved
        // history, exactly as the old guarded load did.
        val hasSavedHistory = entries.isNotEmpty()
        if (!HistoryNoticePolicy.shouldShow(prefs.historyNoticeShown, hasSavedHistory)) return
        historyNoticeShowing = true
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.history_notice_title)
            .setMessage(R.string.history_notice_message)
            .setPositiveButton(R.string.history_notice_keep_on) { _, _ ->
                prefs.historyEnabled =
                    HistoryNoticePolicy.historyEnabled(HistoryNoticePolicy.Choice.KEEP_ON)
            }
            .setNegativeButton(R.string.history_notice_turn_off) { _, _ ->
                prefs.historyEnabled =
                    HistoryNoticePolicy.historyEnabled(HistoryNoticePolicy.Choice.TURN_OFF)
            }
            .setOnDismissListener {
                historyNoticeShowing = false
                prefs.historyNoticeShown = true
                refreshSetup()
            }
            .show()
            .emphasize(android.content.DialogInterface.BUTTON_POSITIVE)
    }

    /**
     * The one-time auto-stop notice (see [AutoStopNoticePolicy]): the
     * same guards as the history notice — resumed, idle, microphone
     * granted, model ready — plus the ordering ones. The two dialogs
     * never stack: this one is not offered while the history notice is
     * showing, and not in the resume the history notice was dismissed
     * in; [historySettledAtResumeStart] is the history flag as this
     * resume began, so the history notice always lands in an earlier
     * resume than this one. The choice writes the auto-stop switch
     * immediately; dismissing the dialog any other way keeps the current
     * setting (on, at 15 seconds, by default). The shown flag is recorded
     * on dismissal either way, so the notice never appears twice.
     */
    private fun maybeShowAutoStopNotice() {
        if (!activityResumed || autoStopNoticeShowing || historyNoticeShowing) return
        // BUG-15: same no-stacking rule as the history notice above.
        if (!interruptedTakeSettledAtResumeStart) return
        if (prefs.autoStopNoticeShown) return
        if (DictationEvents.state != DictState.IDLE) return
        if (!micGranted()) return
        val modelReady = ModelCatalog.spec(prefs.modelId)?.let { modelRepository.isAvailable(it) } == true
        if (!modelReady) return
        if (!AutoStopNoticePolicy.shouldShow(prefs.autoStopNoticeShown, historySettledAtResumeStart)) return
        autoStopNoticeShowing = true
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.auto_stop_notice_title)
            .setMessage(getString(R.string.auto_stop_notice_message, prefs.autoStopSilenceSeconds))
            .setPositiveButton(R.string.auto_stop_notice_stop_for_me) { _, _ ->
                prefs.autoStopSilenceEnabled =
                    AutoStopNoticePolicy.autoStopEnabled(AutoStopNoticePolicy.Choice.STOP_FOR_ME)
            }
            .setNegativeButton(R.string.auto_stop_notice_tap_to_finish) { _, _ ->
                prefs.autoStopSilenceEnabled =
                    AutoStopNoticePolicy.autoStopEnabled(AutoStopNoticePolicy.Choice.TAP_TO_FINISH)
            }
            .setOnDismissListener {
                autoStopNoticeShowing = false
                prefs.autoStopNoticeShown = true
                refreshSetup()
            }
            .show()
            .emphasize(android.content.DialogInterface.BUTTON_POSITIVE)
    }

    /**
     * The one-time post-update notice (GAP-5, see [UpdatedNoticePolicy];
     * What's New since 2.3.20): shown when the version an in-app update
     * set out to install is the version now running. The pending flag
     * lives in SharedPreferences, so it survives the process death the
     * update itself causes and still fires when the app is next opened,
     * even days later. The flag is cleared as part of showing, so the
     * notice appears exactly once; a flag that does not match the
     * installed version is stale (the install did not land) and is
     * cleared with no notice.
     *
     * 2.3.20 adds a second trigger for the same notice: an update
     * installed another way (browser download, Play) writes no flag,
     * so a running version different from the settled version recorded
     * in [UpdateExperienceState] counts as the update. The settled
     * version is recorded silently the first time this build runs, so
     * a fresh install shows nothing.
     *
     * With release notes available — cached when the update was found
     * or downloaded, or fetched once for the running version's own
     * release when neither happened — the notice is the What's New
     * sheet (headline items + "See everything that changed"). Without
     * notes (including a failed fetch) it is the plain "You're
     * updated" notice, exactly as before.
     *
     * The notice never stacks with the history or auto-stop notices:
     * [historySettledAtResumeStart] and [autoStopSettledAtResumeStart]
     * are those notices' shown flags as this resume began, so when
     * either was still due at resume start this notice waits for a later
     * resume — the same discipline the auto-stop notice keeps toward the
     * history notice. Unlike those two it is not gated on microphone or
     * model setup: it reports a finished update, not a setup choice.
     */
    private fun maybeShowUpdatedNotice() {
        if (!activityResumed || updatedNoticeShowing || historyNoticeShowing || autoStopNoticeShowing) return
        // BUG-15: same no-stacking rule as the history notice above.
        if (!interruptedTakeSettledAtResumeStart) return
        if (DictationEvents.state != DictState.IDLE) return
        val installedVersion = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrNull() ?: return
        val pendingVersion = pendingUpdateVersion()
        val flagMatch = UpdatedNoticePolicy.shouldShow(pendingVersion, installedVersion)
        if (pendingVersion != null && !flagMatch) {
            // Stale flag: the pending update is not what is installed.
            // Clear it (and its cached notes) so neither can fire later.
            clearPendingUpdateVersion()
            updateState.clearNotesFor(pendingVersion)
        }
        val settledVersion = updateState.settledVersion
        if (settledVersion == null) {
            // First run of a build with the settled record: adopt the
            // running version silently — a fresh install is not news.
            updateState.settledVersion = installedVersion
            if (!flagMatch) return
        }
        val versionChanged = settledVersion != null && settledVersion != installedVersion
        if (!flagMatch && !versionChanged) return
        if (!historySettledAtResumeStart || !autoStopSettledAtResumeStart) return
        val notes = UpdateExperiencePolicy.notesToShow(updateState.notesFor(installedVersion), null)
        if (notes == null) {
            if (whatsNewFetchInFlight) return
            if (updateState.ownFetchAttemptedVersion != installedVersion) {
                // No cached notes: fetch this version's own release
                // notes once and let a later resume show the notice.
                // The attempt is recorded before the fetch starts, so a
                // failure (or a process death mid-fetch) falls back to
                // the plain notice below instead of fetching forever.
                updateState.ownFetchAttemptedVersion = installedVersion
                whatsNewFetchInFlight = true
                updater.fetchReleaseNotes("android-v$installedVersion") { body ->
                    whatsNewFetchInFlight = false
                    if (body != null) updateState.cacheNotes(installedVersion, body)
                    if (!isFinishing && !isDestroyed) refreshSetup()
                }
                return
            }
        }
        updatedNoticeShowing = true
        // Cleared and settled as part of showing, not on dismissal, so
        // the notice shows exactly once even if the process dies with
        // it on screen. The notes body is already captured above.
        clearPendingUpdateVersion()
        updateState.settledVersion = installedVersion
        if (notes != null) updateState.clearNotesFor(installedVersion)
        if (notes != null &&
            UpdateExperiencePolicy.presentation(notes) == UpdateExperiencePolicy.WhatsNewPresentation.SHEET
        ) {
            showWhatsNewNotice(installedVersion, notes)
        } else {
            // D9: the plain notice names the user's part — the first
            // headline change when notes exist, what the post-update
            // self-check (D4) found, and any action still owed or the
            // explicit "Nothing needed from you."
            val content = UpdatedNoticePolicy.noticeContent(
                topChange = notes?.let { UpdateExperiencePolicy.topItems(it).firstOrNull() },
                selfCheckOutcome = postUpdateSelfCheckOutcome,
            )
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.updated_notice_title)
                .setMessage(UpdatedNoticePolicy.messageBody(installedVersion, content))
                .setPositiveButton(R.string.updated_notice_got_it, null)
                .setOnDismissListener { updatedNoticeShowing = false }
                .show()
                .emphasize(android.content.DialogInterface.BUTTON_POSITIVE)
        }
    }

    /**
     * The What's New sheet: the release's headline items under a
     * "What's new in X" title, plus "See everything that changed"
     * when the full notes say more than the items — that tap swaps
     * this sheet for the scrollable full-notes view (never a browser
     * bounce). [updatedNoticeShowing] stays set across the swap; the
     * last dialog to dismiss clears it.
     */
    private fun showWhatsNewNotice(version: String, notesBody: String) {
        val topItems = UpdateExperiencePolicy.topItems(notesBody)
        val fullText = UpdateExperiencePolicy.fullNotesText(notesBody)
        val itemsText = topItems.joinToString("\n") { "• $it" }
        // D9: the sheet carries the user's part too — the self-check
        // line (D4) and the action owed or the explicit all-clear,
        // under the headline items.
        val content = UpdatedNoticePolicy.noticeContent(
            topChange = topItems.firstOrNull(),
            selfCheckOutcome = postUpdateSelfCheckOutcome,
        )
        val userPart = listOfNotNull(content.selfCheckLine, content.actionLine)
            .joinToString("\n")
        var openFullView = false
        val builder = MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.whats_new_title, version))
            .setMessage((if (topItems.isNotEmpty()) itemsText else fullText) + "\n\n" + userPart)
            .setPositiveButton(R.string.updated_notice_got_it, null)
            .setOnDismissListener {
                if (openFullView) showWhatsNewFullNotes(version, fullText)
                else updatedNoticeShowing = false
            }
        if (topItems.isNotEmpty() && fullText != itemsText) {
            builder.setNeutralButton(R.string.whats_new_see_all) { _, _ -> openFullView = true }
        }
        builder.show().emphasize(android.content.DialogInterface.BUTTON_POSITIVE)
    }

    /** The full release notes, cleaned to plain text, in a scrollable view. */
    private fun showWhatsNewFullNotes(version: String, fullText: String) {
        val d = resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        val textView = TextView(this).apply {
            setTextAppearance(R.style.Wren_Body)
            text = fullText
            setTextIsSelectable(true)
            setPadding(dp(24), dp(8), dp(24), 0)
        }
        val scroll = android.widget.ScrollView(this).apply { addView(textView) }
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.whats_new_title, version))
            .setView(scroll)
            .setPositiveButton(R.string.updated_notice_got_it, null)
            .setOnDismissListener { updatedNoticeShowing = false }
            .show()
            .emphasize(android.content.DialogInterface.BUTTON_POSITIVE)
    }

    /**
     * The automatic check's pop-up (see [UpdateAutoCheck]): the shared
     * update offer, shown only at a quiet moment — resumed, idle, no
     * one-time notice up, no offer already showing. Returns whether
     * the offer was presented; the caller records the announcement
     * only then. "Later" snoozes the version. The announcement also
     * posts the local notification when it can (see
     * [postUpdateAvailableNotification]).
     */
    internal fun showUpdateOffer(update: AppUpdater.UpdateInfo): Boolean {
        if (!activityResumed || updateOfferShowing) return false
        // G15 (Round 15, Stream G §4): the offer decision is the pure
        // policy's — a take, a notice flow, or first-run setup each
        // refuse it. Setup = the mic-permission card or the model-setup
        // card visible, or a model import running.
        val anyNotice = updatedNoticeShowing || historyNoticeShowing ||
            autoStopNoticeShowing || interruptedTakeNoticeShowing
        val setupInProgress = ModelImportJob.isRunning ||
            findViewById<View>(R.id.setup_card).visibility == View.VISIBLE ||
            findViewById<View>(R.id.model_setup_card).visibility == View.VISIBLE
        if (!UpdateExperiencePolicy.shouldOfferNow(
                recorderIdle = DictationEvents.state == DictState.IDLE,
                anyNoticeShowing = anyNotice,
                setupInProgress = setupInProgress,
            )
        ) {
            return false
        }
        updateOfferShowing = true
        UpdateOfferDialog.show(
            this,
            updater,
            update,
            onLater = { updateState.snoozedVersion = update.versionName },
            onDismiss = { updateOfferShowing = false },
            showMessage = { message(it) },
        )
        postUpdateAvailableNotification(update)
        return true
    }

    /**
     * The pop-up's notification twin. When the permission is already
     * granted the notification posts now. Otherwise it is requested
     * once, in context (the offer is on screen); a grant posts the
     * notification from [onRequestPermissionsResult], and a denial —
     * or a previous ask — leaves the pop-up as the only surface.
     */
    private fun postUpdateAvailableNotification(update: AppUpdater.UpdateInfo) {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            if (!updateState.notifPermissionRequested) {
                updateState.notifPermissionRequested = true
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 3)
            }
            return
        }
        updater.announceUpdateAvailable(update)
    }

    /** GAP-5: the version an in-flight update is installing, if any. */
    private fun pendingUpdateVersion(): String? =
        getSharedPreferences(UpdatedNoticePolicy.PREFS_FILE, android.content.Context.MODE_PRIVATE)
            .getString(UpdatedNoticePolicy.KEY_PENDING_VERSION, null)

    /** GAP-5: removes the pending-update flag from its preferences file. */
    private fun clearPendingUpdateVersion() {
        getSharedPreferences(UpdatedNoticePolicy.PREFS_FILE, android.content.Context.MODE_PRIVATE)
            .edit().remove(UpdatedNoticePolicy.KEY_PENDING_VERSION).apply()
    }

    /**
     * I-080: when first-run setup completes, the model card fades out
     * (opacity only, 200ms, cubic-bezier(0.23, 1, 0.32, 1)) instead of
     * vanishing in the frame the rest of the screen enables. Reduced
     * motion (animators off) keeps today's instant GONE.
     */
    private var setupCardWanted = true

    private fun fadeOutSetupCard(card: View) {
        if (!android.animation.ValueAnimator.areAnimatorsEnabled()) {
            if (!setupCardWanted) card.visibility = View.GONE
            return
        }
        card.animate().cancel()
        card.animate()
            .alpha(0f)
            .setDuration(200)
            .setInterpolator(android.view.animation.PathInterpolator(0.23f, 1f, 0.32f, 1f))
            .withEndAction {
                // A refresh during the fade may want the card back (a new
                // download started): the end action must not hide it then.
                if (!setupCardWanted) card.visibility = View.GONE
                card.alpha = 1f
            }
            .start()
    }

    private fun refreshModelSetup() {
        if (!::modelRepository.isInitialized) return
        val available = ModelCatalog.models.filter { modelRepository.isAvailable(it) }
        val selected = ModelCatalog.spec(prefs.modelId)
        val setupPending = ModelImportJob.hasResumableSetup(this)
        if (!setupPending && available.isNotEmpty() && selected !in available) prefs.modelId = available.first().id
        val ready = ModelCatalog.spec(prefs.modelId)?.let { modelRepository.isAvailable(it) } == true
        val card = findViewById<View>(R.id.model_setup_card)
        val showCard = ModelSetupPolicy.showSetup(available.map { it.id }.toSet(), setupPending)
        setupCardWanted = showCard
        if (showCard) {
            card.animate().cancel()
            card.alpha = 1f
            card.visibility = View.VISIBLE
        } else if (card.visibility == View.VISIBLE) {
            fadeOutSetupCard(card)
        }
        modelReadyNow = ready
        talk.isEnabled = DictationEvents.state != DictState.TRANSCRIBING && DictationEvents.state != DictState.DISCARDING && ready
        talk.isClickable = talk.isEnabled
        // B5: same busy-only ghosting rule as paintDisc.
        talk.alpha = if (DictationEvents.state == DictState.TRANSCRIBING ||
            DictationEvents.state == DictState.DISCARDING) 0.38f else 1f
        val label = findViewById<TextView>(R.id.model_setup_status)
        val bar = findViewById<ProgressBar>(R.id.model_setup_progress)
        val start = findViewById<Button>(R.id.model_setup_start)
        val pause = findViewById<Button>(R.id.model_setup_cancel)
        if (ModelImportJob.isRunning) {
            label.visibility = View.VISIBLE
            // D11: same stall honesty as the models page — a starved
            // setup download must not keep a plain "Downloading" face.
            label.text = if (ModelImportJob.downloadStalled) {
                "Download stalled — no data for 30 seconds. The downloaded part is kept and the download resumes from it."
            } else {
                ModelImportJob.status
            }
            bar.visibility = View.VISIBLE
            bar.isIndeterminate = ModelImportJob.progressPercent < 0
            if (!bar.isIndeterminate) bar.progress = ModelImportJob.progressPercent
            // D2 (Round 15): the disc's determinate arc tracks the same
            // progress while a first load is preparing.
            if (DictationEvents.state == DictState.PREPARING) paintDisc(DictationEvents.state)
            start.isEnabled = false
            start.text = "Setting up…"
            pause.visibility = View.VISIBLE
        } else {
            val status = ModelImportJob.status
            label.text = when {
                status.isNotBlank() -> status
                setupPending -> "Download paused"
                else -> ""
            }
            label.visibility = if (label.text.isNotBlank()) View.VISIBLE else View.GONE
            bar.visibility = View.GONE
            start.isEnabled = true
            start.text = if (setupPending) "Resume download" else "Download"
            pause.visibility = View.GONE
        }
        refreshIdleBand()
    }

    /**
     * F-01: model setup finishing is not a dictation-state change, so
     * onStateChanged never repaints the header or the hint — the main
     * screen kept saying "No speech model installed" (with the
     * setup-card hint under a now-enabled disc) after the setup card
     * itself had faded away. Refresh the idle band whenever the model
     * state is refreshed; this also covers returning to Main with the
     * model newly ready (e.g. setup finished on another screen).
     */
    private fun refreshIdleBand() {
        if (!::prefs.isInitialized || DictationEvents.state != DictState.IDLE) return
        updateIdleRecorderStatus()
        findViewById<TextView>(R.id.tv_hint).text =
            recorderPresentation(DictState.IDLE, modelReadyNow).hint
    }
    private fun toggleRecording() {
        when (DictationEvents.state) {
            DictState.IDLE -> {
                if (!micGranted()) { requestMic(); return }
                if (dirty && editor.text.isNotBlank()) {
                    MaterialAlertDialogBuilder(this).setTitle("Keep your edits?")
                        .setMessage("Copy, export or save your edits before replacing this transcript.")
                        .setNegativeButton("Keep editing", null)
                        .setPositiveButton("Replace") { _, _ -> dirty = false; beginRecording() }.show()
                } else beginRecording()
            }
            DictState.RECORDING, DictState.PREPARING -> stopRecording()
            DictState.TRANSCRIBING, DictState.DISCARDING -> Unit
        }
    }
    private fun beginRecording() {
        editor.clearFocus()
        androidx.core.view.WindowInsetsControllerCompat(window, window.decorView).hide(WindowInsetsCompat.Type.ime())
        try { startForegroundService(DictationService.startIntent(this)) }
        catch (_: Exception) { message("Could not start recording. Open ${Brand.NAME} and try again.") }
    }
    private fun stopRecording() { send(DictationService.stopIntent(this)) }
    private fun send(intent: Intent) {
        try { startService(intent) } catch (_: Exception) { message("Could not update recording. Reopen ${Brand.NAME} and try again.") }
    }
    private fun micGranted() = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    private fun requestMic() {
        if (askedMic && !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + packageName)))
        } else {
            askedMic = true
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
        }
    }
    private fun enableBubble() {
        if (!Settings.canDrawOverlays(this)) {
            pendingBubble = true
            try { startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + packageName))) }
            catch (_: Exception) { message("Open phone settings and allow ${Brand.NAME} to appear on top.") }
            refreshSetup()
            return
        }
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
        }
        try {
            prefs.bubbleEnabled = true
            startForegroundService(DictationService.setBubbleIntent(this, true))
        } catch (_: Exception) { prefs.bubbleEnabled = false; message("Could not enable the floating microphone. Try again.") }
        finally { PellinQuickSettingsTileService.requestRefresh(this) }
        refreshSetup()
    }
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        refreshSetup()
        if (requestCode == 1 && micGranted()) message("Microphone ready. Tap the record button to start recording.")
        if (requestCode == 1 && micGranted() && pendingBubble) { pendingBubble = false; enableBubble() }
        if (requestCode == 1 && !micGranted()) pendingBubble = false
        // 2.3.20: request code 3 is the update announcement's
        // POST_NOTIFICATIONS ask (see postUpdateAvailableNotification).
        // A grant posts the pending announcement's notification now.
        if (requestCode == 3 && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED &&
            ::updateState.isInitialized
        ) {
            updateState.foundUpdate()?.let { updater.announceUpdateAvailable(it) }
        }
    }
}

/**
 * Decides which history entry the editor binds to when a save lands.
 *
 * [pendingText] is the text of the take the editor was filled from whose
 * entry was still being written; when the save for that take arrives, the
 * editor binds to [savedId] — even if the user has already started editing
 * (the edit belongs to this take, and Save must update this entry). With no
 * pending take, an untouched editor showing exactly the saved text binds
 * as before. Anything else binds nothing: a text match alone never picks
 * an entry, because an earlier dictation may share the same words.
 * Pure decision, JVM-tested.
 */
internal fun editorBindingOnHistorySaved(
    pendingText: String?,
    editorText: String,
    dirty: Boolean,
    savedText: String,
    savedId: Long,
    currentId: Long?,
): Long? = when {
    // An editor already bound to an entry and being edited is never
    // rebound by another take's save, however the texts compare.
    currentId != null && dirty -> null
    pendingText != null && pendingText == savedText -> savedId
    !dirty && editorText == savedText -> savedId
    else -> null
}

/**
 * Save-time fallback for a take whose save callback was missed entirely
 * (its result was replayed after the entry already existed, and the replay
 * lookup also missed because the save was still in flight): the take's
 * entry is the FIRST entry created after [watermarkId] — the newest
 * history id that existed when the take was delivered — whose text is the
 * take's text. Later dictations, even identical ones, sit above it and are
 * never picked. Pure decision, JVM-tested.
 */
internal fun editorBindingAtSaveTime(
    entriesNewestFirst: List<HistoryEntry>,
    pendingText: String?,
    watermarkId: Long,
): Long? {
    if (pendingText == null) return null
    return entriesNewestFirst
        .filter { it.text == pendingText && it.id > watermarkId }
        .minByOrNull { it.id }
        ?.id
}
