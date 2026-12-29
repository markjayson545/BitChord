package com.music.bitchord.ui.tv.player

import com.music.bitchord.data.model.MusicVideoType
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.settings.TvVersionMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TvVersionSwitcherTest {

    private fun song(
        id: String,
        isVideo: Boolean = false,
        isPodcast: Boolean = false,
        localUri: String? = null,
    ) = Song(
        videoId = id,
        title = "Title $id",
        artist = "Artist",
        thumbnailUrl = null,
        isVideo = isVideo,
        musicVideoType = if (isVideo) MusicVideoType.OMV else MusicVideoType.ATV,
        isPodcast = isPodcast,
        localUri = localUri,
    )

    @Test
    fun `tvVideoQualityLabel maps standard TV resolutions`() {
        assertEquals("8K", tvVideoQualityLabel(4320))
        assertEquals("4K", tvVideoQualityLabel(2160))
        assertEquals("2K", tvVideoQualityLabel(1440))
        assertEquals("FullHD", tvVideoQualityLabel(1080))
        assertEquals("HD", tvVideoQualityLabel(720))
        assertEquals("480p", tvVideoQualityLabel(480))
    }

    @Test
    fun `onTrackChanged keeps initial state clean when not switching`() {
        val switcher = TvVersionSwitcher()
        assertFalse(switcher.isSwitching)
        assertFalse(switcher.switchingToVideo)
        switcher.onTrackChanged("abc123")
        assertFalse(switcher.isSwitching)
        assertFalse(switcher.switchingToVideo)
    }

    @Test
    fun `AUTO mode does not passively latch to VIDEO when observing a video`() {
        var mode = TvVersionMode.AUTO
        val switcher = TvVersionSwitcher(
            readVersionMode = { mode },
            writeVersionMode = { mode = it },
            isPreferMusicOnly = { false },
            isInParty = { false },
        )

        assertEquals(TvAutoSwitchTarget.NONE, switcher.evaluateObservedSong(song("a0", isVideo = false)))
        assertEquals(TvVersionMode.AUTO, mode)

        assertEquals(TvAutoSwitchTarget.NONE, switcher.evaluateObservedSong(song("omv1", isVideo = true)))
        assertEquals(TvVersionMode.AUTO, mode)
        assertFalse(switcher.stickyVideoMode)

        // Following audio track stays audio in AUTO mode.
        assertEquals(TvAutoSwitchTarget.NONE, switcher.evaluateObservedSong(song("a1", isVideo = false)))
        assertEquals(TvVersionMode.AUTO, mode)
    }

    @Test
    fun `explicit song click while in VIDEO mode aligns session to MUSIC without auto-switching`() {
        var mode = TvVersionMode.VIDEO
        var now = 1_000L
        val switcher = TvVersionSwitcher(
            readVersionMode = { mode },
            writeVersionMode = { mode = it },
            isPreferMusicOnly = { false },
            isInParty = { false },
            clockMs = { now },
        )

        val currentVideo = song("v1", isVideo = true)
        assertEquals(TvAutoSwitchTarget.NONE, switcher.evaluateObservedSong(currentVideo))

        // User browses Home and clicks an album-cover song.
        val clickedSong = song("s2", isVideo = false)
        switcher.onExplicitPlayIntent(clickedSong)

        // During playSongs() suspension, mode is not yet flipped and outgoing video is NOT blanked.
        assertEquals(TvVersionMode.VIDEO, mode)
        assertFalse(switcher.shouldSuppressVideoPicture(currentVideo))
        assertEquals(TvAutoSwitchTarget.NONE, switcher.evaluateObservedSong(currentVideo))

        // Clicked song arrives: commits MUSIC mode and plays directly as audio with zero auto-switch.
        now += 120L
        assertEquals(TvAutoSwitchTarget.NONE, switcher.evaluateObservedSong(clickedSong))
        assertEquals(TvVersionMode.MUSIC, mode)
        assertFalse(switcher.stickyVideoMode)

        // Subsequent queued video auto-switches to MUSIC to continue the music session.
        assertEquals(TvAutoSwitchTarget.TO_MUSIC, switcher.evaluateObservedSong(song("v3", isVideo = true)))
    }

    @Test
    fun `explicit video click while in MUSIC mode aligns session to VIDEO without auto-switching`() {
        var mode = TvVersionMode.MUSIC
        var now = 2_000L
        val switcher = TvVersionSwitcher(
            readVersionMode = { mode },
            writeVersionMode = { mode = it },
            isPreferMusicOnly = { false },
            isInParty = { false },
            clockMs = { now },
        )

        val currentSong = song("s1", isVideo = false)
        assertEquals(TvAutoSwitchTarget.NONE, switcher.evaluateObservedSong(currentSong))

        // User clicks a music video card.
        val clickedVideo = song("v2", isVideo = true)
        switcher.onExplicitPlayIntent(clickedVideo)

        // While playSongs() suspends, outgoing song does not auto-switch, and video picture isn't suppressed.
        assertFalse(switcher.shouldSuppressVideoPicture(clickedVideo))
        assertEquals(TvAutoSwitchTarget.NONE, switcher.evaluateObservedSong(currentSong))

        // Clicked video arrives: commits VIDEO mode and plays directly as video with zero auto-switch.
        now += 150L
        assertEquals(TvAutoSwitchTarget.NONE, switcher.evaluateObservedSong(clickedVideo))
        assertEquals(TvVersionMode.VIDEO, mode)
        assertTrue(switcher.stickyVideoMode)
        assertFalse(switcher.shouldSuppressVideoPicture(clickedVideo))

        // Subsequent queued audio track auto-switches to VIDEO to continue the video session.
        assertEquals(TvAutoSwitchTarget.TO_VIDEO, switcher.evaluateObservedSong(song("s3", isVideo = false)))
    }

    @Test
    fun `pending explicit intent expires after TTL so queue continuation recovers if playSongs fails`() {
        var mode = TvVersionMode.VIDEO
        var now = 10_000L
        val switcher = TvVersionSwitcher(
            readVersionMode = { mode },
            writeVersionMode = { mode = it },
            isPreferMusicOnly = { false },
            isInParty = { false },
            clockMs = { now },
        )

        switcher.onExplicitPlayIntent(song("never_arrived", isVideo = false))
        // Immediately after: stale/unrelated track is ignored.
        assertEquals(TvAutoSwitchTarget.NONE, switcher.evaluateObservedSong(song("a1", isVideo = false)))
        assertEquals(TvVersionMode.VIDEO, mode)

        // After TTL expires, normal VIDEO mode auto-switching resumes cleanly.
        now += TvVersionSwitcher.EXPLICIT_INTENT_TTL_MS + 1L
        assertEquals(TvAutoSwitchTarget.TO_VIDEO, switcher.evaluateObservedSong(song("a2", isVideo = false)))
        assertEquals(TvVersionMode.VIDEO, mode)
    }

    @Test
    fun `queue continuation preserves manual toggle mode across tracks and party or preferMusicOnly pauses it`() {
        var mode = TvVersionMode.AUTO
        var preferMusicOnly = false
        var inParty = false
        val switcher = TvVersionSwitcher(
            readVersionMode = { mode },
            writeVersionMode = { mode = it },
            isPreferMusicOnly = { preferMusicOnly },
            isInParty = { inParty },
        )

        // Manual toggle to Video persists VIDEO mode across subsequent audio tracks.
        switcher.applyManualToggleMode(targetIsVideo = true)
        assertEquals(TvVersionMode.VIDEO, mode)
        assertTrue(switcher.stickyVideoMode)
        assertEquals(TvAutoSwitchTarget.TO_VIDEO, switcher.evaluateObservedSong(song("a1", isVideo = false)))
        assertEquals(TvAutoSwitchTarget.TO_VIDEO, switcher.evaluateObservedSong(song("a2", isVideo = false)))

        // Manual toggle to Music persists MUSIC mode across subsequent video tracks.
        switcher.applyManualToggleMode(targetIsVideo = false)
        assertEquals(TvVersionMode.MUSIC, mode)
        assertFalse(switcher.stickyVideoMode)
        assertEquals(TvAutoSwitchTarget.NONE, switcher.evaluateObservedSong(song("a3", isVideo = false)))
        assertEquals(TvAutoSwitchTarget.TO_MUSIC, switcher.evaluateObservedSong(song("omv3", isVideo = true)))
        assertEquals(TvAutoSwitchTarget.TO_MUSIC, switcher.evaluateObservedSong(song("omv4", isVideo = true)))

        // preferMusicOnly and party pause auto-switching without clearing mode.
        preferMusicOnly = true
        assertEquals(TvAutoSwitchTarget.NONE, switcher.evaluateObservedSong(song("omv5", isVideo = true)))
        preferMusicOnly = false
        inParty = true
        assertEquals(TvAutoSwitchTarget.NONE, switcher.evaluateObservedSong(song("omv6", isVideo = true)))
        inParty = false

        // Toggling back to Video resumes sticky VIDEO mode.
        switcher.applyManualToggleMode(targetIsVideo = true)
        assertEquals(TvVersionMode.VIDEO, mode)
        assertEquals(TvAutoSwitchTarget.TO_VIDEO, switcher.evaluateObservedSong(song("a4", isVideo = false)))

        preferMusicOnly = true
        assertEquals(TvAutoSwitchTarget.NONE, switcher.evaluateObservedSong(song("a5", isVideo = false)))
        // Under preferMusicOnly, manual single-track video override must NOT persist global VIDEO mode.
        mode = TvVersionMode.MUSIC
        switcher.applyManualToggleMode(targetIsVideo = true)
        assertEquals(TvVersionMode.MUSIC, mode)
        preferMusicOnly = false

        inParty = true
        mode = TvVersionMode.VIDEO
        assertEquals(TvAutoSwitchTarget.NONE, switcher.evaluateObservedSong(song("a6", isVideo = false)))
    }

    @Test
    fun `preferMusicOnly clears pending explicit intent so rewritten video IDs never stall state`() {
        var mode = TvVersionMode.AUTO
        var preferMusicOnly = true
        val switcher = TvVersionSwitcher(
            readVersionMode = { mode },
            writeVersionMode = { mode = it },
            isPreferMusicOnly = { preferMusicOnly },
            isInParty = { false },
        )

        switcher.onExplicitPlayIntent(song("vid1", isVideo = true))
        assertEquals(TvVersionMode.AUTO, mode)
        // Even if PlaybackService immediately rewrote vid1 -> aud1, switcher is not stuck waiting on vid1.
        assertEquals(TvAutoSwitchTarget.NONE, switcher.evaluateObservedSong(song("aud1", isVideo = false)))
        assertEquals(TvVersionMode.AUTO, mode)
    }

    @Test
    fun `podcasts and local files cannot switch versions and never mutate mode`() {
        var mode = TvVersionMode.VIDEO
        val switcher = TvVersionSwitcher(
            readVersionMode = { mode },
            writeVersionMode = { mode = it },
            isPreferMusicOnly = { false },
            isInParty = { false },
        )

        val podcast = song("pod1", isPodcast = true)
        val local = song("loc1", localUri = "file:///usb/track.flac")
        val music = song("m1", isVideo = false)

        assertFalse(switcher.canSwitchVersion(podcast))
        assertFalse(switcher.canSwitchVersion(local))
        assertTrue(switcher.canSwitchVersion(music))

        switcher.onExplicitPlayIntent(podcast)
        assertEquals(TvAutoSwitchTarget.NONE, switcher.evaluateObservedSong(podcast))
        assertEquals(TvVersionMode.VIDEO, mode)

        switcher.onExplicitPlayIntent(local)
        assertEquals(TvAutoSwitchTarget.NONE, switcher.evaluateObservedSong(local))
        assertEquals(TvVersionMode.VIDEO, mode)

        // Following normal audio track still honors VIDEO mode.
        assertEquals(TvAutoSwitchTarget.TO_VIDEO, switcher.evaluateObservedSong(music))
    }

    @Test
    fun `evaluateQueuedSong and shouldSuppressVideoPicture respect active mode`() {
        var mode = TvVersionMode.AUTO
        var preferMusicOnly = false
        var inParty = false
        val switcher = TvVersionSwitcher(
            readVersionMode = { mode },
            writeVersionMode = { mode = it },
            isPreferMusicOnly = { preferMusicOnly },
            isInParty = { inParty },
        )

        val audio = song("q_audio", isVideo = false)
        val video = song("q_video", isVideo = true)
        val podcast = song("q_pod", isPodcast = true)
        val local = song("q_loc", localUri = "file:///local.mp3")

        // AUTO never pre-converts or suppresses.
        assertEquals(TvAutoSwitchTarget.NONE, switcher.evaluateQueuedSong(audio))
        assertEquals(TvAutoSwitchTarget.NONE, switcher.evaluateQueuedSong(video))
        assertFalse(switcher.shouldSuppressVideoPicture(video))
        assertTrue(switcher.isVideoDisplayed(video))
        assertFalse(switcher.isVideoDisplayed(audio))

        // VIDEO mode converts upcoming audio items only.
        mode = TvVersionMode.VIDEO
        assertEquals(TvAutoSwitchTarget.TO_VIDEO, switcher.evaluateQueuedSong(audio))
        assertEquals(TvAutoSwitchTarget.NONE, switcher.evaluateQueuedSong(video))
        assertEquals(TvAutoSwitchTarget.NONE, switcher.evaluateQueuedSong(podcast))
        assertEquals(TvAutoSwitchTarget.NONE, switcher.evaluateQueuedSong(local))
        assertFalse(switcher.shouldSuppressVideoPicture(video))

        // MUSIC mode converts upcoming video items and suppresses video picture immediately.
        mode = TvVersionMode.MUSIC
        assertEquals(TvAutoSwitchTarget.TO_MUSIC, switcher.evaluateQueuedSong(video))
        assertEquals(TvAutoSwitchTarget.NONE, switcher.evaluateQueuedSong(audio))
        assertEquals(TvAutoSwitchTarget.NONE, switcher.evaluateQueuedSong(podcast))
        assertEquals(TvAutoSwitchTarget.NONE, switcher.evaluateQueuedSong(local))
        assertTrue(switcher.shouldSuppressVideoPicture(video))
        assertFalse(switcher.isVideoDisplayed(video))
        assertFalse(switcher.shouldSuppressVideoPicture(audio))

        // preferMusicOnly and party pause proactive queue conversion.
        preferMusicOnly = true
        assertEquals(TvAutoSwitchTarget.NONE, switcher.evaluateQueuedSong(video))
        assertFalse(switcher.shouldSuppressVideoPicture(video))
        preferMusicOnly = false
        inParty = true
        assertEquals(TvAutoSwitchTarget.NONE, switcher.evaluateQueuedSong(video))
        assertFalse(switcher.shouldSuppressVideoPicture(video))
    }

    @Test
    fun `rejected swap SessionResult clears isSwitching immediately`() {
        val switcher = TvVersionSwitcher(
            readVersionMode = { TvVersionMode.MUSIC },
            writeVersionMode = {},
            isPreferMusicOnly = { false },
            isInParty = { false },
        )

        switcher.markSwitchingForTest(targetId = "vid_target", toVideo = true)
        assertTrue(switcher.isSwitching)
        assertTrue(switcher.switchingToVideo)
        assertEquals("vid_target", switcher.pendingVideoId)
        assertEquals("vid_target", switcher.lastSwitchedToVideoId)

        // Rejection for an unrelated ID does nothing.
        switcher.onSwapResult(expectedId = "other_id", accepted = false)
        assertTrue(switcher.isSwitching)

        // Rejection for the active swap target clears all switching state immediately.
        switcher.onSwapResult(expectedId = "vid_target", accepted = false)
        assertFalse(switcher.isSwitching)
        assertFalse(switcher.switchingToVideo)
        assertNull(switcher.pendingVideoId)
        assertNull(switcher.lastSwitchedToVideoId)
    }

    @Test
    fun `computeMappedVideoStartMs applies alignment lead and EOF clamping`() {
        // Playing track adds 1,200ms lead on top of aligned position.
        val playingStart = computeMappedVideoStartMs(
            sourceId = "aud1",
            targetId = "vid1",
            rawPosMs = 30_000L,
            isPlaying = true,
            targetDurationMs = 240_000L,
            alignPosition = { _, _, pos, _ -> pos + 5_000L },
        )
        assertEquals(36_200L, playingStart)

        // Paused track adds zero lead.
        val pausedStart = computeMappedVideoStartMs(
            sourceId = "aud1",
            targetId = "vid1",
            rawPosMs = 30_000L,
            isPlaying = false,
            targetDurationMs = 240_000L,
            alignPosition = { _, _, pos, _ -> pos + 5_000L },
        )
        assertEquals(35_000L, pausedStart)

        // Near EOF clamps safely to targetDurationMs - 500ms.
        val eofClamped = computeMappedVideoStartMs(
            sourceId = "aud1",
            targetId = "vid1",
            rawPosMs = 239_500L,
            isPlaying = true,
            targetDurationMs = 240_000L,
            alignPosition = { _, _, pos, _ -> pos },
        )
        assertEquals(239_500L, eofClamped)
    }
}
