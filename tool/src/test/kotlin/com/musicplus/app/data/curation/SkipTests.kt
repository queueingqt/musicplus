package com.musicplus.app.data.curation

import com.musicplus.app.PlaybackState
import com.musicplus.app.Track
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun track(id: String) = Track(
    id = id, title = id, albumId = null, albumName = null, artistId = null, artistName = null, trackNumber = null,
    durationSec = 200, coverArtId = null, isFavorite = false, downloadStatus = null, localFilePath = null,
)

class SkipTrackerTest {
    private var now = 0L
    private val tracker = SkipTracker { now }
    private val queue = listOf(track("a"), track("b"), track("c"))

    private fun st(index: Int, positionMs: Long, playing: Boolean = true) =
        PlaybackState(queue = queue, currentIndex = index, isPlaying = playing, positionMs = positionMs, durationMs = 200_000)

    /** Plays song [index] from [from] to [to] ms in one-second steps. */
    private fun play(index: Int, from: Long, to: Long): SongOutcome? {
        var out: SongOutcome? = null
        var p = from
        while (p <= to) { tracker.observe(st(index, p))?.let { out = it }; now += 1000; p += 1000 }
        return out
    }

    @Test fun `moving on early is a skip with the time actually heard`() {
        assertNull(play(0, 0, 7_000))
        val out = tracker.observe(st(1, 0))
        assertTrue(out is SongOutcome.Skipped && out.trackId == "a")
        assertTrue(out.heardMs in 6_000L..7_000L, "heard ${out.heardMs}")
    }

    @Test fun `playing to the end is finished, not skipped`() {
        play(0, 0, 197_000)
        val out = tracker.observe(st(1, 0))
        assertTrue(out is SongOutcome.Finished && out.trackId == "a")
    }

    @Test fun `a tap on another song is the person choosing, not a skip`() {
        play(0, 0, 9_000)
        tracker.beginPlay()
        assertNull(tracker.observe(st(2, 0)))
    }

    @Test fun `a song that never played is not counted`() {
        tracker.observe(st(0, 0, playing = false))
        now += 1000
        assertNull(tracker.observe(st(1, 0, playing = false)))
    }

    @Test fun `a seek to the end then moving on is not read as having heard the song`() {
        play(0, 0, 3_000)
        tracker.observe(st(0, 197_000)) // a jump, adds no heard time
        now += 1000
        val out = tracker.observe(st(1, 0))
        // Position was near the end, so it is "finished", but the heard time stays 3-4 s: a consumer must look at heardMs too.
        assertTrue(out is SongOutcome.Finished && out.heardMs < 5_000)
    }
}

class SkipInferenceTest {
    private fun skip(heard: Long = 3_000, dur: Long = 200_000, step: Double? = 0.9, fam: Double? = 0.5, hours: Double? = null, run: Int = 1, endless: Boolean = true) =
        SkipInference.Skip(heard, dur, step, fam, hours, run, endless)

    @Test fun `a quick skip after a big step blames the mood`() {
        val r = SkipInference.read(skip(step = 1.2, fam = 0.9))
        assertEquals(1.0, r.weight, 1e-9)
        assertTrue(r.moodPenalty > 0.9 && r.songPenalty < 0.05)
    }

    @Test fun `a quick skip after a small step blames the song`() {
        val r = SkipInference.read(skip(step = 0.1, fam = 0.0))
        assertTrue(r.songPenalty > 0.5 && r.moodPenalty < 0.2, "$r")
    }

    @Test fun `a late skip is a reaction to the music, not a verdict`() {
        assertEquals(0.0, SkipInference.read(skip(heard = 120_000)).weight)
        val mid = SkipInference.read(skip(heard = 50_000))
        assertTrue(mid.weight in 0.1..0.45, "$mid")
    }

    @Test fun `skips in a row count for less and the third makes skip mode`() {
        val first = SkipInference.read(skip(run = 1)).weight
        val second = SkipInference.read(skip(run = 2)).weight
        val third = SkipInference.read(skip(run = 3))
        assertEquals(first / 2, second, 1e-9)
        assertTrue(third.skipMode && third.songPenalty == 0.0)
    }

    @Test fun `a song heard lately gets no song penalty`() {
        assertEquals(0.0, SkipInference.read(skip(step = 0.1, fam = 0.0, hours = 3.0)).songPenalty)
        assertTrue(SkipInference.read(skip(step = 0.1, fam = 0.0, hours = 400.0)).songPenalty > 0.0)
    }

    @Test fun `a song the person chose says nothing about endless play`() {
        val r = SkipInference.read(skip(endless = false))
        assertEquals(0.0, r.weight); assertEquals(0.0, r.songPenalty); assertEquals(0.0, r.moodPenalty)
    }

    @Test fun `an unknown step is shared evenly`() {
        val r = SkipInference.read(skip(step = null, fam = null))
        assertEquals(r.songPenalty / SkipInference.SONG_PENALTY_PER_SKIP, r.moodPenalty, 1e-9)
    }
}

class SessionMoodTest {
    @Test fun `mood readings widen steps and songs that play through relax them`() {
        val m = SessionMood()
        val reading = SkipInference.Reading(1.0, 0.0, 1.0, false)
        m.onSkipped(reading)
        assertEquals(1.5, m.stepScale, 1e-9)
        m.onFinished(SongVibe(Family.POP, 0.2, true))
        assertEquals(1.4, m.stepScale, 1e-9)
        assertEquals(0, m.skipsInARow)
        assertEquals(Family.POP, m.anchor!!.family)
    }

    @Test fun `widening is capped and three skips in a row is skip mode`() {
        val m = SessionMood()
        repeat(10) { m.onSkipped(SkipInference.Reading(1.0, 0.0, 1.0, false)) }
        assertEquals(SessionMood.MAX_SCALE, m.stepScale, 1e-9)
        assertTrue(m.skipMode)
        m.onFinished(null)
        assertFalse(m.skipMode)
    }
}
