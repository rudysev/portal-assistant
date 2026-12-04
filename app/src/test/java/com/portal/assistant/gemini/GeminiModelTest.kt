package com.portal.assistant.gemini

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pins the Model catalog: what Settings offers and its labels, each Model's name, and which offer Google Search. */
class GeminiModelTest {

    @Test fun catalogOffersGemini25AsTheDefaultAndGemini4() {
        assertEquals(
            listOf("gemini-2.5-flash-native-audio-latest", "gemini-4-live"),
            GeminiModel.AVAILABLE.map { it.id },
        )
        assertEquals("gemini-2.5-flash-native-audio-latest", GeminiModel.DEFAULT.id)
    }

    @Test fun eachModelIsShownByItsName() {
        assertEquals(listOf("Gemini 2.5", "Gemini 4"), GeminiModel.AVAILABLE.map { it.name })
    }

    @Test fun settingsListsEachModelByItsNameWithNoAlphaMark() {
        assertEquals(listOf("Gemini 2.5", "Gemini 4"), GeminiModel.AVAILABLE.map { it.settingsLabel })
    }

    @Test fun anAlphaModelIsMarkedInSettings() {
        val alpha = GeminiModel.Model("x", "Gemini X", googleSearch = false, alpha = true)
        assertEquals("Gemini X (Alpha)", alpha.settingsLabel)
    }

    @Test fun onlyGemini25OffersGoogleSearch() {
        assertTrue(GeminiModel.of("gemini-2.5-flash-native-audio-latest").googleSearch)
        assertFalse(GeminiModel.of("gemini-4-live").googleSearch)
    }

    @Test fun anIdNoLongerOfferedIsNotFoundAndFallsBackToGemini25() {
        assertNull(GeminiModel.find("gemini-1.0-retired"))
        assertEquals(GeminiModel.DEFAULT, GeminiModel.of("gemini-1.0-retired"))
    }
}
