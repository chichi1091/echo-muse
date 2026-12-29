package jp.nuits.echomuse.service

import jp.nuits.muse.protocol.GadgetStateStore
import jp.nuits.muse.protocol.LinkOutcome
import jp.nuits.muse.protocol.SavedPairing
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class PairingRepairTest {
    @Test fun setupDistinguishesAnOldUnreadableRegistrationFromANewDevice() {
        val dir = Files.createTempDirectory("pairing-ui").toFile()
        val runtime = EchoMuseRuntime
        val store = GadgetStateStore(dir)
        try {
            runtime.attachStoreForTest(store, initialState = EchoMuseUiState())
            runtime.refreshStateFromDisk()
            assertFalse(runtime.state.value.needsPairingRepair)
            val record = SavedPairing("test", "refresh", "device", "", "", "", "", 0, "none", "gadget-123abc")
            dir.resolve("pairing.json").writeText(record.toJson().apply { remove("pairing_id") }.toString())
            runtime.refreshStateFromDisk()
            assertFalse(runtime.state.value.isPaired)
            assertTrue(runtime.state.value.needsPairingRepair)
            store.saveNewPairing(record)
            runtime.refreshStateFromDisk()
            assertTrue(runtime.state.value.isPaired)
            assertFalse(runtime.state.value.needsPairingRepair)
        } finally {
            runtime.attachStoreForTest(null, initialState = EchoMuseUiState())
            dir.deleteRecursively()
        }
    }

    @Test fun remoteUnpairImmediatelyRevokesMatchingOwnerAndUpdatesUi() {
        val dir = Files.createTempDirectory("remote-unpair").toFile()
        val runtime = EchoMuseRuntime
        val store = GadgetStateStore(dir)
        try {
            val record = SavedPairing(
                "access", "refresh", "device", "", "", "", "", 0, "none", "gadget-123abc",
                pairingId = "pair-1",
            )
            store.saveNewPairing(record)
            runtime.attachStoreForTest(store, testStoreDir = dir, initialState = EchoMuseUiState(hasSdkToken = true))
            runtime.refreshStateFromDisk()
            assertTrue(runtime.state.value.isPaired)

            assertFalse(runtime.handleRemoteUnpair("other-owner"))
            assertTrue(runtime.state.value.isPaired)

            assertTrue(runtime.handleRemoteUnpair("pair-1"))
            assertNull(store.loadPairing())
            assertFalse(runtime.state.value.isPaired)
            assertEquals(ErrorSeverity.AUTH_REQUIRED, runtime.state.value.errorSeverity)
            assertEquals(1, runtime.state.value.setupOverrideStep)
        } finally {
            runtime.attachStoreForTest(null, initialState = EchoMuseUiState())
            dir.deleteRecursively()
        }
    }

    @Test fun controlReconnectBackoffEnforcesFifteenSecondFloorOnAuthAndForbidden() {
        val backoff = ControlReconnectBackoff()
        assertEquals(15_000L, backoff.onSessionEnded(LinkOutcome.AUTH_REJECTED, livedMs = 200L))
        assertEquals(15_000L, backoff.onSessionEnded(LinkOutcome.FORBIDDEN, livedMs = 200L))
        assertEquals(15_000L, backoff.onSessionEnded(LinkOutcome.FORBIDDEN, livedMs = 200L))
        assertEquals(16_000L, backoff.onSessionEnded(LinkOutcome.FORBIDDEN, livedMs = 200L))
        // Even if a session lived >= 30s before receiving HTTP 403 on control registration, 15s floor holds.
        assertEquals(15_000L, backoff.onSessionEnded(LinkOutcome.FORBIDDEN, livedMs = 35_000L))
        // A healthy session (>= 30s) closing normally resets the floor and reconnects after 1.5s.
        assertEquals(1_500L, backoff.onSessionEnded(LinkOutcome.CLOSED, livedMs = 35_000L))
        assertEquals(2_000L, backoff.onSessionEnded(LinkOutcome.CLOSED, livedMs = 500L))
    }
}
