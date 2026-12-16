package com.memoryflow.app

import com.memoryflow.app.data.Card
import com.memoryflow.app.data.CardState
import com.memoryflow.app.review.FairQueue
import com.memoryflow.app.review.SessionBuilder
import com.memoryflow.app.review.SessionKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionBuilderTest {

    private val now = 1_700_000_000_000L
    private val day = 86_400_000L

    private fun newCard(id: Long, deckId: Long = 1L) = Card(
        id = id,
        deckId = deckId,
        front = "Wort$id",
        back = "كلمة$id",
        state = CardState.NEW,
        due = now,
        createdAt = now
    )

    private fun dueCard(id: Long, weak: Int = 0, deckId: Long = 1L) = newCard(id, deckId).copy(
        state = CardState.REVIEW,
        due = now - day,
        stability = 10.0,
        difficulty = 5.0,
        lastReview = now - 5 * day,
        weakCount = weak
    )

    @Test
    fun `new cards are capped per deck`() {
        val pool = (1..60).map { newCard(it.toLong()) }
        val session = SessionBuilder.build(
            pool = pool,
            deckNewCaps = mapOf(1L to 20),
            newStudiedToday = emptyMap(),
            globalNewStudiedToday = 0,
            globalNewLimit = 100,
            now = now,
            weakOnly = false
        )
        assertEquals(20, session.size)
        assertTrue(session.all { it.state == CardState.NEW })
    }

    @Test
    fun `the global new-card cap wins over the deck cap`() {
        val pool = (1..60).map { newCard(it.toLong()) }
        val session = SessionBuilder.build(
            pool = pool,
            deckNewCaps = mapOf(1L to 50),
            newStudiedToday = emptyMap(),
            globalNewStudiedToday = 0,
            globalNewLimit = 5,
            now = now,
            weakOnly = false
        )
        assertEquals(5, session.size)
    }

    @Test
    fun `cards already studied today reduce the remaining budget`() {
        val pool = (1..60).map { newCard(it.toLong()) }
        val session = SessionBuilder.build(
            pool = pool,
            deckNewCaps = mapOf(1L to 20),
            newStudiedToday = mapOf(1L to 15),
            globalNewStudiedToday = 15,
            globalNewLimit = 20,
            now = now,
            weakOnly = false
        )
        assertEquals(5, session.size)
    }

    @Test
    fun `no new cards are added when the daily budget is exhausted`() {
        val pool = (1..10).map { newCard(it.toLong()) }
        val session = SessionBuilder.build(
            pool = pool,
            deckNewCaps = mapOf(1L to 20),
            newStudiedToday = mapOf(1L to 20),
            globalNewStudiedToday = 20,
            globalNewLimit = 20,
            now = now,
            weakOnly = false
        )
        assertEquals(0, session.size)
    }

    @Test
    fun `due cards come first and weak words are spread, not placed at the head`() {
        val pool = (1..5).map { dueCard(it.toLong()) } + (6..8).map { dueCard(it.toLong(), weak = 3) }
        val session = SessionBuilder.build(
            pool = pool,
            deckNewCaps = emptyMap(),
            newStudiedToday = emptyMap(),
            globalNewStudiedToday = 0,
            globalNewLimit = 0,
            now = now,
            weakOnly = false
        )
        assertEquals(8, session.size)
        // The session opens with a regular (non-weak) card; the 3 weak words are spread out
        // and capped at 40 % of the session (3 of 8), so they never starve due cards.
        assertEquals(0, session.first().weakCount)
        val weakSlots = session.mapIndexedNotNull { i, c -> if (c.weakCount > 0) i else null }
        assertEquals(3, weakSlots.size)
        assertTrue(weakSlots.zipWithNext().all { (a, b) -> b - a >= 2 })
        assertTrue(session.count { it.weakCount > 0 } <= FairQueue.weakQuota(session.size))
    }

    @Test
    fun `weak words never exceed their 40 percent ceiling in a mixed session`() {
        val pool = (1..20).map { dueCard(it.toLong()) } + (21..60).map { dueCard(it.toLong(), weak = 2) }
        val session = SessionBuilder.build(
            pool = pool,
            deckNewCaps = emptyMap(),
            newStudiedToday = emptyMap(),
            globalNewStudiedToday = 0,
            globalNewLimit = 0,
            now = now,
            weakOnly = false
        )
        // 20 regular + 40 weak due cards are eligible. The weak share is capped at 40 % of
        // the session it produces, iterated to a fixed point (40 % of 44 = 18 -> 40 % of 38 =
        // 15 -> 40 % of 35 = 14 -> 40 % of 34 = 14), so the session holds 20 regular + 14 weak.
        val expectedWeak = 14
        assertEquals(20 + expectedWeak, session.size)
        val weak = session.count { it.weakCount > 0 }
        assertEquals(expectedWeak, weak)
        // The weak share never exceeds the ceiling of the final session (40 % of 34 = 13.6 -> 14).
        assertTrue(weak <= FairQueue.weakQuota(session.size))
        assertTrue(weak * 100 <= session.size * FairQueue.WEAK_CEILING_PERCENT + 100)
        // All 20 regular due cards are still present and are spread through the session.
        assertEquals(20, session.count { it.weakCount == 0 })
        assertEquals(0, session.first().weakCount)
        assertTrue(session.take(20).any { it.weakCount == 0 })
        assertTrue(session.zipWithNext().none { (a, b) -> a.weakCount > 0 && b.weakCount > 0 })
    }

    @Test
    fun `new cards are interleaved with regular due cards instead of being pushed behind weak ones`() {
        val due = (1..4).map { dueCard(it.toLong()) }
        val weak = (10..13).map { dueCard(it.toLong(), weak = 4) }
        val fresh = (20..23).map { newCard(it.toLong()) }
        val slots = SessionBuilder.buildSlots(
            pool = due + weak + fresh,
            deckNewCaps = mapOf(1L to 4),
            newStudiedToday = emptyMap(),
            globalNewStudiedToday = 0,
            globalNewLimit = 4,
            now = now,
            weakOnly = false
        )
        assertEquals(12, slots.size)
        // The session opens with regular due + new cards (due, new), then the weak cards are
        // spread one at a time between the remaining regular cards (never two weak in a row).
        assertEquals(SessionKind.DUE, slots[0].kind)
        assertEquals(SessionKind.NEW, slots[1].kind)
        assertEquals(SessionKind.WEAK, slots[2].kind)
        assertEquals(SessionKind.DUE, slots[3].kind)
        assertEquals(SessionKind.WEAK, slots[4].kind)
        assertEquals(SessionKind.NEW, slots[5].kind)
        assertEquals(SessionKind.WEAK, slots[6].kind)
        assertEquals(SessionKind.DUE, slots[7].kind)
        assertEquals(SessionKind.WEAK, slots[8].kind)
        assertEquals(SessionKind.NEW, slots[9].kind)
        assertEquals(SessionKind.DUE, slots[10].kind)
        assertEquals(SessionKind.NEW, slots[11].kind)
        assertTrue(slots.take(2).none { it.kind == SessionKind.WEAK })
        // Every weak card that fits under the 40 % ceiling (weakQuota(12) = 5) is kept, and the
        // weak cards stay below the ceiling of the final session.
        val weakCount = slots.count { it.kind == SessionKind.WEAK }
        assertEquals(minOf(4, FairQueue.weakQuota(slots.size)), weakCount)
        assertEquals(4, weakCount)
        assertTrue(weakCount <= FairQueue.weakQuota(slots.size))
        assertTrue(slots.count { it.kind == SessionKind.NEW } == 4)
        assertTrue(slots.count { it.kind == SessionKind.DUE } == 4)
        // Weak cards never sit next to each other.
        assertTrue(slots.zipWithNext().none { (a, b) -> a.kind == SessionKind.WEAK && b.kind == SessionKind.WEAK })
        // The session opens with regular cards before the first weak card.
        val firstWeak = slots.indexOfFirst { it.kind == SessionKind.WEAK }
        assertEquals(2, firstWeak)
    }

    @Test
    fun `a card that failed inside the session is re-queued at the end, never as the next slot`() {
        val pool = (1..5).map { dueCard(it.toLong()) }
        val slots = SessionBuilder.buildSlots(pool, emptyMap(), emptyMap(), 0, 0, now, weakOnly = false)
        val after = SessionBuilder.afterAnswer(slots, answeredIndex = 0, again = true, now = now + 60_000)
        assertEquals(6, after.size)
        assertEquals(slots[0].card.id, after.last().card.id)
        assertTrue(after.last().requeued)
        // The very next question is a different card.
        assertTrue(after[1].card.id != slots[0].card.id)
        // A correct answer does not re-queue.
        val afterCorrect = SessionBuilder.afterAnswer(slots, answeredIndex = 0, again = false, now = now + 60_000)
        assertEquals(5, afterCorrect.size)
    }

    @Test
    fun `a card asked within the no-repeat window is skipped by the session builder`() {
        val justAnswered = dueCard(1L).copy(lastReview = now - 5 * 60_000L)
        val older = dueCard(2L).copy(lastReview = now - 5 * 60 * 60_000L)
        val session = SessionBuilder.build(
            pool = listOf(justAnswered, older),
            deckNewCaps = emptyMap(),
            newStudiedToday = emptyMap(),
            globalNewStudiedToday = 0,
            globalNewLimit = 0,
            now = now,
            weakOnly = false
        )
        assertEquals(listOf(2L), session.map { it.id })
    }

    @Test
    fun `weak only sessions ignore due dates`() {
        val weakNotDue = dueCard(1L, weak = 2).copy(due = now + 5 * day)
        val weakDue = dueCard(2L, weak = 1)
        val normal = dueCard(3L)
        val session = SessionBuilder.build(
            pool = listOf(weakNotDue, weakDue, normal),
            deckNewCaps = emptyMap(),
            newStudiedToday = emptyMap(),
            globalNewStudiedToday = 0,
            globalNewLimit = 0,
            now = now,
            weakOnly = true
        )
        assertEquals(2, session.size)
        // Sorted by weak_count descending: the card marked weak twice comes first.
        assertEquals(listOf(1L, 2L), session.map { it.id })
    }

    @Test
    fun `drafts and suspended cards never enter a session`() {
        val draft = newCard(1L).copy(back = "")
        val suspended = newCard(2L).copy(suspended = true)
        val good = newCard(3L)
        val session = SessionBuilder.build(
            pool = listOf(draft, suspended, good),
            deckNewCaps = mapOf(1L to 20),
            newStudiedToday = emptyMap(),
            globalNewStudiedToday = 0,
            globalNewLimit = 20,
            now = now,
            weakOnly = false
        )
        assertEquals(1, session.size)
        assertEquals(3L, session[0].id)
    }

    @Test
    fun `two decks are each capped`() {
        val pool = (1..30).map { newCard(it.toLong(), deckId = 1L) } + (31..60).map { newCard(it.toLong(), deckId = 2L) }
        val session = SessionBuilder.build(
            pool = pool,
            deckNewCaps = mapOf(1L to 10, 2L to 5),
            newStudiedToday = emptyMap(),
            globalNewStudiedToday = 0,
            globalNewLimit = 100,
            now = now,
            weakOnly = false
        )
        assertEquals(15, session.size)
        assertEquals(10, session.count { it.deckId == 1L })
        assertEquals(5, session.count { it.deckId == 2L })
    }

    @Test
    fun `an empty pool yields an empty session`() {
        assertTrue(
            SessionBuilder.build(
                pool = emptyList(),
                deckNewCaps = mapOf(1L to 20),
                newStudiedToday = emptyMap(),
                globalNewStudiedToday = 0,
                globalNewLimit = 20,
                now = now,
                weakOnly = false
            ).isEmpty()
        )
    }
}
