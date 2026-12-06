package com.portal.assistant

import org.junit.Assert.assertEquals
import org.junit.Test

/** Pure JVM tests for how the PiP anchor enters picture-in-picture. */
class PipEntryTest {

    @Test fun thePublicApiPinningIsEnough() {
        var systemCalled = false
        val outcome = PipEntry.enter(publicApi = { true }, systemCall = {
            systemCalled = true
            true
        })
        assertEquals(PipEntry.Outcome.Pinned, outcome)
        assertEquals(false, systemCalled)
    }

    @Test fun aRefusingPublicApiFallsBackToTheSystemCall() {
        val outcome = PipEntry.enter(publicApi = { false }, systemCall = { true })
        assertEquals(PipEntry.Outcome.PinnedBySystemCall, outcome)
    }

    @Test fun bothRefusingIsNotPinned() {
        assertEquals(PipEntry.Outcome.Refused, PipEntry.enter(publicApi = { false }, systemCall = { false }))
    }

    @Test fun aFailingSystemCallIsNotPinned() {
        val outcome = PipEntry.enter(publicApi = { false }, systemCall = { error("hidden API blocked") })
        assertEquals(PipEntry.Outcome.Refused, outcome)
    }
}
