package jp.nuits.echomuse.service

import org.junit.Assert.*
import org.junit.Test

class TmFriendsTest {
    private val standby = EchoMuseUiState(hasSdkToken = true, isPaired = true, linkConnected = true, tmFriendsSelected = true)

    @Test fun selectedStandbyShowsTmFriendsAndKeepsSelectionAfterCall() {
        assertTrue(standby.showTmFriends)
        CallPhase.values().filter { it != CallPhase.IDLE }.forEach {
            assertFalse(it.name, standby.copy(callPhase = it).showTmFriends)
        }
        assertFalse(standby.copy(setupOverrideStep = 1, hasSdkToken = false, isPaired = false).showTmFriends)
        assertFalse(standby.copy(suspendedVmId = "vm").showTmFriends)
        assertTrue(standby.copy(callPhase = CallPhase.SPEAKING).copy(callPhase = CallPhase.IDLE).showTmFriends)
        assertFalse(standby.copy(tmFriendsSelected = false, callPhase = CallPhase.SPEAKING).copy(callPhase = CallPhase.IDLE).showTmFriends)
    }

    @Test fun defaultIsNotSelectedAndRuntimeSetterUpdatesState() {
        assertFalse(EchoMuseUiState().tmFriendsSelected)
        assertFalse(EchoMuseUiState(hasSdkToken = true, isPaired = true).showTmFriends)
        try {
            EchoMuseRuntime.setTmFriendsSelected(true)
            assertTrue(EchoMuseRuntime.state.value.tmFriendsSelected)
            EchoMuseRuntime.setTmFriendsSelected(false)
            assertFalse(EchoMuseRuntime.state.value.tmFriendsSelected)
        } finally {
            EchoMuseRuntime.setTmFriendsSelected(false)
        }
    }

    @Test fun noticePriorityPinnedThenErrorThenLinkStatusThenEmpty() {
        val base = standby.copy(linkConnected = false, linkStatusText = "link",
            errorSeverity = ErrorSeverity.NETWORK_WARNING, errorMessage = "err")
        assertEquals("pin", base.copy(pinnedNotice = "pin").tmFriendsNotice)
        assertEquals("err", base.tmFriendsNotice)
        assertEquals("link", base.copy(errorSeverity = ErrorSeverity.NONE).tmFriendsNotice)
        assertEquals("", base.copy(linkConnected = true, errorSeverity = ErrorSeverity.NONE).tmFriendsNotice)
    }

    @Test fun blankNoticesAreSkipped() {
        val base = standby.copy(linkConnected = false, linkStatusText = "link",
            errorSeverity = ErrorSeverity.AUTH_REQUIRED, errorMessage = "err")
        assertEquals("err", base.copy(pinnedNotice = "   ").tmFriendsNotice)
        assertEquals("link", base.copy(errorMessage = "  ").tmFriendsNotice)
        assertEquals("link", base.copy(pinnedNotice = " ", errorMessage = "\t").tmFriendsNotice)
        assertEquals("", standby.copy(pinnedNotice = " ", errorMessage = " ").tmFriendsNotice)
    }
}
