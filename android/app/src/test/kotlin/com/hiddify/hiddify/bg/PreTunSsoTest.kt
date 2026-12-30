package com.hiddify.hiddify.bg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PreTunSsoTest {
    @Test fun guardsCannotBeOverriddenByAnOptInOrAProfile() {
        assertTrue(PreTunSso.allowed(true, true, false, false, true))
        assertFalse(PreTunSso.allowed(false, true, false, false, true))
        assertFalse(PreTunSso.allowed(true, false, false, false, true))
        assertFalse(PreTunSso.allowed(true, true, true, false, true))
        assertFalse(PreTunSso.allowed(true, true, false, true, true))
        assertFalse(PreTunSso.allowed(true, true, false, false, false))
    }

    @Test fun stagesDoNotChangeOrdinaryServiceStickiness() {
        assertEquals(StartCommand.NOT_RUNNING, PreTunSso.startMode(staged = true))
        assertEquals(StartCommand.RUNNING, PreTunSso.startMode(staged = false))
    }

    @Test fun awaitingAuthenticationDoesNotOpenTunOrConfirmConnection() {
        assertFalse(PreTunSso.canOpenTun(false, false, true))
        assertFalse(PreTunSso.canOpenTun(true, true, true))
        assertFalse(PreTunSso.canOpenTun(true, false, false))
        assertTrue(PreTunSso.canOpenTun(true, false, true))
        assertFalse(PreTunSso.canCommit(4, 4, tunInstalled = false))
        assertFalse(PreTunSso.canCommit(5, 4, tunInstalled = true))
        assertTrue(PreTunSso.canCommit(4, 4, tunInstalled = true))
    }

    @Test fun browserCancelDoesNotStopOrdinaryOrSupersededConnections() {
        assertTrue(PreTunSso.canCancel(4, 4, alreadyCancelled = false))
        assertFalse(PreTunSso.canCancel(null, 4, alreadyCancelled = false))
        assertFalse(PreTunSso.canCancel(5, 4, alreadyCancelled = false))
        assertFalse(PreTunSso.canCancel(4, 4, alreadyCancelled = true))
    }
}
