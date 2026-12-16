package com.memoryflow.app.notify

import android.content.Context
import com.memoryflow.app.data.Card
import com.memoryflow.app.data.Deck
import com.memoryflow.app.data.Repository
import com.memoryflow.app.data.ReviewSession
import com.memoryflow.app.fsrs.Grades
import com.memoryflow.app.fsrs.ReviewOutcome
import com.memoryflow.app.review.AnswerEvaluator
import com.memoryflow.app.review.FairQueue

data class SelectedCard(val card: Card, val deck: Deck, val kind: String)

data class Feedback(
    val correct: Boolean,
    val score: Double,
    val rating: Int,
    val expectedAnswer: String,
    val missingPoints: List<String>,
    val intervalDays: Int,
    val explanation: String = "",
    val thirdHintFailure: Boolean = false,
    val practice: Boolean = false
)

/** What today's notifications already consumed, so weak/re-ask cards stay inside their share. */
data class DailyUsage(
    val dayStart: Long,
    val reviewsByDeck: Map<Long, Int>,
    val newByDeck: Map<Long, Int>,
    val newAllDecks: Int,
    val answersToday: Int,
    val weakToday: Int,
    val repeatsToday: Int
)

/**
 * Shared learning logic for the notification flow and the in-app review screen.
 * Both paths call [submit] so a grade always produces exactly one database transition.
 */
class ReviewEngine(private val context: Context) {

    private val repo = Repository.get(context)
    private val settings = repo.settings

    fun settingsStore() = settings

    fun activeDecks(): List<Deck> = repo.decks().filter { SelectionPolicy.isDeckEligible(it) }

    fun usage(active: List<Deck>, now: Long): DailyUsage {
        val dayStart = Repository.startOfDay(now)
        val reviewsByDeck = active.associate { it.id to repo.studiedToday(it.id, dayStart) }
        val newByDeck = active.associate { it.id to repo.newStudiedToday(it.id, dayStart) }
        return DailyUsage(
            dayStart = dayStart,
            reviewsByDeck = reviewsByDeck,
            newByDeck = newByDeck,
            newAllDecks = newByDeck.values.sum(),
            answersToday = repo.answersToday(dayStart),
            weakToday = repo.notificationsToday(dayStart, SelectionPolicy.KIND_WEAK),
            repeatsToday = repo.notificationsToday(dayStart, SelectionPolicy.KIND_REQUEUE)
        )
    }

    /**
     * Picks the next card following the fair priority:
     *  1. due cards that are not weak (they carry the schedule forward),
     *  2. new cards (within per-deck and global caps),
     *  3. weak words (failed before) only while they stay inside [SelectionPolicy.WEAK_BUDGET_SHARE]
     *     of today's question budget and are not cooling down after an "Again",
     *  4. re-asks of cards already asked today, only inside [SelectionPolicy.REPEAT_BUDGET_SHARE].
     *
     * Whatever the priority, the same card is never asked twice inside
     * [FairQueue.NO_REPEAT_WINDOW_MS], never asked back-to-back (unless nothing else is left and
     * its cooldown is over), and never more than [SelectionPolicy.MAX_ASKS_PER_CARD_PER_DAY]
     * times in one day.
     */
    fun pickNext(
        now: Long = System.currentTimeMillis(),
        exclude: Set<Long> = emptySet(),
        lastAnsweredCardId: Long? = null
    ): SelectedCard? {
        if (!settings.learningMode) return null
        val active = activeDecks()
        if (active.isEmpty()) return null

        val dayStart = Repository.startOfDay(now)
        val deckById = active.associateBy { it.id }
        val deckIds = active.map { it.id }
        val u = usage(active, now)
        val maxQ = settings.maxQuestionsPerDay

        val recentCutoff = now - FairQueue.NO_REPEAT_WINDOW_MS
        val blocked = HashSet<Long>()
        blocked.addAll(exclude)
        if (lastAnsweredCardId != null) blocked.add(lastAnsweredCardId)
        blocked.addAll(repo.recentlyNotifiedCardIds(recentCutoff))
        blocked.addAll(repo.recentSessionCardIds(recentCutoff))

        val askCapBlocked = HashSet<Long>()
        fun withinAskCap(card: Card): Boolean = run {
            if (card.id in askCapBlocked) return@run false
            val ok = SelectionPolicy.canAskCardAgainToday(repo.notificationsTodayForCard(card.id, dayStart))
            if (!ok) askCapBlocked.add(card.id)
            ok
        }
        fun deckAllows(card: Card): Boolean {
            val deck = deckById[card.deckId] ?: return false
            return SelectionPolicy.canReviewMore(deck, u.reviewsByDeck[card.deckId] ?: 0)
        }

        // 1) Due cards that are not weak words.
        val due = repo.dueCards(deckIds, now, 120)
            .filter { it.id !in blocked && it.weakCount == 0 && withinAskCap(it) }
            .firstOrNull { deckAllows(it) }
        if (due != null) {
            return SelectedCard(due, deckById.getValue(due.deckId), SelectionPolicy.KIND_SCHEDULED)
        }

        // 2) New cards, respecting per-deck and global caps.
        var newTodayAll = u.newAllDecks
        for (deck in active.sortedBy { it.sortOrder }) {
            if (!SelectionPolicy.canIntroduceNew(deck, u.newByDeck[deck.id] ?: 0, newTodayAll, settings.newPerDayGlobal)) {
                continue
            }
            val candidate = repo.newCards(deck.id, 8).firstOrNull { it.id !in blocked && withinAskCap(it) }
            if (candidate != null) {
                newTodayAll += 1
                return SelectedCard(candidate, deck, SelectionPolicy.KIND_NEW)
            }
        }

        // 3) Weak words (due again, outside their cooldown) while the daily weak share allows it.
        if (SelectionPolicy.canUseWeakSlot(u.weakToday, maxQ)) {
            val weak = repo.dueCards(deckIds, now, 120)
                .filter { it.id !in blocked && it.weakCount > 0 && withinAskCap(it) }
                .filter { !FairQueue.isCoolingDown(it, now) }
                .firstOrNull { deckAllows(it) }
            if (weak != null) {
                val kind = if (repo.notificationsTodayForCard(weak.id, dayStart) > 0) {
                    SelectionPolicy.KIND_REQUEUE
                } else {
                    SelectionPolicy.KIND_WEAK
                }
                return SelectedCard(weak, deckById.getValue(weak.deckId), kind)
            }
        }

        // 4) Re-asks of cards that are already due today (weak words still waiting on their
        //    cooldown or over the weak share). Only inside the repeat share, so a single failed
        //    card can never loop the whole day.
        if (SelectionPolicy.canUseRepeatSlot(u.repeatsToday, maxQ)) {
            val repeat = repo.dueCards(deckIds, now, 120)
                .filter { it.id !in blocked && withinAskCap(it) && deckAllows(it) }
                .firstOrNull { !FairQueue.isCoolingDown(it, now) }
            if (repeat != null) {
                return SelectedCard(repeat, deckById.getValue(repeat.deckId), SelectionPolicy.KIND_REQUEUE)
            }
        }

        // 5) Optional random practice (does not touch the FSRS schedule).
        if (settings.randomEnabled) {
            val random = repo.randomCards(deckIds, 12).firstOrNull {
                it.id !in blocked && it.id !in exclude && (lastAnsweredCardId == null || it.id != lastAnsweredCardId)
            }
            if (random != null) {
                val deck = deckById[random.deckId] ?: return null
                return SelectedCard(random, deck, SelectionPolicy.KIND_RANDOM)
            }
        }
        return null
    }

    /** Grades one attempt. Random practice is logged but never touches the FSRS schedule. */
    fun submit(session: ReviewSession, answer: String, now: Long = System.currentTimeMillis()): Feedback? {
        val card = repo.card(session.cardId) ?: return null
        val practice = session.kind == SelectionPolicy.KIND_RANDOM
        val evaluation = AnswerEvaluator.evaluate(card, answer)
        val rating = if (evaluation.score < 0.40) Grades.AGAIN
        else AnswerEvaluator.gradeFor(evaluation.score, session.hintCount)

        val outcome = repo.grade(card.id, rating, answer, session.hintCount, practice, now) ?: return null
        markAnswered(session, outcome.correct, now)

        return Feedback(
            correct = outcome.correct,
            score = evaluation.score,
            rating = rating,
            expectedAnswer = card.back,
            missingPoints = evaluation.missingPoints,
            intervalDays = outcome.intervalDays,
            explanation = card.explanation,
            practice = practice
        )
    }

    /**
     * "I don't know" was pressed. The card fails (Again) and [Repository.grade] raises its
     * weak counter, so the word returns with higher priority in later sessions.
     */
    fun markDontKnow(session: ReviewSession, now: Long = System.currentTimeMillis()): Feedback? {
        val card = repo.card(session.cardId) ?: return null
        val practice = session.kind == SelectionPolicy.KIND_RANDOM
        val outcome = repo.grade(card.id, Grades.AGAIN, "", session.hintCount, practice, now) ?: return null
        repo.updateSession(session.copy(answered = true, correct = false, answeredAt = now))
        return Feedback(
            correct = false,
            score = 0.0,
            rating = Grades.AGAIN,
            expectedAnswer = card.back,
            missingPoints = AnswerEvaluator.splitPoints(card.back),
            intervalDays = outcome.intervalDays,
            explanation = card.explanation,
            practice = practice
        )
    }

    /** Third hint request is an automatic failure, as required by the learning rules. */
    fun thirdHintFailure(session: ReviewSession, now: Long = System.currentTimeMillis()): Feedback? {
        val card = repo.card(session.cardId) ?: return null
        val practice = session.kind == SelectionPolicy.KIND_RANDOM
        val outcome = repo.grade(card.id, Grades.AGAIN, "", 3, practice, now) ?: return null
        markAnswered(session, false, now, hintCount = 3)
        return Feedback(
            correct = false,
            score = 0.0,
            rating = Grades.AGAIN,
            expectedAnswer = card.back,
            missingPoints = AnswerEvaluator.splitPoints(card.back),
            intervalDays = outcome.intervalDays,
            explanation = card.explanation,
            thirdHintFailure = true,
            practice = practice
        )
    }

    fun hintText(card: Card, usedBefore: Int): String = when (usedBefore + 1) {
        1 -> card.hint1
        2 -> card.hint2
        else -> ""
    }

    private fun markAnswered(session: ReviewSession, correct: Boolean, now: Long, hintCount: Int = session.hintCount) {
        repo.updateSession(
            session.copy(answered = true, correct = correct, answeredAt = now, hintCount = hintCount)
        )
    }

    /** Used by the in-app review screen, which keeps its hints in memory. */
    fun rate(cardId: Long, rating: Int, answer: String, hintCount: Int, now: Long = System.currentTimeMillis()): ReviewOutcome? =
        repo.grade(cardId, rating, answer, hintCount, practice = false, now = now)

    fun cardsForReview(deckId: Long, now: Long = System.currentTimeMillis()): List<Card> {
        val deck = repo.deck(deckId) ?: return emptyList()
        return repo.cards(deckId, includeSuspended = false)
            .sortedWith(compareBy<Card> { it.due }.thenBy { it.state })
            .filter { it.state == 0 || it.due <= now || deck.dailyLimit > 0 }
    }
}
