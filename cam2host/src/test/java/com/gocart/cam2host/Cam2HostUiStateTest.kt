package com.gocart.cam2host

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class Cam2HostUiStateTest {

    @Test
    fun formatStreamUrl_formatsValidLanIp() {
        assertEquals(
            "http://192.168.43.15:8085/video",
            Cam2HostService.formatStreamUrl("192.168.43.15", 8085),
        )
        assertEquals(
            "http://192.168.43.15:8085/video",
            Cam2HostService.formatStreamUrl("  192.168.43.15  ", 8085),
        )
    }

    @Test
    fun formatStreamUrl_blankOrNullReturnsEmpty() {
        assertEquals("", Cam2HostService.formatStreamUrl(null, 8085))
        assertEquals("", Cam2HostService.formatStreamUrl("   ", 8085))
    }

    @Test
    fun defaultUiState_hasExpectedIdleDefaults() {
        val state = Cam2HostUiState()
        assertFalse(state.running)
        assertFalse(state.facingFront)
        assertFalse(state.hd720p)
        assertEquals(640, state.maxEdge)
        assertEquals(24, state.targetFps)
        assertEquals(0, state.clients)
        assertEquals(0.0, state.fps, 1e-6)
        assertEquals("IDLE", state.statusText)
        assertEquals("", state.url)
        assertEquals(640, Cam2HostService.maxEdgeForResolution(false))
        assertEquals(1280, Cam2HostService.maxEdgeForResolution(true))
    }

    @Test
    fun normalizeTargetFps_acceptsAllowedValuesAndDefaultsOtherwise() {
        assertEquals(12, Cam2HostService.normalizeTargetFps(12))
        assertEquals(20, Cam2HostService.normalizeTargetFps(20))
        assertEquals(24, Cam2HostService.normalizeTargetFps(24))
        assertEquals(30, Cam2HostService.normalizeTargetFps(30))
        assertEquals(24, Cam2HostService.normalizeTargetFps(99))
    }
}
