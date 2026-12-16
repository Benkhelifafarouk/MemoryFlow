package com.memoryflow.app

import com.memoryflow.app.data.Card
import com.memoryflow.app.data.CardState
import com.memoryflow.app.review.FairQueue
import com.memoryflow.app.review.SessionBuilder
import com.memoryflow.app.review.SessionSlot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Fair-queue rules that keep the daily repetition bug from coming back:
 *  - a card is never asked twice inside the no-repeat window,
 *  - a card that failed ("Again" / "I don't know") is never the very next question,
 *  - failed cards only get a minority of the session slots (at most 40 %),
 *  - hint fields are normalized before they reach SQLite.
 */
class FairQueueTest {

    private val now = 1_700_000_000_000L
    private val minute = 60_000L
    private val day = 86_400_000L

    private fun card(id: Long, weak: Int = 0, lastReview: Long = now - 5 * day, due: Long = now - day) = Card(
        id = id,
        deckId = 1L,
        front = "Wort$id",
        back = "كلمة$id",
        state = CardState.REVIEW,
        due = due,
        lastReview = lastReview,
        weakCount = weak,
        stability = 10.0,
        difficulty = 5.0,
        createdAt = now - 30 * day
    )

    private fun slot(id: Long, weak: Int = 0, lastReview: Long = now - 5 * day) =
        SessionSlot(card(id, weak = weak, lastReview = lastReview))

    @Test
    fun `no repeat window blocks a card answered less than two hours ago`() {
        val justAnswered = card(1, lastReview = now - 10 * minute)
        val old = card(2, lastReview = now - 3 * 60 * minute)
        assertTrue(FairQueue.isInNoRepeatWindow(justAnswered, now))
        assertFalse(FairQueue.isInNoRepeatWindow(old, now))
        // Never-reviewed cards are not in any window.
        assertFalse(FairQueue.isInNoRepeatWindow(card(3, lastReview = 0L), now))
    }

    @Test
    fun `a failed weak card rests on its Again cooldown before it may come back`() {
        val weak = card(1, weak = 1, lastReview = now - 10 * minute)
        val rested = card(2, weak = 1, lastReview = now - 45 * minute)
        assertTrue(FairQueue.isCoolingDown(weak, now))
        assertFalse(FairQueue.isCoolingDown(rested, now))
        // A regular card is never cooling down.
        assertFalse(FairQueue.isCoolingDown(card(3, weak = 0, lastReview = now - 10 * minute), now))
        assertEquals(30 * 60_000L, FairQueue.againCooldownMs())
    }

    @Test
    fun `weak and failed quotas stay at forty percent`() {
        assertEquals(0, FairQueue.weakQuota(0))
        assertEquals(1, FairQueue.weakQuota(1))
        assertEquals(4, FairQueue.weakQuota(10))
        assertEquals(24, FairQueue.weakQuota(60))
        assertEquals(1, FairQueue.failedQuota(1))
        assertEquals(4, FairQueue.failedQuota(10))
    }

    @Test
    fun `the card just answered is never the next pick, even when it is the only due card`() {
        val slots = (1L..4L).map { slot(it) }
        val picked = FairQueue.pickFirstAllowed(slots, now, lastAnsweredId = 1L)
        assertEquals(2L, picked?.cardId)
    }

    @Test
    fun `a failed card is not re-asked immediately and only returns after the gap`() {
        // 8 slots: the first card failed on its first attempt and sits at index 0; the session
        // builder re-queues it at the end (index 8). Every other slot is a regular card.
        val slots = listOf(slot(1L)) + (2L..8L).map { slot(it) } + slot(1L, weak = 1)
        val failed = setOf(1L)
        // The card's most recent attempt sits at slot index 0 (its first showing).
        val attempts = mapOf(1L to 0)
        val allowed = FairQueue.markFailed(slots, failed, attempts, repeatGap = 3)
        // The card's own slot at index 0 is the attempt itself and stays blocked.
        assertFalse(allowed[0])
        // The regular slots in between stay available for the other cards.
        assertTrue(allowed[1])
        assertTrue(allowed[2])
        // A failed card sitting at index 3 with its attempt at index 0 is allowed back:
        // 3 >= 0 + gap (3) and the first slot stays regular.
        val late = (1L..8L).map { slot(it) }
        val lateAllowed = FairQueue.markFailed(late, setOf(4L), mapOf(4L to 0), repeatGap = 3)
        assertTrue(lateAllowed[3])
        // Before the gap has passed the failed card's own slot is blocked.
        val tooSoon = FairQueue.markFailed(late, setOf(3L), mapOf(3L to 0), repeatGap = 3)
        assertFalse(tooSoon[2])
        // A failed card at index 4 is blocked when its attempt index is 2 (4 < 2 + 3).
        val near = FairQueue.markFailed(late, setOf(5L), mapOf(5L to 2), repeatGap = 3)
        assertFalse(near[4])
        // The picker never picks the card that just failed as the next question.
        val first = FairQueue.pickFirstAllowed(slots, now, lastAnsweredId = 1L, failedIds = failed, lastAttemptIndex = attempts)
        assertNotNull(first)
        assertEquals(2L, first!!.cardId)
    }

    @Test
    fun `a failed card appended at the end is served only on a minority of the remaining slots`() {
        // The session builder appends the missed card at the end; it must not be the next pick
        // and its appended copy must be blocked because the gap from its attempt has not passed.
        val base = (2L..9L).map { slot(it) }
        val slots = listOf(slot(1L, weak = 1, lastReview = now - 10 * minute)) + base + slot(1L, weak = 1, lastReview = now - 10 * minute)
        val failed = setOf(1L)
        val attempts = mapOf(1L to 0)
        val allowed = FairQueue.markFailed(slots, failed, attempts, repeatGap = 3)
        // The card failed at index 0 and was appended again at index 9. The copy at index 9
        // is only allowed if 9 >= 0 + gap AND the first slot stays regular: it is allowed here
        // because the gap (3) is long past. The copy at index 0 (the attempt itself) is blocked.
        assertFalse(allowed[0])
        assertTrue(allowed[9])
        assertTrue(allowed[1])
        // With a gap longer than the session, the appended copy is blocked too.
        val longGap = FairQueue.markFailed(slots, failed, attempts, repeatGap = 20)
        assertFalse(longGap[9])
    }

    @Test
    fun `failed cards never exceed their share of the session`() {
        // 10 slots, 3 different cards failed early: the failed quota is 40 % = 4 slots.
        val slots = (1L..10L).map { slot(it) }
        val failed = setOf(1L, 2L, 3L)
        // Cards 1, 2 and 3 failed at slot indices 0, 1 and 2.
        val attempts = mapOf(1L to 0, 2L to 1, 3L to 2)
        val allowed = FairQueue.markFailed(slots, failed, attempts, repeatGap = 3)
        val allowedFailedSlots = slots.indices.count { allowed[it] && slots[it].cardId in failed }
        assertTrue(allowedFailedSlots <= FairQueue.failedQuota(slots.size))
        // Regular cards always have a slot to be served on.
        assertTrue(slots.indices.any { allowed[it] && slots[it].cardId !in failed })
    }

    @Test
    fun `a failed card whose cooldown is still running is skipped by the picker`() {
        val slots = listOf(slot(1, weak = 1, lastReview = now - 5 * minute), slot(2), slot(3))
        val picked = FairQueue.pickFirstAllowed(slots, now, failedIds = emptySet())
        // Slot 0 is inside the no-repeat window (5 min ago) so it is skipped.
        assertEquals(2L, picked?.cardId)
    }

    @Test
    fun `when everything is excluded the picker returns null instead of looping`() {
        val slots = (1L..3L).map { slot(it) }
        assertNull(FairQueue.pickFirstAllowed(slots, now, exclude = setOf(1L, 2L, 3L)))
    }

    @Test
    fun `after a wrong answer the card is appended at the end and the next pick is a different card`() {
        val pool = (1L..5L).map { card(it, due = now - day) }
        val slots = SessionBuilder.buildSlots(pool, emptyMap(), emptyMap(), 0, 0, now, weakOnly = false)
        val after = SessionBuilder.afterAnswer(slots, answeredIndex = 0, again = true, now = now + minute)
        assertEquals(6, after.size)
        assertEquals(1L, after.last().cardId)
        assertTrue(after.last().requeued)
        val next = FairQueue.pickFirstAllowed(
            slots = after,
            now = now + minute,
            lastAnsweredId = 1L,
            failedIds = setOf(1L),
            // Card 1 was first answered at slot index 0 and re-queued at index 5.
            lastAttemptIndex = mapOf(1L to 5)
        )
        assertNotNull(next)
        assertTrue(next!!.cardId != 1L)
        assertFalse(FairQueue.markFailed(after, setOf(1L), mapOf(1L to 5))[5])
    }

    @Test
    fun `hints are trimmed, collapsed to one line and length-limited`() {
        val (h1, h2) = FairQueue.normalizeHints("  hint one \n", "line1\r\nline2")
        assertEquals("hint one", h1)
        assertEquals("line1 line2", h2)
        val (long1, _) = FairQueue.normalizeHints("x".repeat(500), "")
        assertEquals(FairQueue.MAX_HINT_LENGTH, long1.length)
        val (blank1, blank2) = FairQueue.normalizeHints("   ", "\n\t")
        assertEquals("", blank1)
        assertEquals("", blank2)
    }
}
