package neth.iecal.curbox.clocationblocker

import org.junit.Assert.*
import org.junit.Test

class LocationPolicyTest {
    private val place = Place(name = "Library", latitude = 12.0, longitude = 77.0, radius = 200)
    @Test fun halfOfUncertaintyMustFitInsideBoundary() {
        assertNull(LocationPolicy.rejection(place, 175f, 50f, 1000, false))
        assertNotNull(LocationPolicy.rejection(place, 176f, 50f, 1000, false))
        assertNotNull(LocationPolicy.rejection(place, 250f, 5f, 1000, false))
    }
    @Test fun inversePlacePassesOnlyWhenClearlyOutside() {
        val away = place.copy(inverse = true)
        assertNull(LocationPolicy.rejection(away, 226f, 50f, 1000, false))
        assertNotNull(LocationPolicy.rejection(away, 225f, 50f, 1000, false))
        assertNotNull(LocationPolicy.rejection(away, 0f, 10f, 1000, false))
        assertNotNull(LocationPolicy.rejection(away, 5000f, 101f, 1000, false))
        assertNotNull(LocationPolicy.rejection(away, 5000f, 10f, 1000, true))
    }
    @Test fun defaultPrecisionScalesWithArea() {
        assertEquals(25, defaultAccuracy(50))
        assertEquals(75, defaultAccuracy(150))
        assertEquals(100, defaultAccuracy(1000))
        assertEquals(75, Place(name = "Gym", latitude = 0.0, longitude = 0.0, radius = 150).accuracy)
    }
    @Test fun staleFutureMockAndUncertainFixesAreDenied() {
        assertNotNull(LocationPolicy.rejection(place, 0f, 10f, 30_001, false))
        assertNotNull(LocationPolicy.rejection(place, 0f, 10f, -1, false))
        assertNotNull(LocationPolicy.rejection(place, 0f, 10f, 0, true))
        assertNotNull(LocationPolicy.rejection(place, 0f, 101f, 0, false))
        assertNotNull(LocationPolicy.rejection(place, 0f, Float.NaN, 0, false))
        assertNotNull(LocationPolicy.rejection(place, Float.NaN, 10f, 0, false))
        assertNotNull(LocationPolicy.rejection(place, 0f, 0f, 0, false))
    }
    @Test fun overnightBelongsToDayItStarted() {
        val overnight = place.copy(timed = true, days = setOf(2), startMinute = 22 * 60, endMinute = 6 * 60)
        assertTrue(overnight.inHours(2, 23 * 60))
        assertTrue(overnight.inHours(3, 5 * 60))
        assertFalse(overnight.inHours(2, 5 * 60))
        assertFalse(overnight.inHours(3, 6 * 60))
        assertFalse(overnight.inHours(3, 23 * 60))
    }
    @Test fun overnightWrapsWeek() {
        val overnight = place.copy(timed = true, days = setOf(7), startMinute = 1320, endMinute = 360)
        assertTrue(overnight.inHours(1, 60))
        assertFalse(overnight.inHours(2, 60))
    }
    @Test fun normalHoursAreStartInclusiveEndExclusive() {
        val scheduled = place.copy(timed = true, days = setOf(2), startMinute = 540, endMinute = 1080)
        assertTrue(scheduled.inHours(2, 540))
        assertFalse(scheduled.inHours(2, 1080))
        assertFalse(scheduled.inHours(3, 600))
        assertTrue(scheduled.copy(startMinute = 0, endMinute = 0).inHours(2, 1439))
    }
    @Test fun checkEndsEarlyOnlyWhenPreciseFixIsClearlyOnTheWrongSide() {
        // Accuracy within the required ±100 m and the whole uncertainty past the 200 m edge.
        assertTrue(LocationPolicy.clearlyWrongSide(place, 261f, 60f))
        assertFalse(LocationPolicy.clearlyWrongSide(place, 259f, 60f))
        assertFalse(LocationPolicy.clearlyWrongSide(place, 5000f, 101f))
        assertFalse(LocationPolicy.clearlyWrongSide(place, 0f, 10f))
        assertFalse(LocationPolicy.clearlyWrongSide(place, Float.NaN, 10f))
        assertFalse(LocationPolicy.clearlyWrongSide(place, 5000f, Float.NaN))
        val away = place.copy(inverse = true)
        assertTrue(LocationPolicy.clearlyWrongSide(away, 139f, 60f))
        assertFalse(LocationPolicy.clearlyWrongSide(away, 141f, 60f))
        assertFalse(LocationPolicy.clearlyWrongSide(away, 5000f, 10f))
    }
    @Test fun centerStopsOncePreciseOrUsable() {
        assertTrue(LocationPolicy.centerSettled(3_000, listOf(5f, 8f, 12f, 14f, 15f)))
        assertFalse(LocationPolicy.centerSettled(3_000, listOf(5f, 8f, 12f, 14f, 16f)))
        assertFalse(LocationPolicy.centerSettled(9_999, listOf(30f)))
        assertTrue(LocationPolicy.centerSettled(10_000, listOf(30f)))
        assertFalse(LocationPolicy.centerSettled(15_000, listOf(150f)))
        assertTrue(LocationPolicy.centerSettled(20_000, emptyList()))
    }
    @Test fun metersNeverThrows() {
        assertEquals("unknown distance", meters(Float.NaN))
        assertEquals("1.5 km", meters(1500f))
        assertEquals("40 m", meters(40f))
    }
    @Test fun coordinatesParseLikeMapAppsCopyThem() {
        assertEquals(12.9716 to 77.5946, parseCoordinates("12.9716, 77.5946"))
        assertEquals(-33.8 to 151.2, parseCoordinates(" (-33.8,151.2) "))
        assertEquals(1.0 to 2.0, parseCoordinates("1 2"))
        assertNull(parseCoordinates("91, 0"))
        assertNull(parseCoordinates("12.97"))
        assertNull(parseCoordinates("north, south"))
    }
}
