package com.musicplus.app.data.playback

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/** [PlayerOps] must turn any old list into any reordering/subset of it using only the calls it names. */
class PlayerOpsTest {
    private fun apply(size: Int, ops: List<PlayerOps.Op>): List<Int> {
        val held = (0 until size).toMutableList()
        for (op in ops) when (op) {
            is PlayerOps.Op.Remove -> held.removeAt(op.index)
            is PlayerOps.Op.Move -> held.add(op.to, held.removeAt(op.from))
        }
        return held
    }

    @Test
    fun nothingChangedIsNoCalls() = assertEquals(emptyList(), PlayerOps.plan(4, listOf(0, 1, 2, 3)))

    @Test
    fun aSingleMoveIsOneCall() = assertEquals(listOf<PlayerOps.Op>(PlayerOps.Op.Move(3, 2)), PlayerOps.plan(5, listOf(0, 1, 3, 2, 4)))

    @Test
    fun removalsComeFirstHighestIndexFirst() {
        val ops = PlayerOps.plan(6, listOf(0, 2, 3))
        assertEquals(listOf<PlayerOps.Op>(PlayerOps.Op.Remove(5), PlayerOps.Op.Remove(4), PlayerOps.Op.Remove(1)), ops)
    }

    @Test
    fun anyRemovalAndReorderingComesOutRight() {
        val random = Random(7)
        repeat(300) {
            val size = random.nextInt(1, 12)
            val order = (0 until size).filter { random.nextInt(4) != 0 }.shuffled(random)
            assertEquals(order, apply(size, PlayerOps.plan(size, order)), "size=$size order=$order")
        }
    }
}
