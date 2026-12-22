package dev.piko.shared.viewer

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PortraitCropTest {
    private fun face(x: Double, y: Double, w: Double, h: Double, pixels: Double = 140.0) =
        FaceBox(x + w / 2, y + h / 2, pixels, 0.9, x, y, w, h)

    @Test
    fun edgeAndCloseUpFacesKeepForeheadAndChin() {
        for ((width, height) in listOf(1920 to 1080, 600 to 900, 720 to 720, 480 to 1280)) {
            for (face in listOf(face(0.0, 0.0, 0.25, 0.3), face(0.6, 0.65, 0.4, 0.35),
                face(0.02, 0.02, 0.96, 0.94), face(0.4, 0.25, 0.2, 0.32))) {
                val frame = PortraitCrop.automatic(width, height, face).box()
                assertEquals(frame.width * 3, frame.height * 2)
                assertTrue(face.left * width - frame.left >= frame.width * 0.21)
                assertTrue(frame.right - (face.left + face.width) * width >= frame.width * 0.21)
                assertTrue(face.top * height - frame.top >= frame.height * 0.15)
                assertTrue(frame.bottom - (face.top + face.height) * height >= frame.height * 0.30)
                assertTrue(abs((face.y * height - frame.top) / frame.height - 0.42) < 0.01)
            }
        }
    }

    @Test
    fun manualCropKeepsPinchAnchorAndCannotLoseEntireImage() {
        val fit = PortraitCrop.fit(800, 600)
        val zoom = fit.transform(800, 600, 0.4, 0.5, 0.0, 0.0, 2.0)
        assertEquals(400, zoom.box().width)
        assertEquals(320.0, zoom.x - zoom.width * 0.1, 0.001)
        val pan = zoom.transform(800, 600, 0.5, 0.5, 0.1, -0.1, 1.0)
        assertEquals(zoom.x - 40, pan.x)
        assertEquals(zoom.y + 60, pan.y)
        val extreme = pan.transform(800, 600, 0.5, 0.5, 99.0, -99.0, 0.01).box()
        assertTrue(extreme.left < 800 && extreme.right > 0 && extreme.top < 600 && extreme.bottom > 0)
        assertEquals(1600, extreme.width)
    }

    @Test
    fun savedCropReopensAtTheSamePositionAndRejectsBrokenBounds() {
        val frame = PortraitCrop(320.25, 217.0, 383.5)
        val json = kotlinx.serialization.json.Json
        val saved = json.encodeToString(PortraitCrop.serializer(), frame)
        assertEquals(frame, json.decodeFromString(PortraitCrop.serializer(), saved))
        assertTrue(frame.validFor(500, 600))
        assertFalse(frame.copy(width = -1.0).validFor(500, 600))
        assertFalse(frame.copy(x = Double.NaN).validFor(500, 600))
    }

    @Test
    fun onlyMissingAndKnownGeneratedPortraitsMayBeRefreshed() {
        assertTrue(canPreviewPortrait("", null, null))
        assertTrue(canPreviewPortrait("hash", null, "HASH"))
        assertFalse(canPreviewPortrait("cloud", null, null))
        assertFalse(canPreviewPortrait("cloud", null, "auto"))
        assertFalse(canPreviewPortrait("auto", "manual", "auto"))
        assertFalse(canPreviewPortrait("", "pending", null))
    }

    @Test
    fun automaticChoiceRejectsGroupPhotosAndDoesNotGuessAtSmallFaces() {
        val one = face(0.2, 0.1, 0.2, 0.3)
        val other = face(0.5, 0.2, 0.12, 0.15, 52.0)
        val picture = object : Picture {
            override val width = 600
            override val height = 900
            override val light = 125.0
            override var faces = listOf(one, other)
            override fun jpeg(box: PixelBox, maxWidth: Int) = ByteArray(5000)
            override fun close() = Unit
        }
        assertNull(picture.head(smallest = 75.0))
        assertEquals(1, picture.headShots().size)
        picture.faces = listOf(other)
        assertNull(picture.head(smallest = 75.0))
        picture.faces = listOf(one)
        assertNotNull(picture.head(smallest = 75.0))
    }
}
