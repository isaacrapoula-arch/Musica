package com.example

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.regex.Pattern

data class LyricLine(
    val timeMs: Long,
    val text: String
)

data class LyricsResult(
    val trackName: String,
    val artistName: String,
    val syncedLyrics: String?,
    val plainLyrics: String?,
    val durationSec: Long? = null,
    val sourceTag: String = "LRCLIB"
)

class LyricsNotificationListener : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        onNotificationsUpdated?.invoke()
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        if (instance === this) {
            instance = null
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        super.onNotificationPosted(sbn)
        if (sbn != null && hasMediaToken(sbn.notification)) {
            onNotificationsUpdated?.invoke()
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        super.onNotificationRemoved(sbn)
        if (sbn != null && hasMediaToken(sbn.notification)) {
            onNotificationsUpdated?.invoke()
        }
    }

    fun findMediaSessionTokens(): List<MediaSession.Token> {
        val tokens = mutableListOf<MediaSession.Token>()
        val notifications = try {
            activeNotifications
        } catch (_: Exception) {
            null
        } ?: return emptyList()

        for (sbn in notifications) {
            extractMediaToken(sbn.notification)?.let { tokens.add(it) }
        }
        return tokens
    }

    private fun hasMediaToken(notification: Notification?): Boolean {
        return extractMediaToken(notification) != null
    }

    @Suppress("DEPRECATION")
    private fun extractMediaToken(notification: Notification?): MediaSession.Token? {
        val extras = notification?.extras ?: return null
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            extras.getParcelable(Notification.EXTRA_MEDIA_SESSION, MediaSession.Token::class.java)
        } else {
            extras.getParcelable(Notification.EXTRA_MEDIA_SESSION)
        }
    }

    companion object {
        @Volatile
        var instance: LyricsNotificationListener? = null

        @Volatile
        var onNotificationsUpdated: (() -> Unit)? = null
    }
}

class MainActivity : ComponentActivity() {

    private lateinit var rootContainer: FrameLayout
    private lateinit var lyricsScrollView: ScrollView
    private lateinit var lyricsTextView: TextView
    private lateinit var controlsOverlay: LinearLayout
    private lateinit var permissionBanner: LinearLayout
    private lateinit var btnGrantPermission: Button
    private lateinit var micPermissionBanner: LinearLayout
    private lateinit var btnGrantMic: Button
    private lateinit var searchInput: EditText
    private lateinit var btnSearch: Button
    private lateinit var btnPlayPause: Button
    private lateinit var trackStatusText: TextView

    private val lyricsHandler = Handler(Looper.getMainLooper())
    private val networkExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val requestCounter = AtomicInteger(0)

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        updatePermissionBannerState()
        if (granted && isSyncedMode && syncedLines.isNotEmpty()) {
            startAutonomousAudioListening()
        }
    }

    private var mediaSessionManager: MediaSessionManager? = null
    private var activeController: MediaController? = null
    private var lastTrackKey: String? = null
    private var lastLoadedTrackLabel: String = ""

    private var syncedLines: List<LyricLine> = emptyList()
    private var lastDisplayedLineIndex: Int = Int.MIN_VALUE
    private var isSyncedMode: Boolean = false
    private var isEstimatedRhythmMode: Boolean = false

    // Autonomous audio-driven rhythm alignment state
    private var speechRecognizer: SpeechRecognizer? = null
    private var isAudioListeningActive: Boolean = false
    private var syncOffsetMs: Long = 0L
    private var rhythmRate: Double = 1.0
    private var rhythmRateOriginRawMs: Long = 0L
    private var lastHeardAnchorRawMs: Long = -1L
    private var lastHeardAnchorLineTimeMs: Long = -1L
    private var lastAutoLockRealtimeMs: Long = 0L

    // Fallback playback clock when a media player omits position/timestamp
    private var unknownPositionAnchorMs: Long = 0L

    // Manual preview playback state (used when searching a song directly)
    private var isManualMode: Boolean = false
    private var manualPlaying: Boolean = false
    private var manualBasePositionMs: Long = 0L
    private var manualPlaybackAnchorMs: Long = 0L

    private val syncRunnable = object : Runnable {
        override fun run() {
            if (!isSyncedMode || syncedLines.isEmpty()) return

            val currentPosMs = computeEffectivePlaybackPositionMs()
            val activeIndex = findActiveLyricIndex(syncedLines, currentPosMs)

            if (activeIndex != lastDisplayedLineIndex) {
                lastDisplayedLineIndex = activeIndex
                if (activeIndex >= 0) {
                    val lineText = syncedLines[activeIndex].text
                    if (lineText.isNotEmpty()) {
                        updateSyncedLyricText(lineText, isInstrumental = false)
                    } else {
                        updateSyncedLyricText("♪", isInstrumental = true)
                    }
                } else {
                    updateSyncedLyricText("♪", isInstrumental = true)
                }
            }

            if (controlsOverlay.visibility == View.VISIBLE && lastLoadedTrackLabel.isNotEmpty()) {
                val listeningTag = if (isAudioListeningActive) "  •  A ouvir" else ""
                trackStatusText.text = "$lastLoadedTrackLabel  •  ${formatTimeMs(currentPosMs)}$listeningTag"
            }

            lyricsHandler.postDelayed(this, SYNC_INTERVAL_MS)
        }
    }

    private val restartRecognizerRunnable = Runnable {
        if (shouldListenToAudio()) {
            beginSpeechRecognitionSession()
        }
    }

    private val sessionPollRunnable = object : Runnable {
        override fun run() {
            if (hasNotificationListenerPermission()) {
                refreshActiveMediaSessions()
            }
            lyricsHandler.postDelayed(this, SESSION_POLL_INTERVAL_MS)
        }
    }

    private val autoHideOverlayRunnable = Runnable {
        if (hasNotificationListenerPermission() && !searchInput.hasFocus()) {
            hideControlsOverlay()
        }
    }

    private val sessionsChangedListener =
        MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
            lyricsHandler.post {
                attachToBestController(controllers.orEmpty())
            }
        }

    private val mediaCallback = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadata?) {
            if (isManualMode) return
            handleMetadataUpdate(metadata)
        }

        override fun onPlaybackStateChanged(state: PlaybackState?) {
            if (isManualMode) return
            when (state?.state) {
                PlaybackState.STATE_PLAYING -> {
                    if (unknownPositionAnchorMs == 0L) {
                        unknownPositionAnchorMs = SystemClock.elapsedRealtime()
                    }
                    if (shouldListenToAudio()) {
                        startAutonomousAudioListening()
                    }
                }
                PlaybackState.STATE_PAUSED,
                PlaybackState.STATE_STOPPED -> {
                    stopAutonomousAudioListening()
                }
            }
            if (isSyncedMode && syncedLines.isNotEmpty()) {
                lyricsHandler.removeCallbacks(syncRunnable)
                lyricsHandler.post(syncRunnable)
            }
        }

        override fun onSessionDestroyed() {
            if (!isManualMode) {
                activeController = null
                lastTrackKey = null
                showBlackScreen()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.BLACK),
            navigationBarStyle = SystemBarStyle.dark(Color.BLACK)
        )
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)

        configureImmersiveBlackScreen()
        bindViews()
        applyWindowInsets()
        setupTvFocusVisuals()
        setupInteractions()
    }

    override fun onResume() {
        super.onResume()
        updatePermissionBannerState()
        LyricsNotificationListener.onNotificationsUpdated = {
            lyricsHandler.post { refreshActiveMediaSessions() }
        }
        if (hasNotificationListenerPermission()) {
            startMediaSessionTracking()
            lyricsHandler.removeCallbacks(sessionPollRunnable)
            lyricsHandler.postDelayed(sessionPollRunnable, SESSION_POLL_INTERVAL_MS)
        } else if (!isManualMode) {
            showControlsOverlay(autoHide = false)
        }

        if (isSyncedMode && syncedLines.isNotEmpty()) {
            lyricsHandler.removeCallbacks(syncRunnable)
            lyricsHandler.post(syncRunnable)
            if (shouldListenToAudio()) {
                startAutonomousAudioListening()
            }
        }
    }

    override fun onPause() {
        super.onPause()
        LyricsNotificationListener.onNotificationsUpdated = null
        stopAutonomousAudioListening()
        stopMediaSessionTracking()
        lyricsHandler.removeCallbacks(syncRunnable)
        lyricsHandler.removeCallbacks(sessionPollRunnable)
        lyricsHandler.removeCallbacks(autoHideOverlayRunnable)
    }

    override fun onDestroy() {
        super.onDestroy()
        LyricsNotificationListener.onNotificationsUpdated = null
        stopAutonomousAudioListening()
        stopMediaSessionTracking()
        lyricsHandler.removeCallbacksAndMessages(null)
        networkExecutor.shutdownNow()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER -> {
                if (controlsOverlay.visibility != View.VISIBLE) {
                    showControlsOverlay(autoHide = true)
                    return true
                }
                val focused = currentFocus
                val isOverlayControlFocused = focused == btnGrantPermission ||
                    focused == btnGrantMic ||
                    focused == searchInput ||
                    focused == btnSearch ||
                    focused == btnPlayPause
                if (!isOverlayControlFocused) {
                    hideControlsOverlay()
                    return true
                }
            }

            KeyEvent.KEYCODE_BACK -> {
                if (controlsOverlay.visibility == View.VISIBLE) {
                    hideControlsOverlay()
                    return true
                }
            }

            KeyEvent.KEYCODE_DPAD_UP -> {
                if (controlsOverlay.visibility != View.VISIBLE && !isSyncedMode) {
                    lyricsScrollView.smoothScrollBy(0, -dpToPx(96))
                    return true
                }
            }

            KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (controlsOverlay.visibility != View.VISIBLE && !isSyncedMode) {
                    lyricsScrollView.smoothScrollBy(0, dpToPx(96))
                    return true
                }
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun configureImmersiveBlackScreen() {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.isAppearanceLightStatusBars = false
        controller.isAppearanceLightNavigationBars = false
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    private fun bindViews() {
        rootContainer = findViewById(R.id.rootContainer)
        lyricsScrollView = findViewById(R.id.lyricsScrollView)
        lyricsTextView = findViewById(R.id.lyricsTextView)
        controlsOverlay = findViewById(R.id.controlsOverlay)
        permissionBanner = findViewById(R.id.permissionBanner)
        btnGrantPermission = findViewById(R.id.btnGrantPermission)
        micPermissionBanner = findViewById(R.id.micPermissionBanner)
        btnGrantMic = findViewById(R.id.btnGrantMic)
        searchInput = findViewById(R.id.searchInput)
        btnSearch = findViewById(R.id.btnSearch)
        btnPlayPause = findViewById(R.id.btnPlayPause)
        trackStatusText = findViewById(R.id.trackStatusText)
    }

    private fun applyWindowInsets() {
        val baseOverlayPaddingBottom = controlsOverlay.paddingBottom
        val baseOverlayPaddingTop = controlsOverlay.paddingTop
        val baseLyricsPaddingTop = lyricsTextView.paddingTop
        val baseLyricsPaddingBottom = lyricsTextView.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime()
            )
            lyricsTextView.setPadding(
                lyricsTextView.paddingLeft,
                baseLyricsPaddingTop + bars.top,
                lyricsTextView.paddingRight,
                baseLyricsPaddingBottom + bars.bottom
            )
            controlsOverlay.setPadding(
                controlsOverlay.paddingLeft,
                baseOverlayPaddingTop,
                controlsOverlay.paddingRight,
                baseOverlayPaddingBottom + bars.bottom
            )
            insets
        }
    }

    private fun setupTvFocusVisuals() {
        applyFocusStyle(
            view = btnGrantPermission,
            normalFillColor = Color.parseColor("#E8ECF2"),
            focusedFillColor = Color.WHITE,
            focusedStrokeColor = Color.parseColor("#00E5FF"),
            scaleOnFocus = 1.07f
        )
        applyFocusStyle(
            view = btnGrantMic,
            normalFillColor = Color.parseColor("#252A34"),
            focusedFillColor = Color.parseColor("#353D4D"),
            focusedStrokeColor = Color.parseColor("#00E5FF"),
            scaleOnFocus = 1.07f
        )
        applyFocusStyle(
            view = searchInput,
            normalFillColor = Color.parseColor("#1A1D24"),
            focusedFillColor = Color.parseColor("#242936"),
            focusedStrokeColor = Color.parseColor("#00E5FF"),
            scaleOnFocus = 1.02f
        )
        applyFocusStyle(
            view = btnSearch,
            normalFillColor = Color.parseColor("#252A34"),
            focusedFillColor = Color.parseColor("#353D4D"),
            focusedStrokeColor = Color.parseColor("#00E5FF"),
            scaleOnFocus = 1.07f
        )
        applyFocusStyle(
            view = btnPlayPause,
            normalFillColor = Color.parseColor("#252A34"),
            focusedFillColor = Color.parseColor("#353D4D"),
            focusedStrokeColor = Color.parseColor("#00E5FF"),
            scaleOnFocus = 1.08f
        )
    }

    private fun applyFocusStyle(
        view: View,
        normalFillColor: Int,
        focusedFillColor: Int,
        focusedStrokeColor: Int,
        scaleOnFocus: Float
    ) {
        val cornerRadiusPx = dpToPx(10).toFloat()
        val strokeWidthPx = dpToPx(3)

        val focusedDrawable = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = cornerRadiusPx
            setColor(focusedFillColor)
            setStroke(strokeWidthPx, focusedStrokeColor)
        }
        val normalDrawable = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = cornerRadiusPx
            setColor(normalFillColor)
            setStroke(dpToPx(1), Color.parseColor("#33FFFFFF"))
        }

        val stateList = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focusedDrawable)
            addState(intArrayOf(android.R.attr.state_selected), focusedDrawable)
            addState(intArrayOf(), normalDrawable)
        }
        view.background = stateList

        view.setOnFocusChangeListener { target, hasFocus ->
            val scale = if (hasFocus) scaleOnFocus else 1.0f
            target.animate()
                .scaleX(scale)
                .scaleY(scale)
                .setDuration(120L)
                .start()
            target.elevation = if (hasFocus) dpToPx(8).toFloat() else 0f
            if (hasFocus && controlsOverlay.visibility == View.VISIBLE) {
                scheduleOverlayAutoHide()
            }
        }
    }

    private fun setupInteractions() {
        val toggleControls = View.OnClickListener {
            if (controlsOverlay.visibility == View.VISIBLE) {
                hideControlsOverlay()
            } else {
                showControlsOverlay(autoHide = true)
            }
        }
        rootContainer.setOnClickListener(toggleControls)
        lyricsTextView.setOnClickListener(toggleControls)

        btnGrantPermission.setOnClickListener {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }

        btnGrantMic.setOnClickListener {
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }

        btnSearch.setOnClickListener {
            triggerManualSearch()
        }

        searchInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                triggerManualSearch()
                true
            } else {
                false
            }
        }

        btnPlayPause.setOnClickListener {
            if (!isManualMode || !isSyncedMode) return@setOnClickListener
            if (manualPlaying) {
                manualBasePositionMs = resolveCurrentPlaybackPositionMs()
                manualPlaying = false
                btnPlayPause.text = "▶"
                stopAutonomousAudioListening()
            } else {
                manualPlaybackAnchorMs = SystemClock.elapsedRealtime()
                manualPlaying = true
                btnPlayPause.text = "❚❚"
                lyricsHandler.removeCallbacks(syncRunnable)
                lyricsHandler.post(syncRunnable)
                if (shouldListenToAudio()) {
                    startAutonomousAudioListening()
                }
            }
            scheduleOverlayAutoHide()
        }
    }

    private fun showControlsOverlay(autoHide: Boolean) {
        updatePermissionBannerState()
        controlsOverlay.visibility = View.VISIBLE
        requestOverlayFocus()
        if (autoHide) {
            scheduleOverlayAutoHide()
        } else {
            lyricsHandler.removeCallbacks(autoHideOverlayRunnable)
        }
    }

    private fun hideControlsOverlay() {
        controlsOverlay.visibility = View.GONE
        hideKeyboard()
        currentFocus?.clearFocus()
        lyricsHandler.removeCallbacks(autoHideOverlayRunnable)
    }

    private fun requestOverlayFocus() {
        controlsOverlay.post {
            when {
                permissionBanner.visibility == View.VISIBLE -> btnGrantPermission.requestFocus()
                micPermissionBanner.visibility == View.VISIBLE -> btnGrantMic.requestFocus()
                btnPlayPause.visibility == View.VISIBLE -> btnPlayPause.requestFocus()
                else -> btnSearch.requestFocus()
            }
        }
    }

    private fun triggerManualSearch() {
        val typed = searchInput.text?.toString()?.trim().orEmpty()
        val query = if (typed.isNotEmpty()) typed else DEFAULT_TEST_QUERY
        if (typed.isEmpty()) {
            searchInput.setText(query)
        }

        hideKeyboard()
        searchInput.clearFocus()
        isManualMode = true
        manualPlaying = false
        manualBasePositionMs = 0L
        btnPlayPause.visibility = View.GONE
        trackStatusText.text = getString(R.string.status_searching, query)
        fetchLyricsByQuery(query)
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(searchInput.windowToken, 0)
    }

    private fun scheduleOverlayAutoHide() {
        lyricsHandler.removeCallbacks(autoHideOverlayRunnable)
        lyricsHandler.postDelayed(autoHideOverlayRunnable, OVERLAY_AUTO_HIDE_MS)
    }

    private fun dpToPx(dp: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            dp.toFloat(),
            resources.displayMetrics
        ).toInt()
    }

    private fun hasNotificationListenerPermission(): Boolean {
        val component = ComponentName(this, LyricsNotificationListener::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            if (nm != null && nm.isNotificationListenerAccessGranted(component)) {
                return true
            }
        }
        val enabledListeners = Settings.Secure.getString(
            contentResolver,
            "enabled_notification_listeners"
        ) ?: return false
        return enabledListeners.contains(component.flattenToString()) ||
            enabledListeners.contains(component.flattenToShortString())
    }

    private fun hasRecordAudioPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun isSpeechRecognitionAvailable(): Boolean {
        return try {
            SpeechRecognizer.isRecognitionAvailable(this)
        } catch (_: Exception) {
            false
        }
    }

    private fun updatePermissionBannerState() {
        val notifGranted = hasNotificationListenerPermission()
        permissionBanner.visibility = if (notifGranted) View.GONE else View.VISIBLE

        val showMicBanner = !hasRecordAudioPermission() && isSpeechRecognitionAvailable()
        micPermissionBanner.visibility = if (showMicBanner) View.VISIBLE else View.GONE
    }

    private fun shouldListenToAudio(): Boolean {
        if (!isSyncedMode || syncedLines.isEmpty()) return false
        if (!hasRecordAudioPermission() || !isSpeechRecognitionAvailable()) return false
        if (isManualMode) return manualPlaying
        val state = activeController?.playbackState?.state
        return state == null || state == PlaybackState.STATE_PLAYING
    }

    private fun startAutonomousAudioListening() {
        if (!shouldListenToAudio()) return
        if (isAudioListeningActive) return

        lyricsHandler.removeCallbacks(restartRecognizerRunnable)
        beginSpeechRecognitionSession()
    }

    private fun beginSpeechRecognitionSession() {
        if (!shouldListenToAudio()) {
            stopAutonomousAudioListening()
            return
        }

        try {
            if (speechRecognizer == null) {
                speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
                    setRecognitionListener(audioRecognitionListener)
                }
            }

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(
                    RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                )
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            }

            isAudioListeningActive = true
            speechRecognizer?.startListening(intent)
        } catch (_: Exception) {
            isAudioListeningActive = false
            scheduleRecognizerRestart(RECOGNIZER_ERROR_BACKOFF_MS)
        }
    }

    private fun stopAutonomousAudioListening() {
        isAudioListeningActive = false
        lyricsHandler.removeCallbacks(restartRecognizerRunnable)
        try {
            speechRecognizer?.cancel()
            speechRecognizer?.destroy()
        } catch (_: Exception) {
            // Ignore teardown errors
        }
        speechRecognizer = null
    }

    private fun scheduleRecognizerRestart(delayMs: Long) {
        lyricsHandler.removeCallbacks(restartRecognizerRunnable)
        if (shouldListenToAudio()) {
            lyricsHandler.postDelayed(restartRecognizerRunnable, delayMs)
        }
    }

    private val audioRecognitionListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) = Unit
        override fun onBeginningOfSpeech() = Unit
        override fun onRmsChanged(rmsdB: Float) = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() = Unit
        override fun onEvent(eventType: Int, params: Bundle?) = Unit

        override fun onPartialResults(partialResults: Bundle?) {
            val phrases = partialResults
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                .orEmpty()
            handleHeardVocalPhrases(phrases)
        }

        override fun onResults(results: Bundle?) {
            val phrases = results
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                .orEmpty()
            handleHeardVocalPhrases(phrases)
            isAudioListeningActive = false
            scheduleRecognizerRestart(RECOGNIZER_RESTART_MS)
        }

        override fun onError(error: Int) {
            isAudioListeningActive = false
            if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                stopAutonomousAudioListening()
                updatePermissionBannerState()
                return
            }
            val backoff = when (error) {
                SpeechRecognizer.ERROR_NO_MATCH,
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> RECOGNIZER_RESTART_MS
                else -> RECOGNIZER_ERROR_BACKOFF_MS
            }
            scheduleRecognizerRestart(backoff)
        }
    }

    internal fun handleHeardVocalPhrases(phrases: List<String>) {
        if (!isSyncedMode || syncedLines.isEmpty() || phrases.isEmpty()) return

        val nowRealtime = SystemClock.elapsedRealtime()
        if (lastAutoLockRealtimeMs > 0L && nowRealtime - lastAutoLockRealtimeMs < AUDIO_LOCK_COOLDOWN_MS) return

        val currentEffectivePosMs = computeEffectivePlaybackPositionMs()
        val matchedIndex = matchHeardLyricsToLine(
            heardPhrases = phrases,
            lines = syncedLines,
            currentPosMs = currentEffectivePosMs
        )
        if (matchedIndex < 0) return

        val rawPosMs = resolveCurrentPlaybackPositionMs()
        applyAutonomousAlignment(matchedIndex = matchedIndex, rawPosMs = rawPosMs)
        lastAutoLockRealtimeMs = nowRealtime.coerceAtLeast(1L)
    }

    internal fun applyAutonomousAlignment(matchedIndex: Int, rawPosMs: Long) {
        if (matchedIndex !in syncedLines.indices) return
        val targetLineTimeMs = syncedLines[matchedIndex].timeMs

        // For rhythm-estimated web lyrics, autonomously calibrate tempo rate across two vocal anchors
        if (isEstimatedRhythmMode && lastHeardAnchorRawMs >= 0L && lastHeardAnchorLineTimeMs >= 0L) {
            val deltaRawMs = rawPosMs - lastHeardAnchorRawMs
            val deltaLineMs = targetLineTimeMs - lastHeardAnchorLineTimeMs
            if (deltaRawMs >= 4_000L && deltaLineMs >= 5_000L) {
                val measuredRate = (deltaLineMs.toDouble() / deltaRawMs.toDouble())
                    .coerceIn(0.75, 1.35)
                rhythmRate = (rhythmRate * 0.4) + (measuredRate * 0.6)
                rhythmRateOriginRawMs = rawPosMs
            }
        }

        val scaledRawPos = scaleRawPositionMs(rawPosMs)
        syncOffsetMs = (targetLineTimeMs - scaledRawPos).coerceIn(-120_000L, 120_000L)

        lastHeardAnchorRawMs = rawPosMs
        lastHeardAnchorLineTimeMs = targetLineTimeMs

        // Immediately snap TextView to the exact heard lyric line and continue advancing in rhythm
        lastDisplayedLineIndex = Int.MIN_VALUE
        lyricsHandler.removeCallbacks(syncRunnable)
        lyricsHandler.post(syncRunnable)
    }

    private fun scaleRawPositionMs(rawPosMs: Long): Long {
        if (!isEstimatedRhythmMode || rhythmRate == 1.0) {
            return rawPosMs
        }
        val delta = rawPosMs - rhythmRateOriginRawMs
        return (rhythmRateOriginRawMs + (delta * rhythmRate).toLong()).coerceAtLeast(0L)
    }

    internal fun computeEffectivePlaybackPositionMs(): Long {
        val rawPosMs = resolveCurrentPlaybackPositionMs()
        return (scaleRawPositionMs(rawPosMs) + syncOffsetMs).coerceAtLeast(0L)
    }

    private fun startMediaSessionTracking() {
        val manager = getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager
            ?: return
        mediaSessionManager = manager
        val listenerComponent = ComponentName(this, LyricsNotificationListener::class.java)
        try {
            manager.addOnActiveSessionsChangedListener(
                sessionsChangedListener,
                listenerComponent,
                lyricsHandler
            )
            refreshActiveMediaSessions()
        } catch (_: SecurityException) {
            updatePermissionBannerState()
        }
    }

    private fun refreshActiveMediaSessions() {
        val manager = mediaSessionManager
            ?: (getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager)
            ?: return
        val listenerComponent = ComponentName(this, LyricsNotificationListener::class.java)

        val controllers = mutableListOf<MediaController>()
        try {
            controllers.addAll(manager.getActiveSessions(listenerComponent))
        } catch (_: SecurityException) {
            updatePermissionBannerState()
            return
        }

        if (controllers.isEmpty()) {
            val tokens = LyricsNotificationListener.instance?.findMediaSessionTokens().orEmpty()
            for (token in tokens) {
                try {
                    controllers.add(MediaController(this, token))
                } catch (_: Exception) {
                    // Ignore inaccessible tokens
                }
            }
        }

        attachToBestController(controllers)
    }

    private fun stopMediaSessionTracking() {
        try {
            mediaSessionManager?.removeOnActiveSessionsChangedListener(sessionsChangedListener)
        } catch (_: Exception) {
            // Ignore cleanup exceptions
        }
        activeController?.unregisterCallback(mediaCallback)
        activeController = null
    }

    private fun attachToBestController(controllers: List<MediaController>) {
        val hasPlayingMedia = controllers.any {
            it.playbackState?.state == PlaybackState.STATE_PLAYING
        }
        if (isManualMode && !hasPlayingMedia) {
            return
        }

        val playingController = controllers.firstOrNull {
            it.playbackState?.state == PlaybackState.STATE_PLAYING
        } ?: controllers.firstOrNull {
            it.metadata != null
        } ?: controllers.firstOrNull()

        if (playingController == null) {
            activeController?.unregisterCallback(mediaCallback)
            activeController = null
            if (!isManualMode) {
                lastTrackKey = null
                showBlackScreen()
            }
            return
        }

        if (playingController.playbackState?.state == PlaybackState.STATE_PLAYING) {
            isManualMode = false
            btnPlayPause.visibility = View.GONE
        }

        if (activeController?.sessionToken != playingController.sessionToken) {
            activeController?.unregisterCallback(mediaCallback)
            activeController = playingController
            playingController.registerCallback(mediaCallback, lyricsHandler)
        }

        handleMetadataUpdate(playingController.metadata)
    }

    private fun handleMetadataUpdate(metadata: MediaMetadata?) {
        val rawTitle = firstNonBlank(
            metadata?.getString(MediaMetadata.METADATA_KEY_TITLE),
            metadata?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
        )
        val rawArtist = firstNonBlank(
            metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST),
            metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST),
            metadata?.getString(MediaMetadata.METADATA_KEY_AUTHOR),
            metadata?.getString(MediaMetadata.METADATA_KEY_COMPOSER),
            metadata?.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE)
        )
        val album = metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM)?.trim().orEmpty()
        val durationMs = metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L

        if (rawTitle.isEmpty()) {
            lastTrackKey = null
            showBlackScreen()
            return
        }

        val trackKey = "$rawArtist|$rawTitle|$album"
        if (trackKey == lastTrackKey) {
            if (isSyncedMode && syncedLines.isNotEmpty()) {
                lyricsHandler.removeCallbacks(syncRunnable)
                lyricsHandler.post(syncRunnable)
            }
            return
        }

        lastTrackKey = trackKey
        unknownPositionAnchorMs = SystemClock.elapsedRealtime()
        lastLoadedTrackLabel = if (rawArtist.isNotEmpty()) "$rawArtist — $rawTitle" else rawTitle
        trackStatusText.text = getString(R.string.status_searching, lastLoadedTrackLabel)

        fetchLyricsForTrack(
            trackName = rawTitle,
            artistName = rawArtist,
            albumName = album,
            durationSec = if (durationMs > 0L) durationMs / 1000L else null
        )
    }

    private fun fetchLyricsForTrack(
        trackName: String,
        artistName: String,
        albumName: String,
        durationSec: Long?
    ) {
        val requestId = requestCounter.incrementAndGet()

        networkExecutor.execute {
            val result = findLyricsForTrackSync(trackName, artistName, albumName, durationSec)

            lyricsHandler.post {
                if (requestId != requestCounter.get()) return@post
                if (result == null) {
                    trackStatusText.text = getString(R.string.status_not_found, lastLoadedTrackLabel)
                }
                applyLyricsResult(result)
            }
        }
    }

    internal fun findLyricsForTrackSync(
        trackName: String,
        artistName: String,
        albumName: String,
        durationSec: Long?
    ): LyricsResult? {
        var resolvedTitle = cleanTrackMetadata(trackName)
        var resolvedArtist = cleanArtistMetadata(artistName)

        if (resolvedArtist.isBlank() && resolvedTitle.contains(" - ")) {
            val parts = resolvedTitle.split(" - ", limit = 2)
            resolvedArtist = cleanArtistMetadata(parts[0])
            resolvedTitle = cleanTrackMetadata(parts[1])
        } else if (resolvedArtist.isNotBlank() && resolvedTitle.contains(" - ")) {
            val parts = resolvedTitle.split(" - ", limit = 2)
            if (artistMatches(resolvedArtist, parts[0])) {
                resolvedTitle = cleanTrackMetadata(parts[1])
            }
        }

        val lrcResult =
            requestLrcLibGet(trackName, artistName, albumName, durationSec, resolvedArtist)
                ?: requestLrcLibGet(resolvedTitle, resolvedArtist, "", durationSec, resolvedArtist)
                ?: requestLrcLibGet(resolvedTitle, resolvedArtist, "", null, resolvedArtist)
                ?: requestLrcLibSearchByFields(resolvedTitle, resolvedArtist, durationSec)
                ?: requestLrcLibSearch(
                    query = "$resolvedArtist $resolvedTitle".trim(),
                    expectedTrack = resolvedTitle,
                    expectedArtist = resolvedArtist,
                    expectedDurationSec = durationSec
                )
                ?: if (resolvedArtist.isBlank() && resolvedTitle.isNotBlank()) {
                    requestLrcLibSearch(
                        query = resolvedTitle,
                        expectedTrack = resolvedTitle,
                        expectedArtist = "",
                        expectedDurationSec = durationSec
                    )
                } else {
                    null
                }

        // If LRCLIB already returned genuine timestamped syncedLyrics, use it immediately
        if (lrcResult != null && !lrcResult.syncedLyrics.isNullOrBlank()) {
            return lrcResult.copy(durationSec = durationSec ?: lrcResult.durationSec)
        }

        // Fallback Web search: resolve canonical artist/title/duration & search public web lyrics
        val webResult = searchWebLyricsFallback(
            resolvedTitle = resolvedTitle,
            resolvedArtist = resolvedArtist,
            durationSec = durationSec
        )
        if (webResult != null && !webResult.syncedLyrics.isNullOrBlank()) {
            return webResult
        }

        return lrcResult?.copy(durationSec = durationSec ?: lrcResult.durationSec) ?: webResult
    }

    private fun fetchLyricsByQuery(query: String) {
        val requestId = requestCounter.incrementAndGet()

        networkExecutor.execute {
            val result = if (query.contains(" - ")) {
                val parts = query.split(" - ", limit = 2)
                findLyricsForTrackSync(
                    trackName = parts[1].trim(),
                    artistName = parts[0].trim(),
                    albumName = "",
                    durationSec = null
                )
            } else {
                val lrc = requestLrcLibSearch(query = query, rawQuery = query)
                if (lrc != null && !lrc.syncedLyrics.isNullOrBlank()) {
                    lrc
                } else {
                    searchWebLyricsByFreeQuery(query) ?: lrc
                }
            }
            lyricsHandler.post {
                if (requestId != requestCounter.get()) return@post
                if (result == null) {
                    trackStatusText.text = getString(R.string.status_not_found, query)
                }
                applyLyricsResult(result)
            }
        }
    }

    internal fun applyLyricsResult(result: LyricsResult?) {
        lyricsHandler.removeCallbacks(syncRunnable)
        lastDisplayedLineIndex = Int.MIN_VALUE

        if (result == null) {
            showBlackScreen()
            return
        }

        val parsedSynced = result.syncedLyrics
            ?.takeIf { it.isNotBlank() }
            ?.let { parseLrc(it) }
            .orEmpty()

        val activeDurationMs = resolveTrackDurationMs(result)
        val rhythmSyncedFromPlain = if (parsedSynced.isEmpty() && !result.plainLyrics.isNullOrBlank()) {
            synthesizeRhythmSyncedLines(result.plainLyrics, activeDurationMs)
        } else {
            emptyList()
        }

        val effectiveLines = if (parsedSynced.isNotEmpty()) parsedSynced else rhythmSyncedFromPlain

        if (effectiveLines.isNotEmpty()) {
            // Real-time Handler sync (genuine LRC or autonomous audio-aligned Web/plain rhythm)
            syncedLines = effectiveLines
            isSyncedMode = true
            isEstimatedRhythmMode = parsedSynced.isEmpty()
            resetAutonomousAlignmentState()

            lyricsTextView.textSize = 44f
            lyricsTextView.setTextColor(Color.WHITE)
            lyricsTextView.gravity = Gravity.CENTER
            lyricsScrollView.scrollTo(0, 0)

            val modeBadge = if (parsedSynced.isNotEmpty()) {
                result.sourceTag
            } else {
                "${result.sourceTag} • Auto-Ritmo"
            }
            val label = listOf(result.artistName, result.trackName)
                .filter { it.isNotBlank() }
                .joinToString(" — ")
            if (label.isNotEmpty()) {
                lastLoadedTrackLabel = "$label ($modeBadge)"
                trackStatusText.text = lastLoadedTrackLabel
            }

            if (isManualMode) {
                val firstLyricTimeMs = effectiveLines.firstOrNull { it.text.isNotBlank() }?.timeMs ?: 0L
                manualBasePositionMs = firstLyricTimeMs
                manualPlaybackAnchorMs = SystemClock.elapsedRealtime()
                manualPlaying = true
                btnPlayPause.visibility = View.VISIBLE
                btnPlayPause.text = "❚❚"
            }

            hideControlsOverlay()
            lyricsHandler.post(syncRunnable)
            if (shouldListenToAudio()) {
                startAutonomousAudioListening()
            }
        } else if (!result.plainLyrics.isNullOrBlank()) {
            // Single-line / non-splittable plain lyrics fallback
            stopAutonomousAudioListening()
            syncedLines = emptyList()
            isSyncedMode = false
            isEstimatedRhythmMode = false
            resetAutonomousAlignmentState()
            btnPlayPause.visibility = View.GONE

            lyricsTextView.animate().cancel()
            lyricsTextView.alpha = 1f
            lyricsTextView.textSize = 26f
            lyricsTextView.setTextColor(Color.parseColor("#E6E6E6"))
            lyricsTextView.gravity = Gravity.CENTER_HORIZONTAL
            lyricsTextView.text = result.plainLyrics.trim()
            lyricsScrollView.scrollTo(0, 0)
            hideControlsOverlay()
        } else {
            // Nothing found: keep screen completely black
            showBlackScreen()
        }
    }

    private fun resetAutonomousAlignmentState() {
        syncOffsetMs = 0L
        rhythmRate = 1.0
        rhythmRateOriginRawMs = 0L
        lastHeardAnchorRawMs = -1L
        lastHeardAnchorLineTimeMs = -1L
        lastAutoLockRealtimeMs = 0L
    }

    private fun resolveTrackDurationMs(result: LyricsResult): Long {
        val controllerDuration = activeController?.metadata
            ?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
        if (controllerDuration > 10_000L) {
            return controllerDuration
        }
        val resultDuration = (result.durationSec ?: 0L) * 1000L
        if (resultDuration > 10_000L) {
            return resultDuration
        }
        return 0L
    }

    private fun showBlackScreen() {
        stopAutonomousAudioListening()
        lyricsHandler.removeCallbacks(syncRunnable)
        syncedLines = emptyList()
        isSyncedMode = false
        isEstimatedRhythmMode = false
        resetAutonomousAlignmentState()
        lastDisplayedLineIndex = Int.MIN_VALUE
        manualPlaying = false
        btnPlayPause.visibility = View.GONE

        lyricsTextView.animate().cancel()
        lyricsTextView.alpha = 1f
        lyricsTextView.text = ""
        lyricsScrollView.scrollTo(0, 0)
        hideControlsOverlay()
    }

    private fun updateSyncedLyricText(newText: String, isInstrumental: Boolean) {
        lyricsTextView.animate().cancel()
        val targetAlpha = if (isInstrumental) 0.45f else 1f
        lyricsTextView.alpha = if (isInstrumental) 0.2f else 0.35f
        lyricsTextView.text = newText
        lyricsTextView.animate()
            .alpha(targetAlpha)
            .setDuration(140L)
            .start()
    }

    private fun resolveCurrentPlaybackPositionMs(): Long {
        if (isManualMode) {
            return if (manualPlaying) {
                manualBasePositionMs + (SystemClock.elapsedRealtime() - manualPlaybackAnchorMs)
            } else {
                manualBasePositionMs
            }
        }

        val state = activeController?.playbackState ?: return 0L
        val rawPos = state.position
        val isPlaying = state.state == PlaybackState.STATE_PLAYING

        if (rawPos == PlaybackState.PLAYBACK_POSITION_UNKNOWN || rawPos < 0L) {
            return if (isPlaying && unknownPositionAnchorMs > 0L) {
                (SystemClock.elapsedRealtime() - unknownPositionAnchorMs).coerceAtLeast(0L)
            } else {
                0L
            }
        }

        if (!isPlaying) {
            return rawPos
        }

        val lastUpdate = state.lastPositionUpdateTime
        if (lastUpdate <= 0L) {
            return if (unknownPositionAnchorMs > 0L) {
                rawPos + (SystemClock.elapsedRealtime() - unknownPositionAnchorMs).coerceAtLeast(0L)
            } else {
                rawPos
            }
        }

        val elapsed = (SystemClock.elapsedRealtime() - lastUpdate).coerceAtLeast(0L)
        val speed = if (state.playbackSpeed > 0f) state.playbackSpeed else 1.0f
        return (rawPos + (elapsed * speed).toLong()).coerceAtLeast(0L)
    }

    private fun requestLrcLibGet(
        trackName: String,
        artistName: String,
        albumName: String,
        durationSec: Long?,
        expectedArtist: String = artistName
    ): LyricsResult? {
        if (trackName.isBlank() || artistName.isBlank()) return null

        val params = mutableListOf<String>()
        params.add("track_name=${urlEncode(trackName)}")
        params.add("artist_name=${urlEncode(artistName)}")
        if (albumName.isNotBlank()) {
            params.add("album_name=${urlEncode(albumName)}")
        }
        if (durationSec != null && durationSec > 0L) {
            params.add("duration=$durationSec")
        }

        val responseBody = executeHttpGet("$LRCLIB_BASE_URL/api/get?${params.joinToString("&")}")
            ?: return null

        return try {
            val item = parseLyricsJsonObject(JSONObject(responseBody))
            val hasLyrics = !item.syncedLyrics.isNullOrBlank() || !item.plainLyrics.isNullOrBlank()
            val matchesAuthor = expectedArtist.isBlank() || artistMatches(expectedArtist, item.artistName)
            if (hasLyrics && matchesAuthor) item else null
        } catch (_: Exception) {
            null
        }
    }

    private fun requestLrcLibSearchByFields(
        trackName: String,
        artistName: String,
        durationSec: Long? = null
    ): LyricsResult? {
        if (trackName.isBlank()) return null

        val params = mutableListOf<String>()
        params.add("track_name=${urlEncode(trackName)}")
        if (artistName.isNotBlank()) {
            params.add("artist_name=${urlEncode(artistName)}")
        }

        val responseBody = executeHttpGet("$LRCLIB_BASE_URL/api/search?${params.joinToString("&")}")
            ?: return null
        return selectBestSearchResult(
            responseBody = responseBody,
            expectedTrack = trackName,
            expectedArtist = artistName,
            expectedDurationSec = durationSec
        )
    }

    internal fun requestLrcLibSearch(
        query: String,
        expectedTrack: String = "",
        expectedArtist: String = "",
        expectedDurationSec: Long? = null,
        rawQuery: String = query
    ): LyricsResult? {
        if (query.isBlank()) return null

        val responseBody = executeHttpGet("$LRCLIB_BASE_URL/api/search?q=${urlEncode(query)}")
            ?: return null
        return selectBestSearchResult(
            responseBody = responseBody,
            expectedTrack = expectedTrack,
            expectedArtist = expectedArtist,
            expectedDurationSec = expectedDurationSec,
            rawQuery = rawQuery
        )
    }

    internal fun selectBestSearchResult(
        responseBody: String,
        expectedTrack: String = "",
        expectedArtist: String = "",
        expectedDurationSec: Long? = null,
        rawQuery: String = ""
    ): LyricsResult? {
        return try {
            val array = JSONArray(responseBody)
            if (array.length() == 0) return null

            val candidates = mutableListOf<LyricsResult>()
            for (index in 0 until array.length()) {
                val item = parseLyricsJsonObject(array.getJSONObject(index))
                if (!item.syncedLyrics.isNullOrBlank() || !item.plainLyrics.isNullOrBlank()) {
                    candidates.add(item)
                }
            }
            pickBestLyricsCandidate(
                candidates = candidates,
                expectedTrack = expectedTrack,
                expectedArtist = expectedArtist,
                expectedDurationSec = expectedDurationSec,
                rawQuery = rawQuery
            )
        } catch (_: Exception) {
            null
        }
    }

    internal fun searchWebLyricsFallback(
        resolvedTitle: String,
        resolvedArtist: String,
        durationSec: Long?
    ): LyricsResult? {
        // 1. Direct Lyrics.ovh lookup when both artist and title are known
        val directWeb = if (resolvedArtist.isNotBlank() && resolvedTitle.isNotBlank()) {
            requestLyricsOvh(resolvedArtist, resolvedTitle, durationSec)
        } else {
            null
        }

        // 2. Canonical web suggestion (Deezer catalog via Lyrics.ovh suggest)
        val suggestQuery = "$resolvedArtist $resolvedTitle".trim()
        val canonical = if (suggestQuery.isNotBlank()) {
            requestWebCanonicalSuggestion(
                query = suggestQuery,
                expectedArtist = resolvedArtist,
                expectedTrack = resolvedTitle
            )
        } else {
            null
        }

        if (canonical != null) {
            val bestDuration = durationSec ?: canonical.durationSec
            // Try LRCLIB again with canonical artist/title in case it unlocks true LRC timestamps
            val canonicalLrc = requestLrcLibGet(
                trackName = canonical.trackName,
                artistName = canonical.artistName,
                albumName = "",
                durationSec = bestDuration,
                expectedArtist = canonical.artistName
            ) ?: requestLrcLibSearchByFields(
                trackName = canonical.trackName,
                artistName = canonical.artistName,
                durationSec = bestDuration
            )
            if (canonicalLrc != null && !canonicalLrc.syncedLyrics.isNullOrBlank()) {
                return canonicalLrc.copy(
                    durationSec = bestDuration ?: canonicalLrc.durationSec,
                    sourceTag = "Web LRC"
                )
            }

            if (directWeb != null) {
                return directWeb.copy(durationSec = bestDuration ?: directWeb.durationSec)
            }

            val canonicalWeb = requestLyricsOvh(
                artistName = canonical.artistName,
                trackName = canonical.trackName,
                durationSec = bestDuration
            )
            if (canonicalWeb != null) {
                return canonicalWeb
            }
        }

        return directWeb
    }

    private fun searchWebLyricsByFreeQuery(query: String): LyricsResult? {
        val canonical = requestWebCanonicalSuggestion(query = query, expectedArtist = "", expectedTrack = "")
            ?: return null
        val lrc = requestLrcLibGet(
            trackName = canonical.trackName,
            artistName = canonical.artistName,
            albumName = "",
            durationSec = canonical.durationSec,
            expectedArtist = canonical.artistName
        ) ?: requestLrcLibSearchByFields(
            trackName = canonical.trackName,
            artistName = canonical.artistName,
            durationSec = canonical.durationSec
        )
        if (lrc != null && !lrc.syncedLyrics.isNullOrBlank()) {
            return lrc.copy(durationSec = canonical.durationSec ?: lrc.durationSec, sourceTag = "Web LRC")
        }
        return requestLyricsOvh(
            artistName = canonical.artistName,
            trackName = canonical.trackName,
            durationSec = canonical.durationSec
        ) ?: lrc
    }

    private fun requestWebCanonicalSuggestion(
        query: String,
        expectedArtist: String,
        expectedTrack: String
    ): LyricsResult? {
        val encodedQuery = urlEncodePathSegment(query)
        val responseBody = executeHttpGet("$LYRICS_OVH_BASE_URL/suggest/$encodedQuery") ?: return null
        return try {
            val data = JSONObject(responseBody).optJSONArray("data") ?: return null
            val queryTokens = significantTokens(normalizeForMatch(query))
            var best: LyricsResult? = null
            var bestScore = Int.MIN_VALUE

            for (i in 0 until minOf(data.length(), 10)) {
                val obj = data.optJSONObject(i) ?: continue
                val title = firstNonBlank(obj.optString("title_short"), obj.optString("title"))
                val artist = obj.optJSONObject("artist")?.optString("name")?.trim().orEmpty()
                val duration = obj.optLong("duration", 0L).takeIf { it > 0L }
                if (title.isBlank() || artist.isBlank()) continue

                if (expectedArtist.isNotBlank() && !artistMatches(expectedArtist, artist)) {
                    continue
                }

                var score = 0
                if (expectedArtist.isNotBlank()) {
                    score += if (normalizeForMatch(artist) == normalizeForMatch(expectedArtist)) 60 else 35
                }
                if (expectedTrack.isNotBlank()) {
                    val normCand = normalizeForMatch(title)
                    val normExp = normalizeForMatch(expectedTrack)
                    score += when {
                        normCand == normExp -> 50
                        normCand.contains(normExp) || normExp.contains(normCand) -> 25
                        else -> -10
                    }
                } else if (queryTokens.isNotEmpty()) {
                    val artistTokens = significantTokens(normalizeForMatch(artist))
                    val trackTokens = significantTokens(normalizeForMatch(title))
                    score += artistTokens.count { it in queryTokens } * 35
                    score += trackTokens.count { it in queryTokens } * 20
                }

                if (score > bestScore) {
                    bestScore = score
                    best = LyricsResult(
                        trackName = title,
                        artistName = artist,
                        syncedLyrics = null,
                        plainLyrics = null,
                        durationSec = duration,
                        sourceTag = "Web"
                    )
                }
            }
            best
        } catch (_: Exception) {
            null
        }
    }

    internal fun requestLyricsOvh(
        artistName: String,
        trackName: String,
        durationSec: Long?
    ): LyricsResult? {
        if (artistName.isBlank() || trackName.isBlank()) return null
        val encodedArtist = urlEncodePathSegment(artistName)
        val encodedTrack = urlEncodePathSegment(trackName)
        val responseBody = executeHttpGet("$LYRICS_OVH_BASE_URL/v1/$encodedArtist/$encodedTrack")
            ?: return null

        return try {
            val rawLyrics = JSONObject(responseBody).optString("lyrics", "").trim()
            if (rawLyrics.isBlank()) return null
            // Clean occasional "Paroles de la chanson ... par ..." header returned by lyrics.ovh
            val cleanedLyrics = rawLyrics
                .replace(Regex("^Paroles de la chanson .+\\r?\\n+", RegexOption.IGNORE_CASE), "")
                .trim()
            if (cleanedLyrics.isBlank()) return null

            LyricsResult(
                trackName = trackName,
                artistName = artistName,
                syncedLyrics = null,
                plainLyrics = cleanedLyrics,
                durationSec = durationSec,
                sourceTag = "Web"
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun urlEncodePathSegment(value: String): String {
        return URLEncoder.encode(value.trim(), "UTF-8").replace("+", "%20")
    }

    private fun parseLyricsJsonObject(json: JSONObject): LyricsResult {
        val synced = if (json.isNull("syncedLyrics")) null else json.optString("syncedLyrics")
        val plain = if (json.isNull("plainLyrics")) null else json.optString("plainLyrics")
        val durationSec = if (json.isNull("duration")) {
            null
        } else {
            val rawDuration = json.optDouble("duration", -1.0)
            if (rawDuration > 0.0) rawDuration.toLong() else null
        }
        return LyricsResult(
            trackName = json.optString("trackName", ""),
            artistName = json.optString("artistName", ""),
            syncedLyrics = synced?.takeIf { it.isNotBlank() },
            plainLyrics = plain?.takeIf { it.isNotBlank() },
            durationSec = durationSec
        )
    }

    private fun executeHttpGet(urlString: String): String? {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(urlString).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = true
                connectTimeout = HTTP_TIMEOUT_MS
                readTimeout = HTTP_TIMEOUT_MS
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Accept", "application/json")
            }

            if (connection.responseCode !in 200..299) {
                return null
            }

            BufferedReader(InputStreamReader(connection.inputStream, Charsets.UTF_8)).use { reader ->
                reader.readText()
            }
        } catch (_: Exception) {
            null
        } finally {
            connection?.disconnect()
        }
    }

    private fun formatTimeMs(ms: Long): String {
        val totalSeconds = (ms / 1000L).coerceAtLeast(0L)
        val minutes = totalSeconds / 60L
        val seconds = totalSeconds % 60L
        return String.format("%02d:%02d", minutes, seconds)
    }

    private fun firstNonBlank(vararg values: String?): String {
        for (value in values) {
            val trimmed = value?.trim().orEmpty()
            if (trimmed.isNotEmpty()) return trimmed
        }
        return ""
    }

    private fun urlEncode(value: String): String = URLEncoder.encode(value, "UTF-8")

    companion object {
        private const val LRCLIB_BASE_URL = "https://lrclib.net"
        private const val LYRICS_OVH_BASE_URL = "https://api.lyrics.ovh"
        private const val USER_AGENT = "LiveLyricsAndroid/1.0 (https://lrclib.net)"
        private const val DEFAULT_TEST_QUERY = "Coldplay Yellow"
        private const val SYNC_INTERVAL_MS = 100L
        private const val SESSION_POLL_INTERVAL_MS = 2500L
        private const val OVERLAY_AUTO_HIDE_MS = 6000L
        private const val HTTP_TIMEOUT_MS = 8000
        private const val RECOGNIZER_RESTART_MS = 400L
        private const val RECOGNIZER_ERROR_BACKOFF_MS = 1400L
        private const val AUDIO_LOCK_COOLDOWN_MS = 1500L

        private val LRC_TIMESTAMP_PATTERN: Pattern =
            Pattern.compile("\\[(\\d{1,3}):(\\d{2})(?:[.:](\\d{1,3}))?]")

        private val PAREN_NOISE_REGEX =
            Regex("\\s*[(\\[](?:official|video|audio|lyric|lyrics|remaster|hd|4k|live|visualizer|mv|explicit|clean)[^)\\]]*[)\\]]", RegexOption.IGNORE_CASE)
        private val FEAT_REGEX =
            Regex("\\s+(?:feat\\.?|ft\\.?|featuring)\\s+.*$", RegexOption.IGNORE_CASE)
        private val TOPIC_SUFFIX_REGEX =
            Regex("\\s*-\\s*Topic$", RegexOption.IGNORE_CASE)

        internal fun cleanTrackMetadata(rawTitle: String): String {
            var cleaned = rawTitle.trim()
            cleaned = PAREN_NOISE_REGEX.replace(cleaned, "")
            cleaned = FEAT_REGEX.replace(cleaned, "")
            return cleaned.replace(Regex("\\s+"), " ").trim().ifEmpty { rawTitle.trim() }
        }

        internal fun cleanArtistMetadata(rawArtist: String): String {
            var cleaned = rawArtist.trim()
            cleaned = TOPIC_SUFFIX_REGEX.replace(cleaned, "")
            cleaned = cleaned.replace(Regex("\\s*Official$", RegexOption.IGNORE_CASE), "")
            cleaned = cleaned.replace(Regex("VEVO$", RegexOption.IGNORE_CASE), "")
            return cleaned.replace(Regex("\\s+"), " ").trim().ifEmpty { rawArtist.trim() }
        }

        internal fun normalizeForMatch(value: String): String {
            val decomposed = Normalizer.normalize(value.lowercase(Locale.ROOT), Normalizer.Form.NFD)
            val withoutAccents = decomposed.replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
            return withoutAccents
                .replace(Regex("[^a-z0-9\\s]"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
        }

        private fun splitArtistSegments(artist: String): List<String> {
            return artist
                .split(Regex("[,;&/]|\\s+(?:feat\\.?|ft\\.?|featuring|and|with|x)\\s+", RegexOption.IGNORE_CASE))
                .map { normalizeForMatch(it) }
                .filter { it.isNotBlank() }
        }

        private fun significantTokens(normalized: String): Set<String> {
            return normalized
                .split(" ")
                .filter { it.length >= 2 && it != "the" }
                .toSet()
        }

        internal fun artistMatches(expectedArtist: String, candidateArtist: String): Boolean {
            val expNorm = normalizeForMatch(cleanArtistMetadata(expectedArtist))
            val candNorm = normalizeForMatch(cleanArtistMetadata(candidateArtist))
            if (expNorm.isBlank() || candNorm.isBlank()) return false
            if (expNorm == candNorm) return true

            val expSegments = splitArtistSegments(cleanArtistMetadata(expectedArtist))
            val candSegments = splitArtistSegments(cleanArtistMetadata(candidateArtist))

            for (expSeg in expSegments) {
                for (candSeg in candSegments) {
                    if (expSeg == candSeg) return true
                    val expTokens = significantTokens(expSeg)
                    val candTokens = significantTokens(candSeg)
                    if (expTokens.isNotEmpty() && candTokens.isNotEmpty()) {
                        if (candTokens.containsAll(expTokens) || expTokens.containsAll(candTokens)) {
                            return true
                        }
                    }
                }
            }
            return false
        }

        internal fun pickBestLyricsCandidate(
            candidates: List<LyricsResult>,
            expectedTrack: String = "",
            expectedArtist: String = "",
            expectedDurationSec: Long? = null,
            rawQuery: String = ""
        ): LyricsResult? {
            if (candidates.isEmpty()) return null

            val normExpectedArtist = normalizeForMatch(cleanArtistMetadata(expectedArtist))
            val normExpectedTrack = normalizeForMatch(cleanTrackMetadata(expectedTrack))
            val queryTokens = significantTokens(normalizeForMatch(rawQuery))

            var bestItem: LyricsResult? = null
            var bestScore = Int.MIN_VALUE

            for (candidate in candidates) {
                val hasSynced = !candidate.syncedLyrics.isNullOrBlank()
                val hasPlain = !candidate.plainLyrics.isNullOrBlank()
                if (!hasSynced && !hasPlain) continue

                val candArtistNorm = normalizeForMatch(cleanArtistMetadata(candidate.artistName))
                val candTrackNorm = normalizeForMatch(cleanTrackMetadata(candidate.trackName))

                // Strict author filter: when artist is known, never return a different artist's song
                if (normExpectedArtist.isNotBlank() && !artistMatches(expectedArtist, candidate.artistName)) {
                    continue
                }

                var score = if (hasSynced) 100 else 20

                if (normExpectedArtist.isNotBlank()) {
                    score += if (candArtistNorm == normExpectedArtist) 60 else 35
                }

                if (normExpectedTrack.isNotBlank()) {
                    score += when {
                        candTrackNorm == normExpectedTrack -> 50
                        candTrackNorm.contains(normExpectedTrack) || normExpectedTrack.contains(candTrackNorm) -> 25
                        else -> -15
                    }
                }

                if (expectedDurationSec != null && expectedDurationSec > 0L && candidate.durationSec != null) {
                    val diff = kotlin.math.abs(candidate.durationSec - expectedDurationSec)
                    score += when {
                        diff <= 3L -> 35
                        diff <= 8L -> 15
                        diff > 25L -> -25
                        else -> 0
                    }
                }

                // For free-text manual search, reward candidates matching both artist & track query tokens
                if (normExpectedArtist.isBlank() && queryTokens.isNotEmpty()) {
                    val artistTokens = significantTokens(candArtistNorm)
                    val trackTokens = significantTokens(candTrackNorm)
                    val matchedArtistCount = artistTokens.count { it in queryTokens }
                    val matchedTrackCount = trackTokens.count { it in queryTokens }
                    score += matchedArtistCount * 35
                    score += matchedTrackCount * 20
                    if (artistTokens.isNotEmpty() && matchedArtistCount == artistTokens.size) {
                        score += 40
                    }
                }

                if (score > bestScore) {
                    bestScore = score
                    bestItem = candidate
                }
            }

            return bestItem
        }

        internal fun parseLrc(lrcContent: String): List<LyricLine> {
            val parsed = mutableListOf<LyricLine>()

            lrcContent.lineSequence().forEach { rawLine ->
                val matcher = LRC_TIMESTAMP_PATTERN.matcher(rawLine)
                val timestamps = mutableListOf<Long>()
                var lastMatchEnd = 0

                while (matcher.find()) {
                    val minutes = matcher.group(1)?.toLongOrNull() ?: 0L
                    val seconds = matcher.group(2)?.toLongOrNull() ?: 0L
                    val fractionRaw = matcher.group(3)
                    val millis = when (fractionRaw?.length) {
                        1 -> (fractionRaw.toLongOrNull() ?: 0L) * 100L
                        2 -> (fractionRaw.toLongOrNull() ?: 0L) * 10L
                        3 -> fractionRaw.toLongOrNull() ?: 0L
                        else -> 0L
                    }
                    timestamps.add((minutes * 60_000L) + (seconds * 1_000L) + millis)
                    lastMatchEnd = matcher.end()
                }

                if (timestamps.isNotEmpty()) {
                    val lyricText = rawLine.substring(lastMatchEnd).trim()
                    timestamps.forEach { timeMs ->
                        parsed.add(LyricLine(timeMs = timeMs, text = lyricText))
                    }
                }
            }

            return parsed.sortedBy { it.timeMs }
        }

        internal fun synthesizeRhythmSyncedLines(
            plainLyrics: String,
            durationMs: Long
        ): List<LyricLine> {
            val sectionHeaderRegex = Regex("^\\[[^\\]]+]$")
            val entries = mutableListOf<Pair<String, Double>>()
            var pendingStanzaBreak = false

            for (rawLine in plainLyrics.lineSequence()) {
                val trimmed = rawLine.trim()
                if (trimmed.isEmpty()) {
                    if (entries.isNotEmpty()) {
                        pendingStanzaBreak = true
                    }
                    continue
                }
                if (sectionHeaderRegex.matches(trimmed)) {
                    if (entries.isNotEmpty()) {
                        pendingStanzaBreak = true
                    }
                    continue
                }

                if (pendingStanzaBreak) {
                    entries.add("" to 0.75) // Brief musical breath between stanzas
                    pendingStanzaBreak = false
                }

                // Weight each line proportionally to its syllable/character length for natural vocal rhythm
                val charCount = trimmed.length.coerceIn(10, 90)
                val weight = 1.0 + (charCount / 28.0)
                entries.add(trimmed to weight)
            }

            val vocalCount = entries.count { it.first.isNotEmpty() }
            if (vocalCount < 2) return emptyList()

            val effectiveDurationMs = if (durationMs > 15_000L) {
                durationMs
            } else {
                (vocalCount * 3_500L).coerceIn(60_000L, 280_000L)
            }

            val introMs = (effectiveDurationMs * 0.07).toLong().coerceIn(4_000L, 16_000L)
            val outroMs = (effectiveDurationMs * 0.06).toLong().coerceIn(4_000L, 14_000L)
            val activeSpanMs = (effectiveDurationMs - introMs - outroMs).coerceAtLeast(10_000L)
            val totalWeight = entries.sumOf { it.second }.coerceAtLeast(1.0)

            val result = mutableListOf<LyricLine>()
            var accumulatedWeight = 0.0
            for ((text, weight) in entries) {
                val timeMs = introMs + ((accumulatedWeight / totalWeight) * activeSpanMs).toLong()
                result.add(LyricLine(timeMs = timeMs, text = text))
                accumulatedWeight += weight
            }
            return result
        }

        internal fun matchHeardLyricsToLine(
            heardPhrases: List<String>,
            lines: List<LyricLine>,
            currentPosMs: Long
        ): Int {
            if (heardPhrases.isEmpty() || lines.isEmpty()) return -1

            var bestIndex = -1
            var bestScore = -1.0

            for (rawPhrase in heardPhrases) {
                val normPhrase = normalizeForMatch(rawPhrase)
                if (normPhrase.isBlank()) continue

                val heardTokens = normPhrase.split(" ").filter { it.length >= 2 }
                if (heardTokens.isEmpty()) continue
                if (heardTokens.size < 2 && heardTokens[0].length < 6) continue

                for (i in lines.indices) {
                    val lineText = lines[i].text
                    if (lineText.isBlank()) continue

                    val lineTokens = normalizeForMatch(lineText)
                        .split(" ")
                        .filter { it.length >= 2 }
                    if (lineTokens.isEmpty()) continue

                    var lineMatchedCount = 0
                    var longestMatchedLen = 0
                    val matchedHeardIndices = BooleanArray(heardTokens.size)

                    for (lt in lineTokens) {
                        var foundForLineToken = false
                        for (hIdx in heardTokens.indices) {
                            val ht = heardTokens[hIdx]
                            if (tokensMatchFuzzily(lt, ht)) {
                                foundForLineToken = true
                                matchedHeardIndices[hIdx] = true
                                val len = minOf(lt.length, ht.length)
                                if (len > longestMatchedLen) {
                                    longestMatchedLen = len
                                }
                            }
                        }
                        if (foundForLineToken) {
                            lineMatchedCount++
                        }
                    }

                    val heardMatchedCount = matchedHeardIndices.count { it }
                    val strongEnough = lineMatchedCount >= 2 ||
                        (lineTokens.size <= 2 && lineMatchedCount == 1 && longestMatchedLen >= 6)
                    if (!strongEnough) continue

                    val lineCoverage = lineMatchedCount.toDouble() / lineTokens.size.toDouble()
                    val heardCoverage = heardMatchedCount.toDouble() / heardTokens.size.toDouble()
                    if (maxOf(lineCoverage, heardCoverage) < 0.50) continue

                    val baseScore = (0.60 * lineCoverage) + (0.40 * heardCoverage)
                    if (baseScore < 0.45) continue

                    val distanceMs = kotlin.math.abs(lines[i].timeMs - currentPosMs)
                    val proximityBonus = when {
                        distanceMs <= 25_000L -> 0.35
                        distanceMs <= 60_000L -> 0.15
                        else -> 0.0
                    }

                    val totalScore = baseScore + proximityBonus
                    if (totalScore > bestScore) {
                        bestScore = totalScore
                        bestIndex = i
                    }
                }
            }

            return bestIndex
        }

        private fun tokensMatchFuzzily(a: String, b: String): Boolean {
            if (a == b) return true
            val minLen = minOf(a.length, b.length)
            val maxLen = maxOf(a.length, b.length)
            if (minLen < 4) return false
            if (minLen.toDouble() / maxLen.toDouble() < 0.70) return false
            return a.startsWith(b) || b.startsWith(a) || a.contains(b) || b.contains(a)
        }

        internal fun findActiveLyricIndex(lines: List<LyricLine>, currentPosMs: Long): Int {
            var low = 0
            var high = lines.lastIndex
            var result = -1

            while (low <= high) {
                val mid = (low + high) ushr 1
                if (lines[mid].timeMs <= currentPosMs) {
                    result = mid
                    low = mid + 1
                } else {
                    high = mid - 1
                }
            }
            return result
        }
    }
}
