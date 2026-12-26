package io.github.mangi.eta.agent.tool.device

import io.github.mangi.eta.agent.device.DeviceLocationProvider
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class DeviceContextToolTest {
    @Test
    fun returnsCompactTimeAndLocationContext() {
        val result = JSONObject(
            DeviceContextTool.current(
                clock = Clock.fixed(
                    Instant.parse("2026-07-10T04:05:06.789Z"),
                    ZoneId.of("Asia/Shanghai"),
                ),
                location = DeviceLocationProvider.Result.Available(
                    latitude = 31.230416,
                    longitude = 121.473701,
                    accuracyMeters = 18.6f,
                    ageMillis = 42_900L,
                    provider = "gps",
                ),
            )
        )

        assertEquals(4, result.length())
        assertEquals("2026-07-10T12:05:06+08:00", result.getString("datetime"))
        assertEquals("Asia/Shanghai", result.getString("timezone"))
        assertEquals("星期五", result.getString("weekday"))
        result.getJSONObject("location").run {
            assertEquals(31.23042, getDouble("latitude"), 0.0)
            assertEquals(121.4737, getDouble("longitude"), 0.0)
            assertEquals(19, getInt("accuracy_m"))
            assertEquals(42L, getLong("age_s"))
            assertEquals("wgs84", getString("datum"))
            assertEquals("gps", getString("provider"))
            assertEquals(31.22847, getDouble("gcj02_latitude"), 0.0)
            assertEquals(121.47822, getDouble("gcj02_longitude"), 0.0)
            assertEquals("121.47822,31.22847", getString("gcj02"))
        }
    }

    @Test
    fun mainlandLocationsIncludeFiveDecimalAMapCoordinatesInLongitudeLatitudeOrder() {
        val points = listOf(
            Triple(39.915, 116.404, "116.41024,39.91640"), // Beijing
            Triple(22.543099, 114.057868, "114.06298,22.54038"), // Shenzhen
            Triple(18.2528, 109.5119, "109.51598,18.25109"), // Sanya, Hainan
            Triple(43.8256, 87.6168, "87.61965,43.82681"), // Urumqi
        )
        for ((lat, lon, expected) in points) {
            val fix = DeviceLocationProvider.Result.Available(lat, lon, null, 0L)
            val location = JSONObject(DeviceContextTool.current(Clock.systemUTC(), fix)).getJSONObject("location")
            assertEquals(expected, location.getString("gcj02"))
            assertFalse(location.has("provider"))
        }
    }

    @Test
    fun outsideMainlandKeepsWgs84AndOmitsGcj02AndBlankProviders() {
        val points = listOf(
            51.5074 to -0.1278, // London
            37.5665 to 126.978, // Seoul, inside the bounding box
            21.0278 to 105.8342, // Hanoi
            22.3193 to 114.1694, // Hong Kong
            22.1987 to 113.5439, // Macao
            25.033 to 121.5654, // Taipei
        )
        for ((lat, lon) in points) {
            val fix = DeviceLocationProvider.Result.Available(lat, lon, 10f, 1_500L, provider = "  ")
            val location = JSONObject(DeviceContextTool.current(Clock.systemUTC(), fix)).getJSONObject("location")
            assertEquals(lat, location.getDouble("latitude"), 0.0)
            assertEquals(lon, location.getDouble("longitude"), 0.0)
            assertEquals("wgs84", location.getString("datum"))
            assertEquals(10, location.getInt("accuracy_m"))
            assertEquals(1L, location.getLong("age_s"))
            assertFalse(location.has("provider"))
            assertFalse(location.has("gcj02"))
            assertFalse(location.has("gcj02_latitude"))
            assertFalse(location.has("gcj02_longitude"))
        }
    }

    @Test
    fun keepsTimeAvailableWhenLocationIsUnavailable() {
        val result = JSONObject(
            DeviceContextTool.current(
                clock = Clock.fixed(
                    Instant.parse("2026-01-01T00:00:00Z"),
                    ZoneId.of("Asia/Kathmandu"),
                ),
                location = DeviceLocationProvider.Result.Unavailable("permission_required"),
            )
        )

        assertEquals("2026-01-01T05:45:00+05:45", result.getString("datetime"))
        assertEquals("Asia/Kathmandu", result.getString("timezone"))
        result.getJSONObject("location").run {
            assertEquals("permission_required", getString("status"))
            assertEquals(1, length())
        }
    }
}
