package com.memoryflow.app.notify

import com.memoryflow.app.data.Deck

/**
 * Pure decision logic for "should a question be posted right now?".
 * Kept free of Android APIs so every branch is unit tested on the JVM.
 */
object SelectionPolicy {

    const val KIND_SCHEDULED = "SCHEDULED"
    const val KIND_NEW = "NEW"
    const val KIND_RANDOM = "RANDOM"

    /** A weak word (failed before) that is due again. */
    const val KIND_WEAK = "WEAK"

    /** A card that was already asked today and comes back after a wrong answer (re-ask). */
    const val KIND_REQUEUE = "REQUEUE"

    fun isDeckEligible(deck: Deck): Boolean =
        deck.isActive && deck.notificationsEnabled && !deck.archived

    fun canReviewMore(deck: Deck, reviewedToday: Int): Boolean = reviewedToday < deck.dailyLimit

    fun canIntroduceNew(deck: Deck, newToday: Int, newTodayAllDecks: Int, globalCap: Int): Boolean =
        newToday < deck.newPerDay && newTodayAllDecks < globalCap

    fun withinWindow(hour: Int, start: Int, end: Int): Boolean {
        if (start == end) return false
        return if (start < end) hour in start until end else hour >= start || hour < end
    }

    fun minGapMinutes(frequency: Int): Int = when (frequency) {
        0 -> 60
        2 -> 15
        else -> 30
    }

    /** Share of the daily question budget that may be cards which already failed before. */
    const val WEAK_BUDGET_SHARE = 0.40

    /** Share of the daily question budget that may be re-asks of a card already asked today. */
    const val REPEAT_BUDGET_SHARE = 0.40

    /** A card is never asked more often than this inside one local day. */
    const val MAX_ASKS_PER_CARD_PER_DAY = 2

    /** How many of today's questions may be weak words (failed before). */
    fun weakBudget(maxQuestionsPerDay: Int): Int = (maxQuestionsPerDay * WEAK_BUDGET_SHARE + 1e-9).toInt()

    /** How many of today's questions may be re-asks of cards already asked today. */
    fun repeatBudget(maxQuestionsPerDay: Int): Int = (maxQuestionsPerDay * REPEAT_BUDGET_SHARE + 1e-9).toInt()

    /** True while the weak words have not used up their share of today's question budget. */
    fun canUseWeakSlot(weakToday: Int, maxQuestionsPerDay: Int): Boolean = weakToday < weakBudget(maxQuestionsPerDay)

    /** True while the re-asks have not used up their share of today's question budget. */
    fun canUseRepeatSlot(repeatsToday: Int, maxQuestionsPerDay: Int): Boolean = repeatsToday < repeatBudget(maxQuestionsPerDay)

    /** True when a card has been asked fewer than [MAX_ASKS_PER_CARD_PER_DAY] times today. */
    fun canAskCardAgainToday(timesAskedToday: Int): Boolean = timesAskedToday < MAX_ASKS_PER_CARD_PER_DAY

    /**
     * All gates in one place. Any false stops a notification, which is what protects the user
     * from notification spam and from posting outside the allowed hours.
     */
    fun shouldPost(
        lastNotificationAt: Long,
        now: Long,
        notificationsToday: Int,
        dailyNotificationLimit: Int,
        answersToday: Int,
        maxQuestionsPerDay: Int,
        frequency: Int,
        quietNow: Boolean,
        inWindow: Boolean,
        notificationsEnabled: Boolean,
        learningMode: Boolean,
        activeDeckCount: Int
    ): Boolean {
        if (!learningMode || !notificationsEnabled) return false
        if (activeDeckCount == 0) return false
        if (quietNow || !inWindow) return false
        if (notificationsToday >= dailyNotificationLimit) return false
        if (answersToday >= maxQuestionsPerDay) return false
        val gapMs = minGapMinutes(frequency) * 60_000L
        if (lastNotificationAt > 0 && now - lastNotificationAt < gapMs) return false
        return true
    }

    /** Cards that are due but belong to a deck that already hit its own daily limit are skipped. */
    fun filterDueByDeckLimit(
        dueCards: List<com.memoryflow.app.data.Card>,
        decks: Map<Long, Deck>,
        reviewedToday: Map<Long, Int>
    ): List<com.memoryflow.app.data.Card> = dueCards.filter { card ->
        val deck = decks[card.deckId] ?: return@filter false
        isDeckEligible(deck) && canReviewMore(deck, reviewedToday[card.deckId] ?: 0)
    }
}
