package com.musicplus.app.data.playback

import com.musicplus.app.data.curation.Family
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Which style endless play draws from: the person's choice, or one it moved to because they kept skipping. One module for what used to be
 * two flows and a timer spread over three places.
 *
 *  - [chosen]: held to a style from the Endless play menu; null is "any genre". Shown in that menu.
 *  - the skip style: a style endless play moved to after a streak of skips (see SkipSwitch); never shown as a choice, forgotten when the streak ends.
 *  - the switch timer: while a switch is settling a further one waits, and a stuck one expires on its own.
 *
 * Everything is a plain value or flow, so it needs no scope; the caller supplies the monotonic clock.
 */
class EndlessStyle {
    private val choice = MutableStateFlow<Family?>(null)
    private val skipStyle = MutableStateFlow<Family?>(null)
    private var busyUntilMs = 0L

    /** The style the person chose, or null for any. */
    val chosen: StateFlow<Family?> get() = choice

    /** Whether the person held endless play to a style (a skip-style switch is not asked of someone who did). */
    val isHeld: Boolean get() = choice.value != null

    /** The style the next suggestions are of: the person's choice, else the one a streak of skips moved to, else null (any). */
    val drawingFrom: Family? get() = choice.value ?: skipStyle.value

    fun choose(style: Family) { choice.value = style }

    /** Back to any genre: what is playing is not touched. */
    fun clearChoice() { choice.value = null }

    /** A streak of skips ended: the style it moved to is forgotten. */
    fun endStreak() { skipStyle.value = null }

    /** Endless play went off: nothing is held or moved to any more. */
    fun reset() { choice.value = null; skipStyle.value = null }

    /**
     * Starts a switch to [style] if none is settling at [nowMs]: true when it started (the skip style is set and the timer armed for
     * [settleMs]), false when another is still settling. One at a time: a person skipping fast set off four in 24 s on the phone, each
     * rebuilding the queue under the one before.
     */
    fun beginSwitch(style: Family, nowMs: Long, settleMs: Long): Boolean {
        if (nowMs < busyUntilMs) return false
        busyUntilMs = nowMs + settleMs
        skipStyle.value = style
        return true
    }

    /** The switch has settled (or given up): the next one may start. */
    fun endSwitch() { busyUntilMs = 0L }
}
