package dev.oneunlock.app.system

import org.junit.Assert.assertEquals
import org.junit.Test

class DeviceDetectorTest {
    @Test
    fun readsPrimarySecurityPatch() {
        assertEquals(
            "2026-09-05",
            DeviceDetector.resolveSecurityPatch(mapOf("ro.build.version.security_patch" to "2026-09-05"))
        )
    }

    @Test
    fun fallsBackToSystemVendorAndBuildPatch() {
        assertEquals(
            "2026-09-05",
            DeviceDetector.resolveSecurityPatch(mapOf("ro.system.build.version.security_patch" to "2026-09-05"))
        )
        assertEquals(
            "2026-09-05",
            DeviceDetector.resolveSecurityPatch(mapOf("ro.vendor.build.security_patch" to "2026-09-05"))
        )
        assertEquals("2026-09-05", DeviceDetector.resolveSecurityPatch(emptyMap(), "2026-09-05"))
    }

    @Test
    fun skipsMalformedValuesAndFallsBack() {
        assertEquals(
            "2026-09-05",
            DeviceDetector.resolveSecurityPatch(
                mapOf(
                    "ro.build.version.security_patch" to "September",
                    "ro.vendor.build.security_patch" to "2026-09-05"
                )
            )
        )
        assertEquals("", DeviceDetector.resolveSecurityPatch(emptyMap(), null))
    }
}
