package com.musicplus.app.data.playback

/**
 * How to make the player's list match an edited queue with the calls that leave the playing song alone: `removeMediaItem` and
 * `moveMediaItem` (SDK 0.4.x). Before them the only way to change the player's queue was `setMediaQueue`, which rebuilds the whole
 * timeline and restarts the song that is playing: a quarter to half a second of silence for moving an unrelated song (issue #23).
 */
object PlayerOps {
    sealed interface Op {
        data class Remove(val index: Int) : Op
        data class Move(val from: Int, val to: Int) : Op
    }

    /**
     * The calls, in order, that turn a list of [oldSize] items into [order] (`order[i]` is the old index of the item that ends at `i`;
     * an old index missing from it is removed). Removals come first, highest index first so every index named is still the item meant;
     * then each place from the front takes the item that belongs there, which only ever moves an item forward. The playing song is
     * not special: it is moved only if the order asks for it (a shuffle puts it first), and a move does not interrupt it either.
     */
    fun plan(oldSize: Int, order: List<Int>): List<Op> {
        val ops = mutableListOf<Op>()
        val kept = order.toSet()
        val held = (0 until oldSize).toMutableList()
        for (index in oldSize - 1 downTo 0) {
            if (index !in kept) {
                ops += Op.Remove(index)
                held.removeAt(index)
            }
        }
        for (place in order.indices) {
            val from = held.indexOf(order[place])
            if (from != place) {
                ops += Op.Move(from, place)
                held.add(place, held.removeAt(from))
            }
        }
        return ops
    }
}
