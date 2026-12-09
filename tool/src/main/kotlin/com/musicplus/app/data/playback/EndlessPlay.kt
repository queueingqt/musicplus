package com.musicplus.app.data.playback

import com.musicplus.app.PlaybackState
import com.musicplus.app.Track
import kotlin.random.Random

/**
 * When endless play should add songs, and how many. Pure: it is fed [PlaybackState] and answers a number, like [TrackEnd] and [Advance].
 *
 * It tops the queue up while songs still remain, never at the very end: a song that has to be fetched needs time (a streamed one
 * 30 to 100 s on a weak link, see [PlayQueue.Timing]), and a queue that runs dry first is a gap in the music.
 */
object EndlessPlay {
    /** Top up once fewer than this many playable songs are left after the current one. */
    const val TOP_UP_WHEN_FEWER_THAN = 3

    /** How many songs one top-up adds: enough to be ahead of the player, few enough to stay editable and not flood the fetch scheduler. */
    const val BATCH = 5

    /** How many songs to ask for now: [BATCH], or 0 when endless play is off, nothing is playing, or enough is still ahead. */
    fun wanted(s: PlaybackState, playable: (Track) -> Boolean): Int {
        // Only while playing: a restored queue that has not been started, or one that is paused, is not the person's to grow behind their back.
        if (!s.endlessPlay || !s.isPlaying || s.queue.isEmpty() || s.currentIndex !in s.queue.indices) return 0
        val ahead = (s.currentIndex + 1 until s.queue.size).count { playable(s.queue[it]) }
        return if (ahead < TOP_UP_WHEN_FEWER_THAN) BATCH else 0
    }
}

/**
 * Keeps endless play from asking again while a request is running, and from hammering a source that keeps coming back empty or
 * failing: the wait doubles after each miss up to [MAX_BACKOFF_MS], and a success starts it over. Time is passed in, so it is testable.
 */
class EndlessPlayGate {
    private var inFlight = false
    private var retryAtMs = 0L
    private var backoffMs = 0L

    /** True if a request may start now; if so the caller must report [finished]. */
    fun tryStart(nowMs: Long): Boolean {
        if (inFlight || nowMs < retryAtMs) return false
        inFlight = true
        return true
    }

    /** [added] is how many songs the request put on the queue: none counts as a miss, whether it failed or simply found nothing. */
    fun finished(added: Int, nowMs: Long) {
        inFlight = false
        if (added > 0) {
            backoffMs = 0L
            // Not at once: if the songs just added fail to be taken by the queue, this keeps the failure from becoming a loop.
            retryAtMs = nowMs + MIN_SPACING_MS
        } else {
            backoffMs = if (backoffMs == 0L) FIRST_BACKOFF_MS else (backoffMs * 2).coerceAtMost(MAX_BACKOFF_MS)
            retryAtMs = nowMs + backoffMs
        }
    }

    /** A started request was abandoned (the queue it was for was replaced): not a miss, so the wait stays as it was. */
    fun cancel() {
        inFlight = false
    }

    /** Forgets a miss, for a change that makes a retry worthwhile at once (the setting switched on, a server back). */
    fun reset() {
        inFlight = false
        retryAtMs = 0L
        backoffMs = 0L
    }

    companion object {
        const val MIN_SPACING_MS = 5_000L
        const val FIRST_BACKOFF_MS = 30_000L
        const val MAX_BACKOFF_MS = 5 * 60_000L
    }
}

/** Where a suggestion came from, best first: the server's own idea of "similar", then what is known of the artist, then the library itself. */
enum class SuggestionTier(val weight: Double) {
    SIMILAR_SONGS(3.0),
    SIMILAR_ARTISTS(2.0),
    LOCAL(1.0),
}

/** A song that could be queued, and how it was found. [matchesTaste] is the source saying it is of a kind (a genre) the person has been playing lately; the ranker sees artists for itself. */
data class Candidate(val track: Track, val tier: SuggestionTier, val matchesTaste: Boolean = false)

/**
 * Chooses which of the [Candidate]s to queue. Pure and deterministic given [random], so a test can fix the jitter.
 *
 * Rules, in the order they decide:
 *  - never a song already queued or heard lately ([recentIds]), and never one that cannot be played now;
 *  - a better [SuggestionTier] ranks higher; a favorite a little higher; a song by an artist of the last few played, or one the source says
 *    matches what is being played ([Candidate.matchesTaste]), a little higher still (the local tier has nothing else to go on);
 *  - a random jitter smaller than either bonus, so it breaks ties between like songs without outvoting a favorite or a taste match;
 *  - no more than [MAX_SAME_ARTIST_IN_A_ROW] songs by one artist in a row, counting the end of the queue the new songs follow.
 */
object Suggestions {
    const val MAX_SAME_ARTIST_IN_A_ROW = 2
    private const val FAVORITE_BONUS = 0.5
    private const val TASTE_BONUS = 0.4
    private const val JITTER = 0.3

    /** How many of the most recent songs of the queue count as the taste to follow. */
    const val TASTE_WINDOW = 5

    fun pick(
        candidates: List<Candidate>,
        queue: List<Track>,
        recentIds: Set<String>,
        count: Int,
        playable: (Track) -> Boolean,
        random: Random = Random.Default,
    ): List<Track> {
        if (count <= 0) return emptyList()
        val taken = queue.mapTo(HashSet()) { it.id } + recentIds
        val taste = queue.takeLast(TASTE_WINDOW)
        val tasteArtists = taste.mapNotNull { artistKey(it) }.toSet()

        // One entry per song, under its best tier.
        val best = LinkedHashMap<String, Candidate>()
        for (c in candidates) {
            if (c.track.id in taken || !playable(c.track)) continue
            val have = best[c.track.id]
            if (have == null || c.tier.weight > have.tier.weight) best[c.track.id] = c
        }
        val scored = best.values.map { c ->
            var score = c.tier.weight + random.nextDouble() * JITTER
            if (c.track.isFavorite) score += FAVORITE_BONUS
            if (c.matchesTaste || artistKey(c.track) in tasteArtists) score += TASTE_BONUS
            c to score
        }.sortedByDescending { it.second }.map { it.first }.toMutableList()

        val chosen = ArrayList<Track>(count)
        val run = ArrayDeque<Track>(queue.takeLast(MAX_SAME_ARTIST_IN_A_ROW))
        while (chosen.size < count) {
            val next = scored.firstOrNull { !wouldRepeat(run, it.track) } ?: break
            scored.remove(next)
            chosen += next.track
            run.addLast(next.track)
            if (run.size > MAX_SAME_ARTIST_IN_A_ROW) run.removeFirst()
        }
        return chosen
    }

    /** Whether [track] would make a run of one artist longer than allowed after [tail] (the last few songs, oldest first). */
    private fun wouldRepeat(tail: List<Track>, track: Track): Boolean {
        val key = artistKey(track) ?: return false
        return tail.size >= MAX_SAME_ARTIST_IN_A_ROW && tail.takeLast(MAX_SAME_ARTIST_IN_A_ROW).all { artistKey(it) == key }
    }

    /** What makes two songs "the same artist": the id when there is one, else the name; null when the song says nothing, which matches nothing. */
    private fun artistKey(track: Track): String? = track.artistId ?: track.artistName?.lowercase()
}
