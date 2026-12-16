package com.memoryflow.app.review

import com.memoryflow.app.data.Card
import com.memoryflow.app.data.CardState

/**
 * One slot of an in-app review session.
 *
 * [requeued] marks a card that comes back later in the same session after a wrong answer;
 * [card] is the state of the card when the session was built. The UI refreshes the card from
 * the database before showing it, so hints and the FSRS state are always current.
 */
data class SessionSlot(override val card: Card, val requeued: Boolean = false) : FairQueue.KeyedCard {
    val kind: SessionKind
        get() = when {
            requeued -> SessionKind.REQUEUE
            card.state == CardState.NEW -> SessionKind.NEW
            card.weakCount > 0 -> SessionKind.WEAK
            else -> SessionKind.DUE
        }
}

enum class SessionKind { NEW, DUE, WEAK, REQUEUE }

/**
 * Builds one review session from a pool of cards. Pure Kotlin so the daily caps, the weak-word
 * limits and the re-queue spacing are unit tested on the JVM.
 *
 * Rules (see [FairQueue]):
 *  - Due cards come first, then new cards (capped per deck and globally, so importing 1,000
 *    terms never dumps 1,000 new words into one session).
 *  - Weak words are spread fairly through the session instead of filling its head: at most
 *    [FairQueue.WEAK_CEILING_PERCENT] % of a mixed session is weak, the rest is due and new.
 *  - A card that already failed inside this session may come back later, but only on a
 *    minority of slots (at most 40 %), never right after its own attempt and never back to
 *    back (see [FairQueue.markFailed]).
 *  - Weak-only sessions ignore due dates on purpose: drilling words you do not know is extra
 *    practice and must not wait for the schedule.
 */
object SessionBuilder {

    fun build(
        pool: List<Card>,
        deckNewCaps: Map<Long, Int>,
        newStudiedToday: Map<Long, Int>,
        globalNewStudiedToday: Int,
        globalNewLimit: Int,
        now: Long,
        weakOnly: Boolean,
        maxDue: Int = 100,
        maxWeak: Int = 40
    ): List<Card> = buildSlots(
        pool = pool,
        deckNewCaps = deckNewCaps,
        newStudiedToday = newStudiedToday,
        globalNewStudiedToday = globalNewStudiedToday,
        globalNewLimit = globalNewLimit,
        now = now,
        weakOnly = weakOnly,
        maxDue = maxDue,
        maxWeak = maxWeak
    ).map { it.card }

    fun buildSlots(
        pool: List<Card>,
        deckNewCaps: Map<Long, Int>,
        newStudiedToday: Map<Long, Int>,
        globalNewStudiedToday: Int,
        globalNewLimit: Int,
        now: Long,
        weakOnly: Boolean,
        maxDue: Int = 100,
        maxWeak: Int = 40
    ): List<SessionSlot> {
        val eligible = pool
            .filter { !it.suspended && it.back.isNotBlank() }
            .filter { !FairQueue.isInNoRepeatWindow(it, now) }

        if (weakOnly) {
            return eligible
                .filter { it.weakCount > 0 }
                .sortedWith(
                    compareBy<Card> { if (FairQueue.isCoolingDown(it, now)) 1 else 0 }
                        .thenByDescending { it.weakCount }
                        .thenBy { it.due }
                )
                .take(maxWeak)
                .map { SessionSlot(it) }
        }

        val due = eligible
            .filter { it.state != CardState.NEW && it.due <= now }
            .sortedWith(
                compareBy<Card> { if (FairQueue.isCoolingDown(it, now)) 1 else 0 }
                    .thenBy { it.due }
                    .thenByDescending { it.difficulty }
            )
            .take(maxDue)

        var globalBudget = (globalNewLimit - globalNewStudiedToday).coerceAtLeast(0)
        val newCards = ArrayList<Card>()
        for ((deckId, cap) in deckNewCaps) {
            if (globalBudget <= 0) break
            val alreadyStudied = newStudiedToday[deckId] ?: 0
            val remaining = minOf(cap - alreadyStudied, globalBudget)
            if (remaining <= 0) continue
            val taken = eligible.filter { it.deckId == deckId && it.state == CardState.NEW }.take(remaining)
            newCards.addAll(taken)
            globalBudget -= taken.size
        }

        return interleave(due, newCards)
    }

    /**
     * Spreads weak words through the session and puts regular (due + new) cards first:
     *  - the first slot is a regular due card whenever one exists (new cards alternate after it),
     *  - weak cards never sit next to each other while regular cards are left,
     *  - weak cards may take at most `FairQueue.weakQuota(sessionSize)` slots (at least one
     *    when a weak card is present), so they never starve due or new cards,
     *  - new cards alternate with the non-weak due cards.
     */
    fun interleave(due: List<Card>, newCards: List<Card>): List<SessionSlot> {
        val weak = ArrayList<Card>()
        val regular = ArrayList<Card>()
        for (card in due) {
            if (card.weakCount > 0) weak.add(card) else regular.add(card)
        }
        val regularQueue = ArrayDeque(regular)
        val newQueue = ArrayDeque(newCards)
        val mixedRegular = ArrayList<Card>(regular.size + newCards.size)
        var takeNew = false
        while (regularQueue.isNotEmpty() || newQueue.isNotEmpty()) {
            if (!takeNew && regularQueue.isNotEmpty()) {
                mixedRegular.add(regularQueue.removeFirst())
            } else if (newQueue.isNotEmpty()) {
                mixedRegular.add(newQueue.removeFirst())
            } else {
                mixedRegular.add(regularQueue.removeFirst())
            }
            takeNew = !takeNew
        }

        val weakQueue = ArrayDeque(weak.sortedWith(compareByDescending<Card> { it.weakCount }.thenBy { it.due }))
        val regularCount = mixedRegular.size
        val total = regularCount + weakQueue.size
        if (total == 0) return emptyList()

        // The session keeps every regular card and only `weakCap` weak cards: the rest of the
        // weak queue is dropped, never mixed into the regular slots. `weakCap` is computed
        // against the size of the session it produces, iterated to a fixed point so the weak
        // share can never exceed WEAK_CEILING_PERCENT % of the final session.
        var weakCap = minOf(weakQueue.size, FairQueue.weakQuota(total))
        for (round in 0 until 4) {
            val next = minOf(weakQueue.size, FairQueue.weakQuota(regularCount + weakCap))
            if (next == weakCap) break
            weakCap = next
        }
        if (weakCap == 0) return mixedRegular.map { SessionSlot(it) }

        val sessionSize = regularCount + weakCap
        val slots = ArrayList<SessionSlot>(sessionSize)
        var weakUsed = 0
        var regularUsed = 0
        var lastWasWeak = false
        for (pos in 0 until sessionSize) {
            val regularLeft = regularCount - regularUsed
            val weakLeft = weakCap - weakUsed
            val placeWeak = when {
                weakLeft <= 0 || weakQueue.isEmpty() -> false
                regularLeft == 0 -> true
                pos == 0 -> false
                lastWasWeak -> false
                // Never leave a tail of only weak cards behind: catch up when regular cards run low.
                weakLeft >= regularLeft -> true
                // The session always opens with regular material: the first weak card can only
                // appear once at least 2 regular cards have been served (pos >= 2).
                pos < 2 -> false
                // Progressive pacing: the weak cards used so far must stay below the 40 % share
                // of the slots already placed (counting the slot being decided).
                else -> weakUsed * 100 < (pos + 1) * FairQueue.WEAK_CEILING_PERCENT
            }
            if (placeWeak) {
                slots.add(SessionSlot(weakQueue.removeFirst()))
                weakUsed++
                lastWasWeak = true
            } else {
                slots.add(SessionSlot(mixedRegular[regularUsed]))
                regularUsed++
                lastWasWeak = false
            }
        }
        return slots
    }

    /**
     * After the card at [answeredIndex] was answered, decide which cards may come back later
     * in the same session. A wrong answer ("Again" / "I don't know") re-queues the card for a
     * later slot (never the very next one, see [FairQueue.markFailed]); a right answer retires it.
     * Re-queued cards are appended at the end, so the remaining regular cards are served first.
     */
    fun afterAnswer(
        slots: List<SessionSlot>,
        answeredIndex: Int,
        again: Boolean,
        now: Long
    ): List<SessionSlot> {
        val answered = slots.getOrNull(answeredIndex) ?: return slots
        if (again && !FairQueue.isInNoRepeatWindow(answered.card, now)) {
            return slots + SessionSlot(
                answered.card.copy(weakCount = maxOf(answered.card.weakCount, 1)),
                requeued = true
            )
        }
        return slots
    }
}
