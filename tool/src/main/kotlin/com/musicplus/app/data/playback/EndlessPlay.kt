package com.musicplus.app.data.playback

import com.musicplus.app.PlaybackState
import com.musicplus.app.Track
import com.musicplus.app.data.curation.SongVibe
import com.musicplus.app.data.curation.Vibe
import com.musicplus.app.data.curation.VibeContext
import kotlin.random.Random

/**
 * When endless play should add songs, and how many. Pure: it is fed [PlaybackState] and answers a number, like [TrackEnd] and [Advance].
 *
 * It tops the queue up while songs still remain, never at the very end: a song that has to be fetched needs time (a streamed one
 * 30 to 100 s on a weak link, see [PlayQueue.Timing]), and a queue that runs dry first is a gap in the music.
 */
object EndlessPlay {
    /** Top up once fewer than this many playable songs are left after the current one. */
    const val TOP_UP_WHEN_FEWER_THAN = 5

    /** How many songs one top-up adds: enough to be ahead of the player, few enough to stay editable and not flood the fetch scheduler. */
    const val BATCH = 5

    /** How many songs back, from the current one, still count as "just heard" and are not suggested again at once. About an hour and a half of music. */
    const val RECENTLY_PLAYED_WINDOW = 25

    /** The songs endless play must not add again right now: the ones about to play, the current one, and the last [RECENTLY_PLAYED_WINDOW] before it. Older ones are the history's business, so a small library can come round again. */
    fun alreadyThere(s: PlaybackState): Set<String> =
        s.queue.drop((s.currentIndex - RECENTLY_PLAYED_WINDOW).coerceAtLeast(0)).mapTo(HashSet()) { it.id }

    /**
     * Which server the library's suggestions are drawn from. The server of the last song when it answers (ids never cross servers
     * within one query, and the music stays of a kind); otherwise the server of the latest song in [seedServerIds] (oldest first)
     * whose server does, and otherwise any server that is on and reachable. A queue stranded on a server that is off, gone or
     * unreachable would otherwise be offered only that server's songs, none of which can play. Null when no server answers.
     */
    fun sourceServer(seedServerIds: List<String>, standing: com.musicplus.app.data.ServerStanding): String? {
        val last = seedServerIds.lastOrNull() ?: return null
        if (standing.usable(last)) return last
        return seedServerIds.asReversed().firstOrNull { standing.usable(it) }
            ?: standing.servers.map { it.id }.firstOrNull { standing.usable(it) }
    }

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

    /** True while a request is running: nothing else may start, and its end is when to look again. */
    val busy: Boolean get() = inFlight

    /** How long from [nowMs] until a request may start again (0 when one may now); the wait out of a miss, or the spacing after a success. */
    fun waitMs(nowMs: Long): Long = (retryAtMs - nowMs).coerceAtLeast(0L)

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
        const val MIN_SPACING_MS = 1_500L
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
data class Candidate(val track: Track, val tier: SuggestionTier, val matchesTaste: Boolean = false, val vibe: SongVibe? = null)

/** What the history knows of one song: how many listens counted, and when the last one was (epoch ms). */
data class PlayStat(val count: Int, val lastPlayedMs: Long)

/**
 * Chooses which of the [Candidate]s to queue. Pure and deterministic given [random], so a test can fix the jitter.
 *
 * Rules, in the order they decide:
 *  - never a song in [excluded] (the songs about to play, the ones that just did, and what was added lately) or one that cannot be played now;
 *  - a better [SuggestionTier] ranks higher; a favorite a little higher; a song by an artist of the last few played, or one the source
 *    says matches what is being played ([Candidate.matchesTaste]), a little higher still;
 *  - **the history, in balance**: how much a song has been listened to is a sign it is liked, so it earns a bonus that grows with the
 *    count but flattens out ([POPULARITY_BONUS] at [POPULARITY_SATURATION] listens, so ten thousand plays are not worth more than
 *    twenty); how lately it was heard is a sign it is about to become annoying, so it carries a penalty that starts large
 *    ([REPEAT_PENALTY]) and halves every [REPEAT_HALF_LIFE_HOURS]. A song heard minutes ago is held back whatever its count; a
 *    well-loved song comes back within a day or so; one heard once, long ago, is neither helped nor hindered. The penalty is soft
 *    on purpose: a small library or a phone with little downloaded still gets music, repeats just come last;
 *  - no more than one favorite in every [FAVORITE_EVERY] songs, counting the end of the queue;
 *  - a random jitter smaller than any bonus, so it breaks ties between like songs without outvoting them;
 *  - no more than [MAX_SAME_ARTIST_IN_A_ROW] songs by one artist in a row, counting the end of the queue the new songs follow.
 */
object Suggestions {
    const val MAX_SAME_ARTIST_IN_A_ROW = 2
    private const val FAVORITE_BONUS = 0.2

    /**
     * Liked songs are a share of an endless session, not the whole of it: an hour of mostly liked songs is a playlist, not a way through the
     * library. At most one song in [FAVORITE_EVERY] is a favorite, whatever its score (a favorite is also usually a much-heard song, so the
     * bonuses add up fast). Only when nothing else can be chosen is the spacing given up, so a library of nothing but favorites still plays.
     */
    const val FAVORITE_EVERY = 3
    private const val TASTE_BONUS = 0.4
    private const val JITTER = 0.3

    /** With vibe matching the ranking has more to say, so the tie-break jitter is wider: variety between songs that fit equally. */
    private const val VIBE_JITTER = 0.6

    /** How much a unit of vibe cost (see [VibeContext.cost]) takes from a score; tier weights are 1 to 3, so a big step outweighs a tier. */
    const val VIBE_WEIGHT = 2.0

    /** What a unit of standing skip penalty takes from a score. */
    const val SONG_PENALTY_WEIGHT = 2.0

    /** The most a song's popularity adds, reached at [POPULARITY_SATURATION] listens. */
    const val POPULARITY_BONUS = 1.0
    const val POPULARITY_SATURATION = 20

    /** What a song heard just now loses, and how long that takes to halve. At 6 h it is about 2.1, at 24 h 0.75, at 3 days 0.05. */
    const val REPEAT_PENALTY = 3.0
    const val REPEAT_HALF_LIFE_HOURS = 12.0

    /** How many of the most recent songs of the queue count as the taste to follow. */
    const val TASTE_WINDOW = 5

    /** What the history adds to (or takes from) a song's score at [nowMs]. Public so the balance can be tested and tuned on its own. */
    fun historyAdjustment(stat: PlayStat?, nowMs: Long): Double {
        if (stat == null || stat.count <= 0) return 0.0
        val popularity = POPULARITY_BONUS * minOf(1.0, Math.log1p(stat.count.toDouble()) / Math.log1p(POPULARITY_SATURATION.toDouble()))
        val hoursSince = ((nowMs - stat.lastPlayedMs).coerceAtLeast(0L)) / 3_600_000.0
        val recency = REPEAT_PENALTY * Math.pow(0.5, hoursSince / REPEAT_HALF_LIFE_HOURS)
        return popularity - recency
    }

    fun pick(
        candidates: List<Candidate>,
        queue: List<Track>,
        excluded: Set<String>,
        count: Int,
        playable: (Track) -> Boolean,
        history: Map<String, PlayStat> = emptyMap(),
        nowMs: Long = 0L,
        random: Random = Random.Default,
        /** Matching of genre families and energy to the song before, when there is something to match with (see [VibeContext]); null leaves the ranking as it was. */
        vibe: VibeContext? = null,
    ): List<Track> {
        if (count <= 0) return emptyList()
        val taste = queue.takeLast(TASTE_WINDOW)
        val tasteArtists = taste.mapNotNull { artistKey(it) }.toSet()

        // One entry per song, under its best tier.
        val best = LinkedHashMap<String, Candidate>()
        for (c in candidates) {
            if (c.track.id in excluded || !playable(c.track)) continue
            val have = best[c.track.id]
            if (have == null || c.tier.weight > have.tier.weight) best[c.track.id] = c
        }
        val jitter = if (vibe != null) VIBE_JITTER else JITTER
        val scored = best.values.map { c ->
            var score = c.tier.weight + random.nextDouble() * jitter + historyAdjustment(history[c.track.id], nowMs)
            if (c.track.isFavorite) score += FAVORITE_BONUS
            if (c.matchesTaste || artistKey(c.track) in tasteArtists) score += TASTE_BONUS
            if (vibe != null) score -= SONG_PENALTY_WEIGHT * vibe.songPenalty(c.track.id)
            c to score
        }.sortedByDescending { it.second }.toMutableList()

        val chosen = ArrayList<Track>(count)
        val run = ArrayDeque<Track>(queue.takeLast(MAX_SAME_ARTIST_IN_A_ROW))
        var before: SongVibe? = vibe?.start
        val recentFavorites = ArrayDeque<Boolean>(queue.takeLast(FAVORITE_EVERY - 1).map { it.isFavorite })
        while (chosen.size < count) {
            val favoriteDue = recentFavorites.any { it }
            val fits = { c: Pair<Candidate, Double> -> !wouldRepeat(run, c.first.track) && !(favoriteDue && c.first.track.isFavorite) }
            val allowed = scored.filter(fits).ifEmpty { scored.filter { !wouldRepeat(run, it.first.track) } }
            val next = if (vibe == null) {
                allowed.firstOrNull()
            } else {
                // Each pick is matched against the one before it, and the drifting target moves a little for every song: a batch of five
                // is a path, not five independent draws.
                val target = vibe.nextTarget()
                allowed.maxByOrNull { (c, score) -> score - VIBE_WEIGHT * vibe.cost(before, c.vibe, target) }
            } ?: break
            scored.remove(next)
            before = next.first.vibe ?: before
            chosen += next.first.track
            run.addLast(next.first.track)
            recentFavorites.addLast(next.first.track.isFavorite)
            if (recentFavorites.size > FAVORITE_EVERY - 1) recentFavorites.removeFirst()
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
