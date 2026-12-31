package dev.oneunlock.app

import dev.oneunlock.app.core.DeviceInfo
import dev.oneunlock.app.core.FirmwareStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FirmwareStatusTest {

    private fun stock() = DeviceInfo(
        model = "SM-S928B",
        brand = "samsung",
        manufacturer = "samsung",
        build = "S928BXXU5DZDP",
        bootloader = "S928BXXU5DZDP",
        flashLocked = "1",
        verifiedBootState = "green",
        vbmetaDeviceState = "locked",
        warrantyBit = "0",
        buildTags = "release-keys",
        buildType = "user",
        fingerprint = "samsung/e3qxeea/e3qx:16/BP4A.251205.006/S928BXXU5DZDP:user/release-keys",
        verityMode = "enforcing"
    )

    @Test
    fun stockLockedDeviceIsOriginal() {
        assertEquals(FirmwareStatus.ORIGINAL, stock().firmwareStatus)
        assertTrue(stock().bootloaderMatchesBuild)
    }

    @Test
    fun unlockedBootloaderIsDetected() {
        val d = stock().copy(flashLocked = "0", verifiedBootState = "orange", vbmetaDeviceState = "unlocked")
        assertEquals(FirmwareStatus.UNLOCKED, d.firmwareStatus)
    }

    @Test
    fun olderToolsfvLoaderShowsModifiedBootloader() {
        val d = stock().copy(build = "S928BXXU5DZDP", bootloader = "S928BXXS2BYGB")
        assertFalse(d.bootloaderMatchesBuild)
        assertEquals(FirmwareStatus.MODIFIED_BOOTLOADER, d.firmwareStatus)
    }

    @Test
    fun customRomPropsAreDetected() {
        assertEquals(FirmwareStatus.CUSTOM, stock().copy(buildTags = "test-keys").firmwareStatus)
        assertEquals(FirmwareStatus.CUSTOM, stock().copy(buildType = "eng").firmwareStatus)
        assertEquals(FirmwareStatus.CUSTOM, stock().copy(fingerprint = "lineage/a/b:16/...:userdebug/test-keys").firmwareStatus)
        assertEquals(FirmwareStatus.CUSTOM, stock().copy(verityMode = "disabled").firmwareStatus)
        assertEquals(FirmwareStatus.CUSTOM, stock().copy(verifiedBootState = "yellow").firmwareStatus)
    }

    @Test
    fun missingPropsAreUnknownNotOriginal() {
        val d = DeviceInfo(model = "SM-S928B", brand = "samsung", build = "S928BXXU5DZDP", flashLocked = "1")
        assertEquals(FirmwareStatus.UNKNOWN, d.firmwareStatus)
    }

    @Test
    fun relockedDeviceWithTrippedWarrantyBitIsStillOriginalFirmware() {
        assertEquals(FirmwareStatus.ORIGINAL, stock().copy(warrantyBit = "1", ulcnt = "6").firmwareStatus)
    }

    @Test
    fun unparseableBuildIsUnknownAndNeverMatchesBootloader() {
        val d = stock().copy(build = "garbage", bootloader = "garbage")
        assertFalse(d.bootloaderMatchesBuild)
        assertEquals(FirmwareStatus.UNKNOWN, d.firmwareStatus)
    }
}
