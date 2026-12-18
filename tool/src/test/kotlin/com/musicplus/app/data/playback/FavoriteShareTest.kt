package com.musicplus.app.data.playback

import com.musicplus.app.Track
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertTrue

/** How much of an endless session is liked songs: it is a pleasant listen and a way into the rest of the library, so liked songs must not crowd the others out. */
class FavoriteShareTest {
    private fun track(id: String, artist: String, favorite: Boolean) = Track(
        id = id, title = id, albumId = null, albumName = null, artistId = artist, artistName = artist, trackNumber = null,
        durationSec = 200, coverArtId = null, isFavorite = favorite, downloadStatus = null, localFilePath = null,
    )

    /** A library of 2000 songs, [likedShare] of them liked; liked songs have been heard far more often. Returns the liked share of 600 picks. */
    private fun likedShareOfSession(likedShare: Double, seed: Int): Double {
        val rnd = Random(seed)
        val now = 1_000_000_000_000L
        val songs = (0 until 2000).map { track("s$it", "a${it % 150}", rnd.nextDouble() < likedShare) }
        val history = songs.associate { s ->
            s.id to PlayStat(if (s.isFavorite) 5 + rnd.nextInt(30) else rnd.nextInt(4), now - (1 + rnd.nextInt(400)) * 3_600_000L)
        }.filterValues { it.count > 0 }
        val queue = ArrayList<Track>().apply { add(songs[0]) }
        var liked = 0
        var total = 0
        val heard = HashMap<String, PlayStat>(history)
        repeat(120) {
            // The mix endlessCandidates builds: 30 of the last artists' songs, 20 liked, 40 at random.
            val last = queue.last()
            val candidates = songs.filter { it.artistId == last.artistId }.shuffled(rnd).take(30).map { Candidate(it, SuggestionTier.LOCAL) } +
                songs.filter { it.isFavorite }.shuffled(rnd).take(20).map { Candidate(it, SuggestionTier.LOCAL) } +
                songs.shuffled(rnd).take(40).map { Candidate(it, SuggestionTier.LOCAL) }
            val excluded = queue.takeLast(100).mapTo(HashSet()) { it.id }
            val picked = Suggestions.pick(candidates, queue, excluded, 5, { true }, heard, now, rnd)
            for (t in picked) {
                queue += t
                total++
                if (t.isFavorite) liked++
                heard[t.id] = PlayStat((heard[t.id]?.count ?: 0) + 1, now)
            }
        }
        return liked / total.toDouble()
    }

    @Test
    fun likedSongsAreAMinorityWhenFewSongsAreLiked() {
        val share = (1..5).map { likedShareOfSession(0.08, it) }.average()
        println("liked share of picks, 8% of the library liked: $share")
        assertTrue(share < 0.40, "liked songs were $share of the picks")
    }

    @Test
    fun likedSongsAreAMinorityEvenWhenHalfTheLibraryIsLiked() {
        val share = (1..5).map { likedShareOfSession(0.5, it) }.average()
        println("liked share of picks, 50% of the library liked: $share")
        assertTrue(share < 0.40, "liked songs were $share of the picks")
    }

    @Test
    fun likedSongsStillGetAHelpingHand() {
        val share = (1..5).map { likedShareOfSession(0.08, it) }.average()
        assertTrue(share > 0.12, "liked songs were only $share of the picks, barely above their share of the library")
    }
}
