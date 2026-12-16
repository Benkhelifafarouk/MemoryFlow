package com.memoryflow.app

import com.memoryflow.app.data.Deck
import com.memoryflow.app.notify.SelectionPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SelectionPolicyTest {

    private val deck = Deck(id = 1, name = "German A2", isActive = true, dailyLimit = 5, newPerDay = 10)
    private val now = 1_700_000_000_000L

    private fun post(
        learningMode: Boolean = true,
        notificationsEnabled: Boolean = true,
        quietNow: Boolean = false,
        inWindow: Boolean = true,
        notificationsToday: Int = 0,
        dailyLimit: Int = 10,
        answersToday: Int = 0,
        maxQuestions: Int = 30,
        lastNotifiedAt: Long = 0L,
        activeDecks: Int = 1,
        at: Long = now
    ) = SelectionPolicy.shouldPost(
        lastNotificationAt = lastNotifiedAt,
        now = at,
        notificationsToday = notificationsToday,
        dailyNotificationLimit = dailyLimit,
        answersToday = answersToday,
        maxQuestionsPerDay = maxQuestions,
        frequency = 1,
        quietNow = quietNow,
        inWindow = inWindow,
        notificationsEnabled = notificationsEnabled,
        learningMode = learningMode,
        activeDeckCount = activeDecks
    )

    @Test
    fun `a deck is eligible only when active, not archived and notifications on`() {
        assertTrue(SelectionPolicy.isDeckEligible(deck))
        assertFalse(SelectionPolicy.isDeckEligible(deck.copy(isActive = false)))
        assertFalse(SelectionPolicy.isDeckEligible(deck.copy(archived = true)))
        assertFalse(SelectionPolicy.isDeckEligible(deck.copy(notificationsEnabled = false)))
    }

    @Test
    fun `daily limit is exclusive`() {
        assertTrue(SelectionPolicy.canReviewMore(deck, 4))
        assertFalse(SelectionPolicy.canReviewMore(deck, 5))
        assertFalse(SelectionPolicy.canReviewMore(deck, 9))
    }

    @Test
    fun `new cards respect the deck cap and the global cap`() {
        assertTrue(SelectionPolicy.canIntroduceNew(deck, newToday = 9, newTodayAllDecks = 0, globalCap = 10))
        assertFalse(SelectionPolicy.canIntroduceNew(deck, newToday = 10, newTodayAllDecks = 0, globalCap = 10))
        assertFalse(SelectionPolicy.canIntroduceNew(deck, newToday = 0, newTodayAllDecks = 10, globalCap = 10))
    }

    @Test
    fun `quiet hours crossing midnight work`() {
        assertTrue(SelectionPolicy.withinWindow(23, 22, 7))
        assertTrue(SelectionPolicy.withinWindow(2, 22, 7))
        assertFalse(SelectionPolicy.withinWindow(12, 22, 7))
        assertFalse(SelectionPolicy.withinWindow(22, 8, 22))
        assertTrue(SelectionPolicy.withinWindow(8, 8, 22))
        assertTrue(SelectionPolicy.withinWindow(21, 8, 22))
    }

    @Test
    fun `nothing is posted while learning mode is off`() {
        assertFalse(post(learningMode = false))
        assertFalse(post(notificationsEnabled = false))
        assertFalse(post(activeDecks = 0))
    }

    @Test
    fun `quiet hours and the allowed window block notifications`() {
        assertFalse(post(quietNow = true))
        assertFalse(post(inWindow = false))
    }

    @Test
    fun `daily notification and question caps block notifications`() {
        assertFalse(post(notificationsToday = 10, dailyLimit = 10))
        assertFalse(post(answersToday = 30, maxQuestions = 30))
        assertTrue(post(notificationsToday = 9, dailyLimit = 10, answersToday = 29, maxQuestions = 30))
    }

    @Test
    fun `a minimum gap is enforced between notifications`() {
        val justNow = now - 60_000L
        assertFalse(post(lastNotifiedAt = justNow))
        assertTrue(post(lastNotifiedAt = now - 31 * 60_000L))
    }

    @Test
    fun `weak words get at most forty percent of the daily question budget`() {
        assertEquals(12, SelectionPolicy.weakBudget(30))
        assertEquals(0, SelectionPolicy.weakBudget(0))
        assertTrue(SelectionPolicy.canUseWeakSlot(11, 30))
        assertFalse(SelectionPolicy.canUseWeakSlot(12, 30))
        assertFalse(SelectionPolicy.canUseWeakSlot(13, 30))
    }

    @Test
    fun `re-asks of cards already asked today get at most forty percent of the budget`() {
        assertEquals(12, SelectionPolicy.repeatBudget(30))
        assertTrue(SelectionPolicy.canUseRepeatSlot(11, 30))
        assertFalse(SelectionPolicy.canUseRepeatSlot(12, 30))
    }

    @Test
    fun `a card may be asked at most twice per local day`() {
        assertTrue(SelectionPolicy.canAskCardAgainToday(0))
        assertTrue(SelectionPolicy.canAskCardAgainToday(1))
        assertFalse(SelectionPolicy.canAskCardAgainToday(2))
        assertFalse(SelectionPolicy.canAskCardAgainToday(5))
        assertEquals(2, SelectionPolicy.MAX_ASKS_PER_CARD_PER_DAY)
    }

    @Test
    fun `a weak card that keeps failing cannot take every slot`() {
        // 30 questions/day. Simulate one stubborn card being picked whenever it is allowed:
        // it may only be asked twice per day, and the weak / re-ask pools each stop at 40 %.
        var weakUsed = 0
        var repeatUsed = 0
        var asksOfSameCard = 0
        var questions = 0
        while (questions < 30) {
            if (!SelectionPolicy.canAskCardAgainToday(asksOfSameCard)) break
            val usedWeak = SelectionPolicy.canUseWeakSlot(weakUsed, 30)
            val usedRepeat = SelectionPolicy.canUseRepeatSlot(repeatUsed, 30)
            if (!usedWeak && !usedRepeat) break
            if (usedWeak) weakUsed++
            if (usedRepeat) repeatUsed++
            asksOfSameCard++
            questions++
        }
        assertEquals(SelectionPolicy.MAX_ASKS_PER_CARD_PER_DAY, asksOfSameCard)
        assertTrue(asksOfSameCard < 30)
        assertTrue(weakUsed <= SelectionPolicy.weakBudget(30))
        assertTrue(repeatUsed <= SelectionPolicy.repeatBudget(30))
        // Even with the budgets fully open, the same card is never asked a third time today.
        assertFalse(SelectionPolicy.canAskCardAgainToday(asksOfSameCard))
    }

    @Test
    fun `weak and re-ask kinds are distinct so their budgets can be counted separately`() {
        assertEquals("WEAK", SelectionPolicy.KIND_WEAK)
        assertEquals("REQUEUE", SelectionPolicy.KIND_REQUEUE)
        assertTrue(SelectionPolicy.KIND_WEAK != SelectionPolicy.KIND_REQUEUE)
    }
}
