package com.example

import android.view.KeyEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import android.os.Looper
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LiveLyricsTest {

    @Test
    fun `parseLrc parses mm_ss_xx timestamps and sorts lines`() {
        val sample = """
            [00:34.12] Look at the stars
            [00:36.85] Look how they shine for you
            [00:10.50][01:02.00] Repeated chorus
        """.trimIndent()

        val lines = MainActivity.parseLrc(sample)
        assertEquals(4, lines.size)
        assertEquals(10_500L, lines[0].timeMs)
        assertEquals("Repeated chorus", lines[0].text)
        assertEquals(34_120L, lines[1].timeMs)
        assertEquals("Look at the stars", lines[1].text)
        assertEquals(36_850L, lines[2].timeMs)
        assertEquals("Look how they shine for you", lines[2].text)
        assertEquals(62_000L, lines[3].timeMs)
        assertEquals("Repeated chorus", lines[3].text)
    }

    @Test
    fun `clean metadata removes YouTube and Spotify noise`() {
        assertEquals("Yellow", MainActivity.cleanTrackMetadata("Yellow (Official Video)"))
        assertEquals("Fix You", MainActivity.cleanTrackMetadata("Fix You [Remastered 2020]"))
        assertEquals("Coldplay", MainActivity.cleanArtistMetadata("Coldplay - Topic"))
        assertEquals("Coldplay", MainActivity.cleanArtistMetadata("ColdplayVEVO"))
    }

    @Test
    fun `synced lyrics appear immediately and update in real time with Handler`() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val lyricsView = activity.findViewById<TextView>(R.id.lyricsTextView)
        val overlay = activity.findViewById<LinearLayout>(R.id.controlsOverlay)

        // Simulate manual search mode so playback starts at first lyric line
        val searchInput = activity.findViewById<android.widget.EditText>(R.id.searchInput)
        searchInput.setText("Coldplay Yellow")
        val isManualField = MainActivity::class.java.getDeclaredField("isManualMode")
        isManualField.isAccessible = true
        isManualField.setBoolean(activity, true)

        val lrc = """
            [00:34.00] Look at the stars
            [00:36.00] Look how they shine for you
        """.trimIndent()

        activity.applyLyricsResult(
            LyricsResult(
                trackName = "Yellow",
                artistName = "Coldplay",
                syncedLyrics = lrc,
                plainLyrics = "Fallback text"
            )
        )
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals("Look at the stars", lyricsView.text.toString())
        assertEquals(View.GONE, overlay.visibility)

        // Advance clock by 2.2 seconds and verify Handler advances to line 2
        shadowOf(Looper.getMainLooper()).idleFor(2200, TimeUnit.MILLISECONDS)
        assertEquals("Look how they shine for you", lyricsView.text.toString())
    }

    @Test
    fun `web or plain lyrics automatically sync line by line to music rhythm with Handler`() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val lyricsView = activity.findViewById<TextView>(R.id.lyricsTextView)

        val isManualField = MainActivity::class.java.getDeclaredField("isManualMode")
        isManualField.isAccessible = true
        isManualField.setBoolean(activity, true)

        val plain = """
            [Verse 1]
            First sung line here
            Second sung line here
            Third sung line here
        """.trimIndent()

        val synthesized = MainActivity.synthesizeRhythmSyncedLines(plain, 30_000L)
        assertEquals(3, synthesized.size)
        assertTrue(synthesized[0].timeMs < synthesized[1].timeMs)
        assertTrue(synthesized[1].timeMs < synthesized[2].timeMs)

        activity.applyLyricsResult(
            LyricsResult(
                trackName = "Song",
                artistName = "Artist",
                syncedLyrics = null,
                plainLyrics = plain,
                durationSec = 30L,
                sourceTag = "Web"
            )
        )
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals("First sung line here", lyricsView.text.toString())

        val stepMs = (synthesized[1].timeMs - synthesized[0].timeMs) + 300L
        shadowOf(Looper.getMainLooper()).idleFor(stepMs, TimeUnit.MILLISECONDS)
        assertEquals("Second sung line here", lyricsView.text.toString())
    }

    @Test
    fun `live Web fallback fetches lyrics from Lyrics_ovh and synthesizes rhythm timing`() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()

        val webLyrics = activity.requestLyricsOvh("Coldplay", "Yellow", 269L)
        assertTrue(webLyrics != null && !webLyrics.plainLyrics.isNullOrBlank())

        val rhythmLines = MainActivity.synthesizeRhythmSyncedLines(webLyrics!!.plainLyrics!!, 269_000L)
        assertTrue(rhythmLines.size > 10)
        assertTrue(rhythmLines.last().timeMs < 269_000L)
    }

    @Test
    fun `screen turns completely black when no lyrics are found`() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val lyricsView = activity.findViewById<TextView>(R.id.lyricsTextView)
        val overlay = activity.findViewById<LinearLayout>(R.id.controlsOverlay)

        activity.applyLyricsResult(null)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals("", lyricsView.text.toString())
        assertEquals(View.GONE, overlay.visibility)
    }

    @Test
    fun `TV remote DPAD_CENTER opens hidden overlay and BACK closes it`() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val overlay = activity.findViewById<LinearLayout>(R.id.controlsOverlay)

        activity.applyLyricsResult(null)
        assertEquals(View.GONE, overlay.visibility)

        val handledOpen = activity.onKeyDown(
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER)
        )
        assertTrue(handledOpen)
        assertEquals(View.VISIBLE, overlay.visibility)

        val handledBack = activity.onKeyDown(
            KeyEvent.KEYCODE_BACK,
            KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK)
        )
        assertTrue(handledBack)
        assertEquals(View.GONE, overlay.visibility)
    }

    @Test
    fun `live LRCLIB API search returns synced lyrics and advances across lines`() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val lyricsView = activity.findViewById<TextView>(R.id.lyricsTextView)
        val result = activity.requestLrcLibSearch("Coldplay Yellow")
        assertTrue(result != null && !result.syncedLyrics.isNullOrBlank())

        val parsed = MainActivity.parseLrc(result!!.syncedLyrics!!)
        assertTrue(parsed.size > 5)

        val isManualField = MainActivity::class.java.getDeclaredField("isManualMode")
        isManualField.isAccessible = true
        isManualField.setBoolean(activity, true)

        activity.applyLyricsResult(result)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(parsed.first { it.text.isNotBlank() }.text, lyricsView.text.toString())

        val firstNonBlankIdx = parsed.indexOfFirst { it.text.isNotBlank() }
        val deltaMs = parsed[firstNonBlankIdx + 1].timeMs - parsed[firstNonBlankIdx].timeMs + 250L
        shadowOf(Looper.getMainLooper()).idleFor(deltaMs, TimeUnit.MILLISECONDS)
        assertEquals(parsed[firstNonBlankIdx + 1].text, lyricsView.text.toString())
    }

    @Test
    fun `pickBestLyricsCandidate disambiguates same title by different artists and rejects wrong artist`() {
        val candidates = listOf(
            LyricsResult("Hello", "Adele", "[00:05.00] Hello, it's me", null, 295L),
            LyricsResult("Hello", "Lionel Richie", "[00:10.00] I've been alone with you", null, 248L)
        )

        val pickedLionel = MainActivity.pickBestLyricsCandidate(
            candidates = candidates,
            expectedTrack = "Hello",
            expectedArtist = "Lionel Richie"
        )
        assertEquals("Lionel Richie", pickedLionel?.artistName)

        val pickedAdele = MainActivity.pickBestLyricsCandidate(
            candidates = candidates,
            expectedTrack = "Hello",
            expectedArtist = "Adele"
        )
        assertEquals("Adele", pickedAdele?.artistName)

        // Unknown/different artist must be rejected instead of showing wrong lyrics
        val rejected = MainActivity.pickBestLyricsCandidate(
            candidates = candidates,
            expectedTrack = "Hello",
            expectedArtist = "Martin Solveig"
        )
        assertEquals(null, rejected)
    }

    @Test
    fun `live LRCLIB lookup distinguishes Hello by Adele vs Lionel Richie`() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()

        val adele = activity.findLyricsForTrackSync("Hello", "Adele", "", null)
        val lionel = activity.findLyricsForTrackSync("Hello", "Lionel Richie", "", null)

        assertTrue(adele != null && MainActivity.artistMatches("Adele", adele.artistName))
        assertTrue(lionel != null && MainActivity.artistMatches("Lionel Richie", lionel.artistName))
        assertTrue(adele!!.syncedLyrics != lionel!!.syncedLyrics)
    }

    @Test
    fun `matchHeardLyricsToLine matches accented phrases rejects noise and picks nearest chorus`() {
        val lines = listOf(
            LyricLine(10_000L, "Look at the stars"),
            LyricLine(18_000L, "Look how they shine for you"),
            LyricLine(40_000L, "Não posso ficar mais um minuto com você"),
            LyricLine(95_000L, "Look how they shine for you")
        )

        // Partial English phrase near start
        assertEquals(
            1,
            MainActivity.matchHeardLyricsToLine(
                heardPhrases = listOf("look how they shine"),
                lines = lines,
                currentPosMs = 15_000L
            )
        )

        // Accent-insensitive Portuguese phrase
        assertEquals(
            2,
            MainActivity.matchHeardLyricsToLine(
                heardPhrases = listOf("nao posso ficar mais um minuto"),
                lines = lines,
                currentPosMs = 38_000L
            )
        )

        // Repeated chorus near 95s locks onto index 3 rather than jumping back to index 1
        assertEquals(
            3,
            MainActivity.matchHeardLyricsToLine(
                heardPhrases = listOf("look how they shine for you"),
                lines = lines,
                currentPosMs = 90_000L
            )
        )

        // Short filler / unrelated background noise must be ignored
        assertEquals(
            -1,
            MainActivity.matchHeardLyricsToLine(
                heardPhrases = listOf("hey", "completely unrelated conversation"),
                lines = lines,
                currentPosMs = 15_000L
            )
        )
    }

    @Test
    fun `autonomous audio listening snaps to heard lyric and calibrates rhythm tempo`() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val lyricsView = activity.findViewById<TextView>(R.id.lyricsTextView)

        val isManualField = MainActivity::class.java.getDeclaredField("isManualMode")
        isManualField.isAccessible = true
        isManualField.setBoolean(activity, true)

        val plain = """
            Opening verse begins right now
            Second verse follows along smoothly
            Chorus explodes with bright energy
            Bridge slows down for a moment
            Final chorus sings loud and clear
        """.trimIndent()

        activity.applyLyricsResult(
            LyricsResult(
                trackName = "Test Track",
                artistName = "Test Artist",
                syncedLyrics = null,
                plainLyrics = plain,
                durationSec = 60L,
                sourceTag = "Web"
            )
        )
        shadowOf(Looper.getMainLooper()).idle()

        // Initially displays line 1
        assertEquals("Opening verse begins right now", lyricsView.text.toString())

        // Microphone hears the chorus (line 3) ahead of schedule -> must snap immediately!
        activity.handleHeardVocalPhrases(listOf("chorus explodes with bright energy"))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("Chorus explodes with bright energy", lyricsView.text.toString())

        // Advance playback by 6 seconds while the song reaches the final chorus faster than estimated
        shadowOf(Looper.getMainLooper()).idleFor(6_000L, TimeUnit.MILLISECONDS)
        activity.handleHeardVocalPhrases(listOf("final chorus sings loud and clear"))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("Final chorus sings loud and clear", lyricsView.text.toString())

        // Verify tempo rate autonomously calibrated above 1.0
        val rhythmRateField = MainActivity::class.java.getDeclaredField("rhythmRate")
        rhythmRateField.isAccessible = true
        val calibratedRate = rhythmRateField.getDouble(activity)
        assertTrue("Expected calibrated rhythmRate > 1.0 but was $calibratedRate", calibratedRate > 1.0)
    }
}

