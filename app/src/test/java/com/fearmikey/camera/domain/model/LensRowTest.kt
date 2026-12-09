package com.fearmikey.camera.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LensRowTest {

    private fun lens(
        id: String,
        eq: Float?,
        mp: Float = 12f,
        listed: Boolean = true,
        backwardCompatible: Boolean = true,
        logical: Boolean = false,
        physical: Set<String> = emptySet(),
        fixedFocus: Boolean = false,
    ) = LensRow.LensInfo(id, listed, backwardCompatible, logical, physical, eq, mp, fixedFocus)

    @Test
    fun pixelStyleLogicalCameraOffersNothingExtra() {
        // Everything sits behind the default logical camera "0", only it is listed.
        val main = lens("0", 24f, logical = true, physical = setOf("2", "3", "4"))
        val physical = listOf(lens("2", 24f, listed = false), lens("3", 13f, listed = false), lens("4", 113f, listed = false))
        assertTrue(LensRow.extraLenses(main, emptyList(), physical, mainMinZoom = 0.5f).isEmpty())
    }

    @Test
    fun listedLensesTheDefaultCameraReachesByZoomGetNoButton() {
        // Samsung style: the ultra wide and telephoto are listed but also physical lenses of "0".
        val main = lens("0", 24f, logical = true, physical = setOf("2", "3"))
        val uw = lens("2", 13f)
        val tele = lens("3", 72f)
        val extras = LensRow.extraLenses(main, listOf(uw, tele), listOf(uw, tele), mainMinZoom = 0.55f)
        assertTrue(extras.isEmpty())
    }

    @Test
    fun separateUltraWideIsOfferedAndTheMacroIsNot() {
        // Redmi Note 13 Pro style: "0" can't zoom out; ultra wide "2" and a 2 MP macro are listed.
        val main = lens("0", 24f, mp = 50f)
        val uw = lens("2", 16f, mp = 8f)
        val macro = lens("3", 24f * 1.4f, mp = 2f, fixedFocus = true)
        val extras = LensRow.extraLenses(main, listOf(uw, macro), emptyList(), mainMinZoom = 1f)
        assertEquals(listOf("2"), extras.map { it.id })
        assertEquals(16f / 24f, extras[0].zoom, 0.001f)
    }

    @Test
    fun physicalLensBeyondTheZoomRangeIsOfferedWhenListed() {
        // The ultra wide is a physical lens of "0", but "0"'s zoom stops at 1x.
        val main = lens("0", 24f, logical = true, physical = setOf("2", "3"))
        val uw = lens("2", 14f)
        val tele = lens("3", 60f)
        val extras = LensRow.extraLenses(main, listOf(uw, tele), listOf(uw, tele), mainMinZoom = 1f)
        assertEquals(listOf("2"), extras.map { it.id })
    }

    @Test
    fun listedTwinOfAReachablePhysicalLensIsSkipped() {
        // A telephoto listed under its own id that has the same view as "0"'s physical one.
        val main = lens("0", 24f, logical = true, physical = setOf("5"))
        val physicalTele = lens("5", 70f, listed = false)
        val listedTele = lens("4", 71f)
        assertTrue(LensRow.extraLenses(main, listOf(listedTele), listOf(physicalTele), 0.6f).isEmpty())
    }

    @Test
    fun onlyOpenableOrdinaryCamerasQualify() {
        val main = lens("0", 24f)
        val candidates = listOf(
            lens("2", 14f, listed = false), // hidden from cameraIdList: CameraX can't open it
            lens("3", 14f, backwardCompatible = false), // depth / mono helper
            lens("4", 14f, logical = true), // another logical camera
            lens("5", null), // no focal length or sensor size
            lens("6", 24.5f), // same view as the main lens
            lens("0", 24f), // the main lens itself
        )
        assertTrue(LensRow.extraLenses(main, candidates, emptyList(), 1f).isEmpty())
    }

    @Test
    fun lensesWithTheSameViewAreOfferedOnceSorted() {
        val main = lens("0", 24f)
        val tele = lens("7", 75f, mp = 8f)
        val uwLow = lens("2", 15f, mp = 5f)
        val uwHigh = lens("3", 15.3f, mp = 13f)
        val extras = LensRow.extraLenses(main, listOf(tele, uwLow, uwHigh), emptyList(), 1f)
        assertEquals(listOf("3", "7"), extras.map { it.id })
    }

    @Test
    fun noMainFocalLengthMeansNoExtras() {
        assertTrue(LensRow.extraLenses(lens("0", null), listOf(lens("2", 14f)), emptyList(), 1f).isEmpty())
    }

    @Test
    fun rowCombinesLensesAndPresetsByFieldOfView() {
        val extras = listOf(RearLens("2", 0.6f, 8f), RearLens("4", 3.1f, 8f))
        // The default camera has a 10x telephoto of its own, so its row already ends at 20.
        val row = LensRow.entries(extras, mainPresets = listOf(1f, 2f, 3f, 10f, 20f), mainLabelScale = 1f, mainLongestLens = 10f)
        assertEquals(listOf("2", null, null, "4", null, null), row.map { it.lensId })
        // The 3x crop gives way to the 3.1x telephoto lens.
        assertEquals(listOf(0.6f, 1f, 2f, 3.1f, 10f, 20f), row.map { it.label })
        assertEquals(listOf(1f, 1f, 2f, 1f, 10f, 20f), row.map { it.ratio })
    }

    @Test
    fun rowEndsAtTwiceAnExtraTelephotoThatIsTheLongestLens() {
        // The default camera has no telephoto (its row ends at its 2x crop); a 3.2x one is listed apart.
        val extras = listOf(RearLens("2", 0.6f, 8f), RearLens("4", 3.2f, 8f))
        val row = LensRow.entries(extras, mainPresets = listOf(1f, 2f), mainLabelScale = 1f, mainLongestLens = 1f)
        assertEquals(listOf("2", null, null, "4", "4"), row.map { it.lensId })
        assertEquals(listOf(0.6f, 1f, 2f, 3.2f, 6.4f), row.map { it.label })
        assertEquals(listOf(1f, 1f, 2f, 1f, 2f), row.map { it.ratio })
        // On the telephoto: its own two buttons, by zoom or glide target.
        assertEquals(3, LensRow.highlightedIndex(row, "4", 1f, null))
        assertEquals(3, LensRow.highlightedIndex(row, "4", 1.7f, null))
        assertEquals(4, LensRow.highlightedIndex(row, "4", 2f, null))
        assertEquals(4, LensRow.highlightedIndex(row, "4", 1.2f, targetRatio = 2f))
        assertEquals(8f, LensRow.liveLabel(row[4], 2.5f), 1e-4f)
    }

    @Test
    fun defaultCameraCropsPastAnExtraLongestTelephotoAreLeftOut() {
        // The default camera lists a 3x stop it can only crop to (and 6 after it); the lens takes both.
        val row = LensRow.entries(listOf(RearLens("4", 3.1f, 8f)), listOf(1f, 2f, 3f, 6f), 1f, mainLongestLens = 3f)
        assertEquals(listOf(null, null, "4", "4"), row.map { it.lensId })
        assertEquals(listOf(1f, 2f, 3.1f, 6.2f), row.map { it.label })
    }

    @Test
    fun anExtraUltraWideLeavesTheTopOfTheRowToTheDefaultCamera() {
        val row = LensRow.entries(listOf(RearLens("2", 0.6f, 8f)), listOf(1f, 2f, 5f, 10f), 1f, mainLongestLens = 5f)
        assertEquals(listOf(0.6f, 1f, 2f, 5f, 10f), row.map { it.label })
        assertEquals(listOf("2", null, null, null, null), row.map { it.lensId })
    }

    @Test
    fun highlightFollowsTheOpenCamera() {
        val row = LensRow.entries(listOf(RearLens("2", 0.6f, 8f)), listOf(1f, 2f), 1f, mainLongestLens = 1f)
        // Default camera: largest preset at or below the zoom; the glide target wins.
        assertEquals(1, LensRow.highlightedIndex(row, null, 1f, null))
        assertEquals(1, LensRow.highlightedIndex(row, null, 1.6f, null))
        assertEquals(2, LensRow.highlightedIndex(row, null, 2.4f, null))
        assertEquals(2, LensRow.highlightedIndex(row, null, 1.1f, targetRatio = 2f))
        assertEquals(1, LensRow.highlightedIndex(row, null, 0.9f, null)) // below every preset
        // On the ultra wide its own pill, whatever its zoom.
        assertEquals(0, LensRow.highlightedIndex(row, "2", 1.8f, null))
        assertEquals(-1, LensRow.highlightedIndex(row, "9", 1f, null))
    }

    @Test
    fun liveLabelScalesWithTheZoom() {
        val uw = LensRow.Entry("2", 1f, 0.6f)
        assertEquals(0.6f, LensRow.liveLabel(uw, 1f), 1e-4f)
        assertEquals(1.2f, LensRow.liveLabel(uw, 2f), 1e-4f)
        assertEquals(2.7f, LensRow.liveLabel(LensRow.Entry(null, 2f, 2f), 2.7f), 1e-4f)
    }
}
