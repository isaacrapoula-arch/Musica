package com.example

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.service.notification.NotificationListenerService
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
    val plainLyrics: String?
)

class LyricsNotificationListener : NotificationListenerService()

class MainActivity : ComponentActivity() {

    private lateinit var rootContainer: FrameLayout
    private lateinit var lyricsScrollView: ScrollView
    private lateinit var lyricsTextView: TextView
    private lateinit var controlsOverlay: LinearLayout
    private lateinit var permissionBanner: LinearLayout
    private lateinit var btnGrantPermission: Button
    private lateinit var searchInput: EditText
    private lateinit var btnSearch: Button
    private lateinit var btnPlayPause: Button
    private lateinit var trackStatusText: TextView

    private val lyricsHandler = Handler(Looper.getMainLooper())
    private val networkExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val requestCounter = AtomicInteger(0)

    private var mediaSessionManager: MediaSessionManager? = null
    private var activeController: MediaController? = null
    private var lastTrackKey: String? = null

    private var syncedLines: List<LyricLine> = emptyList()
    private var lastDisplayedLineIndex: Int = -1
    private var isSyncedMode: Boolean = false

    // Manual preview playback state (used only when searching a song directly)
    private var isManualMode: Boolean = false
    private var manualPlaying: Boolean = false
    private var manualBasePositionMs: Long = 0L
    private var manualPlaybackAnchorMs: Long = 0L

    private val syncRunnable = object : Runnable {
        override fun run() {
            if (!isSyncedMode || syncedLines.isEmpty()) return

            val currentPosMs = resolveCurrentPlaybackPositionMs()
            val activeIndex = findActiveLyricIndex(syncedLines, currentPosMs)

            if (activeIndex != lastDisplayedLineIndex) {
                lastDisplayedLineIndex = activeIndex
                val lineText = if (activeIndex >= 0) syncedLines[activeIndex].text else ""
                updateSyncedLyricText(lineText)
            }

            lyricsHandler.postDelayed(this, SYNC_INTERVAL_MS)
        }
    }

    private val autoHideOverlayRunnable = Runnable {
        if (hasNotificationListenerPermission() && !searchInput.hasFocus()) {
            hideControlsOverlay()
        }
    }

    private val sessionsChangedListener =
        MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
            attachToBestController(controllers.orEmpty())
        }

    private val mediaCallback = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadata?) {
            if (isManualMode) return
            handleMetadataUpdate(metadata)
        }

        override fun onPlaybackStateChanged(state: PlaybackState?) {
            if (isManualMode) return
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
        if (hasNotificationListenerPermission()) {
            startMediaSessionTracking()
        } else if (!isManualMode) {
            showControlsOverlay(autoHide = false)
        }
    }

    override fun onPause() {
        super.onPause()
        stopMediaSessionTracking()
        lyricsHandler.removeCallbacks(syncRunnable)
        lyricsHandler.removeCallbacks(autoHideOverlayRunnable)
    }

    override fun onDestroy() {
        super.onDestroy()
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
            } else {
                manualPlaybackAnchorMs = SystemClock.elapsedRealtime()
                manualPlaying = true
                btnPlayPause.text = "❚❚"
                lyricsHandler.removeCallbacks(syncRunnable)
                lyricsHandler.post(syncRunnable)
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
                btnPlayPause.visibility == View.VISIBLE -> btnPlayPause.requestFocus()
                else -> btnSearch.requestFocus()
            }
        }
    }

    private fun triggerManualSearch() {
        val query = searchInput.text?.toString()?.trim().orEmpty()
        if (query.isEmpty()) return

        hideKeyboard()
        searchInput.clearFocus()
        isManualMode = true
        manualPlaying = false
        manualBasePositionMs = 0L
        btnPlayPause.visibility = View.GONE
        trackStatusText.text = query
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
        val enabledListeners = Settings.Secure.getString(
            contentResolver,
            "enabled_notification_listeners"
        ) ?: return false
        val expectedComponent =
            ComponentName(this, LyricsNotificationListener::class.java).flattenToString()
        return enabledListeners.contains(expectedComponent)
    }

    private fun updatePermissionBannerState() {
        val granted = hasNotificationListenerPermission()
        permissionBanner.visibility = if (granted) View.GONE else View.VISIBLE
    }

    private fun startMediaSessionTracking() {
        val manager = getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager
            ?: return
        mediaSessionManager = manager
        val listenerComponent = ComponentName(this, LyricsNotificationListener::class.java)
        try {
            manager.addOnActiveSessionsChangedListener(sessionsChangedListener, listenerComponent)
            val controllers = manager.getActiveSessions(listenerComponent)
            attachToBestController(controllers)
        } catch (_: SecurityException) {
            updatePermissionBannerState()
        }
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
        if (isManualMode && controllers.none { it.playbackState?.state == PlaybackState.STATE_PLAYING }) {
            return
        }

        val playingController = controllers.firstOrNull {
            it.playbackState?.state == PlaybackState.STATE_PLAYING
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
        val title = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)?.trim().orEmpty()
        val artist = metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST)?.trim().orEmpty()
        val album = metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM)?.trim().orEmpty()
        val durationMs = metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L

        if (title.isEmpty()) {
            lastTrackKey = null
            showBlackScreen()
            return
        }

        val trackKey = "$artist|$title|$album"
        if (trackKey == lastTrackKey) {
            if (isSyncedMode && syncedLines.isNotEmpty()) {
                lyricsHandler.removeCallbacks(syncRunnable)
                lyricsHandler.post(syncRunnable)
            }
            return
        }

        lastTrackKey = trackKey
        trackStatusText.text = if (artist.isNotEmpty()) "$artist — $title" else title
        fetchLyricsForTrack(
            trackName = title,
            artistName = artist,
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
            val result = requestLrcLibGet(trackName, artistName, albumName, durationSec)
                ?: requestLrcLibSearch("$artistName $trackName".trim())

            lyricsHandler.post {
                if (requestId != requestCounter.get()) return@post
                applyLyricsResult(result)
            }
        }
    }

    private fun fetchLyricsByQuery(query: String) {
        val requestId = requestCounter.incrementAndGet()

        networkExecutor.execute {
            val result = requestLrcLibSearch(query)
            lyricsHandler.post {
                if (requestId != requestCounter.get()) return@post
                applyLyricsResult(result)
            }
        }
    }

    private fun applyLyricsResult(result: LyricsResult?) {
        lyricsHandler.removeCallbacks(syncRunnable)
        lastDisplayedLineIndex = -1

        if (result == null) {
            showBlackScreen()
            return
        }

        val parsedSynced = result.syncedLyrics
            ?.takeIf { it.isNotBlank() }
            ?.let { parseLrc(it) }
            .orEmpty()

        if (parsedSynced.isNotEmpty()) {
            // 1. Synced LRC lyrics available: update TextView in real time with Handler
            syncedLines = parsedSynced
            isSyncedMode = true

            lyricsTextView.textSize = 44f
            lyricsTextView.setTextColor(Color.WHITE)
            lyricsTextView.gravity = Gravity.CENTER
            lyricsScrollView.scrollTo(0, 0)

            val label = listOf(result.artistName, result.trackName)
                .filter { it.isNotBlank() }
                .joinToString(" — ")
            if (label.isNotEmpty()) {
                trackStatusText.text = label
            }

            if (isManualMode) {
                manualBasePositionMs = 0L
                manualPlaybackAnchorMs = SystemClock.elapsedRealtime()
                manualPlaying = true
                btnPlayPause.visibility = View.VISIBLE
                btnPlayPause.text = "❚❚"
            }

            hideControlsOverlay()
            lyricsHandler.post(syncRunnable)
        } else if (!result.plainLyrics.isNullOrBlank()) {
            // 2. Fallback: show plainLyrics cleanly if syncedLyrics is unavailable
            syncedLines = emptyList()
            isSyncedMode = false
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
            // 3. Nothing found: keep screen completely black
            showBlackScreen()
        }
    }

    private fun showBlackScreen() {
        lyricsHandler.removeCallbacks(syncRunnable)
        syncedLines = emptyList()
        isSyncedMode = false
        lastDisplayedLineIndex = -1
        manualPlaying = false
        btnPlayPause.visibility = View.GONE

        lyricsTextView.animate().cancel()
        lyricsTextView.alpha = 1f
        lyricsTextView.text = ""
        lyricsScrollView.scrollTo(0, 0)
        hideControlsOverlay()
    }

    private fun updateSyncedLyricText(newText: String) {
        lyricsTextView.animate().cancel()
        lyricsTextView.alpha = 0.25f
        lyricsTextView.text = newText
        lyricsTextView.animate()
            .alpha(1f)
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
        return if (state.state == PlaybackState.STATE_PLAYING) {
            val elapsed = SystemClock.elapsedRealtime() - state.lastPositionUpdateTime
            (state.position + (elapsed * state.playbackSpeed).toLong()).coerceAtLeast(0L)
        } else {
            state.position.coerceAtLeast(0L)
        }
    }

    private fun findActiveLyricIndex(lines: List<LyricLine>, currentPosMs: Long): Int {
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

    private fun parseLrc(lrcContent: String): List<LyricLine> {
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

    private fun requestLrcLibGet(
        trackName: String,
        artistName: String,
        albumName: String,
        durationSec: Long?
    ): LyricsResult? {
        val params = mutableListOf<String>()
        params.add("track_name=${urlEncode(trackName)}")
        if (artistName.isNotBlank()) {
            params.add("artist_name=${urlEncode(artistName)}")
        }
        if (albumName.isNotBlank()) {
            params.add("album_name=${urlEncode(albumName)}")
        }
        if (durationSec != null && durationSec > 0L) {
            params.add("duration=$durationSec")
        }

        val responseBody = executeHttpGet("$LRCLIB_BASE_URL/api/get?${params.joinToString("&")}")
            ?: return null

        return try {
            parseLyricsJsonObject(JSONObject(responseBody))
        } catch (_: Exception) {
            null
        }
    }

    private fun requestLrcLibSearch(query: String): LyricsResult? {
        if (query.isBlank()) return null

        val responseBody = executeHttpGet("$LRCLIB_BASE_URL/api/search?q=${urlEncode(query)}")
            ?: return null

        return try {
            val array = JSONArray(responseBody)
            if (array.length() == 0) return null

            var plainFallback: LyricsResult? = null
            for (index in 0 until array.length()) {
                val item = parseLyricsJsonObject(array.getJSONObject(index))
                if (!item.syncedLyrics.isNullOrBlank()) {
                    return item
                }
                if (plainFallback == null && !item.plainLyrics.isNullOrBlank()) {
                    plainFallback = item
                }
            }
            plainFallback
        } catch (_: Exception) {
            null
        }
    }

    private fun parseLyricsJsonObject(json: JSONObject): LyricsResult {
        val synced = if (json.isNull("syncedLyrics")) null else json.optString("syncedLyrics")
        val plain = if (json.isNull("plainLyrics")) null else json.optString("plainLyrics")
        return LyricsResult(
            trackName = json.optString("trackName", ""),
            artistName = json.optString("artistName", ""),
            syncedLyrics = synced?.takeIf { it.isNotBlank() },
            plainLyrics = plain?.takeIf { it.isNotBlank() }
        )
    }

    private fun executeHttpGet(urlString: String): String? {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(urlString).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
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

    private fun urlEncode(value: String): String = URLEncoder.encode(value, "UTF-8")

    companion object {
        private const val LRCLIB_BASE_URL = "https://lrclib.net"
        private const val USER_AGENT = "LiveLyricsAndroid/1.0 (https://lrclib.net)"
        private const val SYNC_INTERVAL_MS = 100L
        private const val OVERLAY_AUTO_HIDE_MS = 6000L
        private const val HTTP_TIMEOUT_MS = 8000

        private val LRC_TIMESTAMP_PATTERN: Pattern =
            Pattern.compile("\\[(\\d{1,3}):(\\d{2})(?:[.:](\\d{1,3}))?]")
    }
}
