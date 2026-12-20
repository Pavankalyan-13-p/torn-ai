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

    @Test fun openYouTubeAndPlaySongSplitsIntoTwoActions() {
        val actions = Planner.parse("Open YouTube and play a song")
        assertEquals(2, actions.size)
        assertEquals("OPEN", actions[0].action)
        assertEquals("YouTube", actions[0].payload)
        assertEquals("MEDIA", actions[1].action)
        assertEquals("play", actions[1].payload)
    }

    @Test fun playOnYouTubeParsesYouTubeSearch() {
        val actions = Planner.parse("play lo-fi beats on YouTube")
        assertEquals(1, actions.size)
        assertEquals("YOUTUBE_SEARCH", actions[0].action)
        assertEquals("lo-fi beats", actions[0].payload)
    }

    @Test fun memoryQuestionParsesAndAnswersFromSavedMemories() {
        val actions = Planner.parse("what did I ask you to remember about coffee?")
        assertEquals(1, actions.size)
        assertEquals("MEMORY_QUERY", actions[0].action)

        val mems = listOf(
            MemoryItem(1L, "Personal", "My favorite coffee is black americano", 1000L),
            MemoryItem(2L, "Personal", "Meeting at 4 PM", 2000L)
        )
        val hit = MemorySearch.answer(mems, "what is my favorite coffee?")
        assertTrue(hit.contains("black americano"))

        val miss = MemorySearch.answer(mems, "what is my passport number?")
        assertTrue(miss.contains("couldn't find"))

        val empty = MemorySearch.answer(emptyList(), "anything")
        assertTrue(empty.contains("empty"))
    }

    @Test fun localOfflineReplyWorksWithoutApiKey() {
        val mems = listOf(MemoryItem(1L, "Personal", "My favorite color is cyan", 1000L))
        val greeting = ProviderClient.localOfflineReply(mems, emptyList(), "Hello")
        assertTrue(greeting.contains("Torn AI") && greeting.contains("PavanKalyan"))

        val memReply = ProviderClient.localOfflineReply(mems, emptyList(), "What is my favorite color?")
        assertTrue(memReply.contains("cyan"))

        val openEnded = ProviderClient.localOfflineReply(mems, emptyList(), "Explain general relativity")
        assertTrue(openEnded.contains("On-Device LLM"))
    }

    @Test fun calculatorEvaluatesMathAccuratelyOffline() {
        assertEquals("125 * 24 = 3000", Calculator.tryExtractAndEval("125 × 24"))
        assertEquals("50", Calculator.tryExtractAndEval("25% of 200"))
        assertEquals("(45 + 15) / 3 = 20", Calculator.tryExtractAndEval("what is (45 + 15) / 3?"))
        assertEquals(null, Calculator.tryExtractAndEval("10 / 0"))
        assertEquals(null, Calculator.tryExtractAndEval("Who are you?"))
        assertEquals("CALCULATE", Planner.parse("125 × 24")[0].action)
    }

    @Test fun identityAndCreatorAwarenessMultilingual() {
        val en = ProviderClient.localOfflineReply(emptyList(), emptyList(), "Who are you?")
        assertTrue(en.contains("Torn AI") && en.contains("PavanKalyan"))

        val te = ProviderClient.localOfflineReply(emptyList(), emptyList(), "Meeru evaru? Who created you?")
        assertTrue(te.contains("Torn AI") && te.contains("PavanKalyan"))
    }

    @Test fun modelCatalogRecommendsBasedOnDeviceSpecs() {
        val highEnd = DeviceCapabilities(true, listOf("arm64-v8a"), 8.0, 4096, 5000, 80, false, true)
        assertEquals("qwen2.5-1.5b", LocalModelCatalog.recommend(highEnd).first?.id)

        val midRange = DeviceCapabilities(true, listOf("arm64-v8a"), 4.0, 2048, 1200, 60, false, true)
        assertEquals("qwen2.5-0.5b", LocalModelCatalog.recommend(midRange).first?.id)

        val entry = DeviceCapabilities(true, listOf("arm64-v8a"), 3.0, 1024, 500, 50, false, true)
        assertEquals("smollm-135m", LocalModelCatalog.recommend(entry).first?.id)

        val x86 = DeviceCapabilities(false, listOf("x86_64"), 8.0, 4096, 5000, 80, false, true)
        assertEquals(null, LocalModelCatalog.recommend(x86).first)
    }
}
