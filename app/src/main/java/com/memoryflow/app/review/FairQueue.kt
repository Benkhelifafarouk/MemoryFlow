package com.memoryflow.app.review

import com.memoryflow.app.data.Card

/**
 * Fair mixing rules shared by the in-app session builder and the notification picker.
 *
 * The rules exist to stop one small group of cards (typically the words the user keeps failing)
 * from taking over every question:
 *  - A card can never be asked twice inside [NO_REPEAT_WINDOW_MS], even when it is due again.
 *  - "Again" / "I don't know" re-queues a card for a later slot, never for the very next question.
 *  - Cards that failed inside the current session are served only on a minority of the slots
 *    (at most [MAX_FAILED_SHARE] of the session, e.g. 40 %).
 *  - Weak words never push due or new cards out of a session: at most [WEAK_CEILING_PERCENT] %
 *    of a mixed session is reserved for weak cards, the rest is due and new material.
 *
 * Pure Kotlin (no Android APIs) so every rule is unit tested on the JVM.
 */
object FairQueue {

    /** Minimum time before the same card may be asked again, whatever its due date says. */
    const val NO_REPEAT_WINDOW_MS = 2 * 60 * 60 * 1000L

    /** Seconds a failed card (Again / "I don't know") rests before it may be re-queued. */
    const val AGAIN_COOLDOWN_SECONDS = 30 * 60

    /** Share of a session that may be cards which already failed inside this session. */
    const val MAX_FAILED_SHARE = 0.40

    /** Upper bound for weak (failed before) cards inside a mixed session. */
    const val WEAK_CEILING_PERCENT = 40

    /** Maximum length of one hint (characters). */
    const val MAX_HINT_LENGTH = 280

    fun againCooldownMs(): Long = AGAIN_COOLDOWN_SECONDS * 1000L

    fun isInNoRepeatWindow(card: Card, now: Long): Boolean =
        card.lastReview > 0L && now >= card.lastReview && now - card.lastReview < NO_REPEAT_WINDOW_MS

    fun isCoolingDown(card: Card, now: Long): Boolean =
        card.weakCount > 0 && card.lastReview > 0L && now >= card.lastReview && now - card.lastReview < againCooldownMs()

    /**
     * Normalizes the two hint fields before they are written to SQLite: surrounding whitespace
     * is removed, inner line breaks collapse to single spaces and every field is cut to
     * [MAX_HINT_LENGTH] characters so a pasted paragraph can never bloat the card row.
     */
    fun normalizeHints(hint1: String, hint2: String): Pair<String, String> =
        cleanHint(hint1) to cleanHint(hint2)

    private fun cleanHint(raw: String): String =
        raw.replace('\r', ' ').replace('\n', ' ').replace(Regex("\\s+"), " ").trim().take(MAX_HINT_LENGTH)

    /** Cap of cards that may be re-asked inside the current session. */
    fun failedQuota(sessionSize: Int): Int =
        if (sessionSize <= 0) 0 else Math.floor(sessionSize * MAX_FAILED_SHARE + 1e-9).toInt().coerceAtLeast(1)

    /** Cap of weak cards inside a mixed session (never zero when a weak card exists). */
    fun weakQuota(sessionSize: Int): Int =
        if (sessionSize <= 0) 0 else ((sessionSize * WEAK_CEILING_PERCENT + 50) / 100).coerceAtLeast(1)

    /**
     * Marks the slots a card that failed inside the current session may re-enter.
     *
     * A failed card is allowed back only on a slot that comes at least [repeatGap] positions
     * after its last attempt (so it can never be the very next question, nor the one after),
     * and never directly after another failed card. Regular (not failed) cards are always
     * allowed, and the first slot of the session stays regular whenever one exists.
     *
     * @param lastAttemptIndex index of each failed card's most recent attempt inside [slots]
     *        (for a card that failed at position 0 this is 0, for one that failed twice it is
     *        the index of the second attempt).
     */
    fun <T : KeyedCard> markFailed(
        slots: List<T>,
        failedIds: Set<Long>,
        lastAttemptIndex: Map<Long, Int>,
        repeatGap: Int = 3
    ): List<Boolean> {
        if (failedIds.isEmpty()) return List(slots.size) { false }
        val n = slots.size
        val gap = repeatGap.coerceAtLeast(2)
        val hasRegular = slots.any { it.cardId !in failedIds }
        val first = if (hasRegular) 1 else 0
        val allowed = BooleanArray(n)
        // The previous slot index that was served as a failed card, or -1 when the previous
        // slot was a regular card (or this is the first slot of the session).
        var previousFailedSlot = -1
        for (i in 0 until n) {
            val cardId = slots[i].cardId
            if (cardId !in failedIds) {
                // Regular cards keep their slot; the first slot is always regular when possible.
                allowed[i] = true
                previousFailedSlot = -1
                continue
            }
            val lastOfCard = lastAttemptIndex[cardId] ?: -1
            val farEnough = i >= lastOfCard + gap
            val notAfterFailed = previousFailedSlot < 0 || i - previousFailedSlot >= 2
            val eligible = i >= first && farEnough && notAfterFailed
            allowed[i] = eligible
            if (eligible) previousFailedSlot = i
        }
        return allowed.toList()
    }

    /**
     * Picks the first slot that may be shown: not excluded, not the card just answered, not
     * inside the no-repeat window, and (when it already failed in this session) only if the
     * failed quota allows it and the slot is one of the marked re-entry slots.
     */
    fun <T : KeyedCard> pickFirstAllowed(
        slots: List<T>,
        now: Long,
        exclude: Set<Long> = emptySet(),
        lastAnsweredId: Long? = null,
        failedIds: Set<Long> = emptySet(),
        lastAttemptIndex: Map<Long, Int> = emptyMap(),
        repeatGap: Int = 3
    ): T? {
        val allowed = markFailed(slots, failedIds, lastAttemptIndex, repeatGap)
        val quota = failedQuota(slots.size)
        var failedUsed = 0
        for (i in slots.indices) {
            val card = slots[i].card
            if (card.id in exclude) continue
            if (lastAnsweredId != null && card.id == lastAnsweredId) continue
            if (isInNoRepeatWindow(card, now)) continue
            if (card.id in failedIds) {
                if (failedUsed >= quota) continue
                if (!allowed[i]) continue
            }
            if (card.id in failedIds) failedUsed++
            return slots[i]
        }
        return null
    }

    interface KeyedCard {
        val card: Card
        val cardId: Long get() = card.id
    }
}
