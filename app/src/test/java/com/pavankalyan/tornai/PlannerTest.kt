package com.pavankalyan.tornai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlannerTest {

    @Test fun multiActionSplitsIntoSteps() {
        val actions = Planner.parse("remind me in 10 minutes to stretch and remember that I like morning briefings")
        assertEquals(2, actions.size)
        assertEquals("REMINDER", actions[0].action)
        assertEquals("SAVE_MEMORY", actions[1].action)
    }

    @Test fun messageDraftIsHighRisk() {
        val actions = Planner.parse("prepare a message to my manager saying I will be late")
        assertEquals(1, actions.size)
        assertEquals("SMS_DRAFT", actions[0].action)
        assertEquals(Risk.HIGH, actions[0].risk)
    }

    @Test fun screenClickIsHighRisk() {
        val actions = Planner.parse("click Settings on screen")
        assertEquals("SCREEN_CLICK", actions[0].action)
        assertEquals(Risk.HIGH, actions[0].risk)
    }

    @Test fun openEndedQuestionGoesToAiProvider() {
        val actions = Planner.parse("explain quantum computing simply")
        assertEquals(1, actions.size)
        assertEquals("CHAT", actions[0].action)
    }

    @Test fun timerAndAlarmParse() {
        assertEquals("TIMER", Planner.parse("set a timer for 5 minutes")[0].action)
        assertEquals("300", Planner.parse("set a timer for 5 minutes")[0].payload)
        assertEquals("ALARM", Planner.parse("set an alarm for 7:30")[0].action)
    }

    @Test fun romanizedTeluguDetected() {
        assertEquals("te-roman", Language.detect("Torn, nenu eroju em cheyyali?"))
    }

    @Test fun frenchDetected() {
        assertEquals("fr", Language.detect("Bonjour Torn, ouvre les paramètres"))
    }

    @Test fun credentialLikeMemoriesRefused() {
        assertTrue(Security.credentialLike("my password is hunter2"))
        assertTrue(Security.credentialLike("the OTP is 123456"))
        assertTrue(Security.credentialLike("api key: abc"))
        assertFalse(Security.credentialLike("I like morning briefings"))
    }

    @Test fun pinHashingVerifiesAndRejects() {
        val salt = Security.newSalt()
        val hash = Security.hashPin("2468", salt)
        assertTrue(Security.verifyPin("2468", salt, hash))
        assertFalse(Security.verifyPin("0000", salt, hash))
        assertFalse(hash.contains("2468"))
    }

    @Test fun notificationsIntentParsed() {
        assertEquals("NOTIFICATIONS", Planner.parse("summarize my important notifications")[0].action)
    }
}
