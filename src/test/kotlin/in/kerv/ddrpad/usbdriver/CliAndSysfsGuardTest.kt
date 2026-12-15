package `in`.kerv.ddrpad.usbdriver

import java.nio.file.Files
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CliAndSysfsGuardTest {

  @Test
  fun `DriverCliConfig parses all supported flags and rejects unknown arguments`() {
    val defaults = DriverCliConfig.parse(emptyArray())
    assertFalse(defaults.debugLogging)
    assertFalse(defaults.dumpRawReports)
    assertFalse(defaults.claimAllPs3Devices)
    assertFalse(defaults.showHelp)
    assertFalse(defaults.showVersion)

    val parsed =
        DriverCliConfig.parse(
            arrayOf("--debug", "--dump-raw", "--claim-all-ps3", "--help", "--version")
        )
    assertTrue(parsed.debugLogging)
    assertTrue(parsed.dumpRawReports)
    assertTrue(parsed.claimAllPs3Devices)
    assertTrue(parsed.showHelp)
    assertTrue(parsed.showVersion)

    val shortFlags = DriverCliConfig.parse(arrayOf("-d", "-h", "-v"))
    assertTrue(shortFlags.debugLogging)
    assertTrue(shortFlags.showHelp)
    assertTrue(shortFlags.showVersion)

    val error =
        assertFailsWith<IllegalArgumentException> {
          DriverCliConfig.parse(arrayOf("--unknown-flag"))
        }
    assertTrue(error.message!!.contains("--help"))
  }

  @Test
  fun `parseUsbBusAndDeviceNumber extracts bus and device numbers from Linux usbfs paths`() {
    assertEquals(2 to 3, DdrPadUsbIds.parseUsbBusAndDeviceNumber("/dev/bus/usb/002/003"))
    assertEquals(10 to 120, DdrPadUsbIds.parseUsbBusAndDeviceNumber("/dev/bus/usb/010/120"))
    assertNull(DdrPadUsbIds.parseUsbBusAndDeviceNumber("usb-1234abcd"))
  }

  @Test
  fun `hasActiveKernelInputDevice distinguishes genuine DualShock 3 from DDRPad in sysfs`() {
    val fakeSysfsRoot = Files.createTempDirectory("fake-sysfs-usb")
    try {
      // Device 2-2 (bus 2, dev 3): DDRPad where hid-sony failed Feature Report 0xf2 (no input/ dir)
      val ddrPadDir = fakeSysfsRoot.resolve("2-2")
      val ddrPadHidDir = ddrPadDir.resolve("2-2:1.0/0003:054C:0268.0002")
      Files.createDirectories(ddrPadHidDir.resolve("hidraw/hidraw1"))
      ddrPadDir.resolve("busnum").writeText("2\n")
      ddrPadDir.resolve("devnum").writeText("3\n")

      // Device 2-3 (bus 2, dev 4): Genuine DualShock 3 where hid-sony created input/input117
      val genuinePs3Dir = fakeSysfsRoot.resolve("2-3")
      val genuinePs3HidDir = genuinePs3Dir.resolve("2-3:1.0/0003:054C:0268.0030")
      Files.createDirectories(genuinePs3HidDir.resolve("input/input117"))
      Files.createDirectories(genuinePs3Dir.resolve("2-3:1.0/driver"))
      genuinePs3Dir.resolve("busnum").writeText("2\n")
      genuinePs3Dir.resolve("devnum").writeText("4\n")

      assertFalse(
          DdrPadUsbIds.hasActiveKernelInputDevice("/dev/bus/usb/002/003", fakeSysfsRoot),
          "DDRPad without kernel input node should NOT be skipped",
      )
      assertTrue(
          DdrPadUsbIds.hasActiveKernelInputDevice("/dev/bus/usb/002/004", fakeSysfsRoot),
          "Genuine PS3 controller with active kernel input node SHOULD be guarded",
      )
      assertTrue(DdrPadUsbIds.isKernelHidDriverBound("/dev/bus/usb/002/004", fakeSysfsRoot))
      assertFalse(DdrPadUsbIds.isKernelHidDriverBound("/dev/bus/usb/002/003", fakeSysfsRoot))
    } finally {
      fakeSysfsRoot.toFile().deleteRecursively()
    }
  }
}
