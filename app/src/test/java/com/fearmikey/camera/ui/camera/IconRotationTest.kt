package com.fearmikey.camera.ui.camera

import org.junit.Assert.assertEquals
import org.junit.Test

class IconRotationTest {
    @Test
    fun turnsTheShortWay() {
        assertEquals(90f, IconRotation.next(0f, 90), 0f)
        // Portrait to the other landscape: back a quarter turn, not three quarters forward.
        assertEquals(-90f, IconRotation.next(0f, 270), 0f)
        assertEquals(0f, IconRotation.next(-90f, 0), 0f)
    }

    @Test
    fun keepsGoingPastAFullTurn() {
        // 270 (-90) -> 180: on from -90 to -180 instead of jumping to +180.
        assertEquals(-180f, IconRotation.next(-90f, 180), 0f)
        assertEquals(-270f, IconRotation.next(-180f, 90), 0f)
        assertEquals(360f, IconRotation.next(270f, 0), 0f)
    }

    @Test
    fun sameOrientationStaysPut() {
        assertEquals(-270f, IconRotation.next(-270f, 90), 0f)
        assertEquals(0f, IconRotation.next(0f, 0), 0f)
    }

    @Test
    fun upsideDownTurnsAHalf() {
        assertEquals(180f, IconRotation.next(0f, 180), 0f)
        assertEquals(180f, IconRotation.next(90f, 180), 0f)
    }
}
