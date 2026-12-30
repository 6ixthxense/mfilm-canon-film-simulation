package app.mfilm.android

import org.junit.Assert.assertEquals
import org.junit.Test

class LensesTest {
    private fun show(l: List<Lens>) = l.joinToString(" ") { it.label + if (it.real) "*" else "" }

    @Test fun oneLens() = assertEquals("26mm* 35mm 50mm", show(lensPresets(26f, emptyList(), 1f, 8f)))

    @Test fun threeLenses() =
        assertEquals("16mm* 24mm* 28mm 35mm 50mm 77mm* 85mm 135mm", show(lensPresets(24f, listOf(13f, 77f), 0.67f, 10f)))

    @Test fun tooLittleZoom() = assertEquals("26mm* 35mm 50mm", show(lensPresets(26f, listOf(77f), 1f, 2f)))

    @Test fun noData() {
        assertEquals("0.6x* 1x* 2x", show(lensPresets(null, emptyList(), 0.6f, 8f)))
        assertEquals("1x*", show(lensPresets(null, emptyList(), 1f, 1f)))
    }

    @Test fun mainIsZoomOne() = assertEquals(1f, lensPresets(26f, emptyList(), 0.5f, 8f).first { it.mm == 26 }.ratio, 0f)
}
