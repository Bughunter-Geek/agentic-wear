package io.github.sirbughunter.agenticwear.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import org.junit.Assert.assertEquals
import org.junit.Test

class WatchImageTransformTest {
    private val viewport = IntSize(400, 400)
    private val center = Offset(200f, 200f)

    @Test
    fun zoomKeepsTheTappedDetailInPlaceAndFitResetsPan() {
        val focus = Offset(300f, 150f)
        val zoomed = WatchImageTransform().change(viewport, viewport, 2f, focus)
        assertEquals(WatchImageTransform(2f, Offset(-100f, 50f)), zoomed)
        assertEquals(WatchImageTransform(), zoomed.change(viewport, viewport, 1f, center, Offset(20f, 20f)))
    }

    @Test
    fun crownZoomsInBothDirectionsAndStopsAtFitAndMaximum() {
        val fit = WatchImageTransform()
        val quarterTurn = fit.rotateCrown(viewport, viewport, 24f)
        assertEquals(1.1892f, quarterTurn.scale, 0.0001f)
        val zoomed = fit.rotateCrown(viewport, viewport, 96f)
        assertEquals(WatchImageTransform(2f), zoomed)
        assertEquals(fit, zoomed.rotateCrown(viewport, viewport, -96f))
        assertEquals(fit, fit.rotateCrown(viewport, viewport, -192f))
        val maximum = zoomed.rotateCrown(viewport, viewport, 960f)
        assertEquals(WatchImageTransform(4f), maximum)
        assertEquals(zoomed, maximum.rotateCrown(viewport, viewport, -96f))
    }

    @Test
    fun wideImagesStayCenteredOnTheirShortAxisAndPanStopsAtTheEdges() {
        val image = IntSize(800, 200)
        val zoomed = WatchImageTransform().change(image, viewport, 2f, center, Offset(900f, -900f))
        assertEquals(WatchImageTransform(2f, Offset(200f, 0f)), zoomed)
        assertEquals(4f, zoomed.change(image, viewport, 10f, center).scale, 0f)
    }
}
