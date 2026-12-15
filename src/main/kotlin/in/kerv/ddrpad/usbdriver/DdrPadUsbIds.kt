package `in`.kerv.ddrpad.usbdriver

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.isDirectory
import kotlin.io.path.name
import kotlin.io.path.readText
import net.codecrete.usb.UsbDevice

/**
 * Defines the USB Vendor ID and Product ID for the DDR Pad, plus non-intrusive Linux `sysfs`
 * inspection to avoid hijacking genuine Sony DualShock 3 / Sixaxis gamepads.
 */
object DdrPadUsbIds {
  const val vendorId = 0x054c // Sony Corporation
  const val productId = 0x0268 // PlayStation(R)3 Controller

  private val USBFS_PATH_REGEX = Regex(""".*/usb/0*(\d+)/0*(\d+)$""")
  private val DEFAULT_SYSFS_USB_DEVICES_DIR: Path = Path.of("/sys/bus/usb/devices")

  fun matches(device: UsbDevice): Boolean =
      device.vendorId == vendorId && device.productId == productId

  /**
   * Parses `(busNumber, deviceNumber)` from a Linux `usbfs` device path such as
   * `/dev/bus/usb/002/003`.
   */
  internal fun parseUsbBusAndDeviceNumber(devicePath: String): Pair<Int, Int>? {
    val match = USBFS_PATH_REGEX.matchEntire(devicePath.trim()) ?: return null
    val bus = match.groupValues[1].toIntOrNull() ?: return null
    val dev = match.groupValues[2].toIntOrNull() ?: return null
    return bus to dev
  }

  /**
   * Checks Linux `sysfs` to see if the kernel's `hid-sony` driver has already successfully
   * registered an `input` device node under this `054c:0268` USB device.
   *
   * Both genuine Sony DualShock 3 controllers and DDRPad clones report `054c:0268` with
   * `SerialNumber=0`. However:
   * - Genuine DualShock 3 controllers pass `hid-sony`'s Feature Report `0xf2` check and create a
   *   `.../<bus>-<port>:1.0/<hid-id>/input/inputN` directory in `sysfs`.
   * - DDRPads fail `hid-sony`'s Feature Report `0xf2` check (`failed to claim input` in `dmesg`)
   *   and never create an `input` subdirectory—without requiring us to send risky USB control
   *   transfers to the pad's microcontroller.
   */
  internal fun hasActiveKernelInputDevice(
      devicePath: String,
      sysfsUsbDevicesDir: Path = DEFAULT_SYSFS_USB_DEVICES_DIR,
  ): Boolean {
    val (targetBus, targetDev) = parseUsbBusAndDeviceNumber(devicePath) ?: return false
    if (!sysfsUsbDevicesDir.isDirectory()) {
      return false
    }

    return try {
      Files.list(sysfsUsbDevicesDir).use { entries ->
        entries.anyMatch { usbDir ->
          usbDir.isDirectory() &&
              !usbDir.name.contains(':') &&
              readSysfsInt(usbDir.resolve("busnum")) == targetBus &&
              readSysfsInt(usbDir.resolve("devnum")) == targetDev &&
              containsHidInputSubdirectory(usbDir)
        }
      }
    } catch (_: Exception) {
      false
    }
  }

  /**
   * Returns `true` if a `usbhid` driver is currently bound to interface `:1.0` of the matching USB
   * device in `sysfs` (used briefly on hotplug to let `hid-sony` finish its ~60 ms probe before
   * deciding whether it succeeded or failed).
   */
  internal fun isKernelHidDriverBound(
      devicePath: String,
      sysfsUsbDevicesDir: Path = DEFAULT_SYSFS_USB_DEVICES_DIR,
  ): Boolean {
    val (targetBus, targetDev) = parseUsbBusAndDeviceNumber(devicePath) ?: return false
    if (!sysfsUsbDevicesDir.isDirectory()) {
      return false
    }

    return try {
      Files.list(sysfsUsbDevicesDir).use { entries ->
        entries.anyMatch { usbDir ->
          usbDir.isDirectory() &&
              !usbDir.name.contains(':') &&
              readSysfsInt(usbDir.resolve("busnum")) == targetBus &&
              readSysfsInt(usbDir.resolve("devnum")) == targetDev &&
              Files.exists(usbDir.resolve("${usbDir.name}:1.0/driver"))
        }
      }
    } catch (_: Exception) {
      false
    }
  }

  private fun containsHidInputSubdirectory(usbDir: Path): Boolean {
    val interfaceDirs =
        Files.list(usbDir).use { children ->
          children.filter { it.isDirectory() && it.name.startsWith("${usbDir.name}:") }.toList()
        }

    for (interfaceDir in interfaceDirs) {
      if (interfaceDir.resolve("input").isDirectory()) {
        return true
      }
      val hidChildren =
          Files.list(interfaceDir).use { children ->
            children.filter { it.isDirectory() && it.name.contains(':') }.toList()
          }
      for (hidDir in hidChildren) {
        if (hidDir.resolve("input").isDirectory()) {
          return true
        }
      }
    }
    return false
  }

  private fun readSysfsInt(path: Path): Int? =
      try {
        if (Files.isRegularFile(path)) path.readText().trim().toIntOrNull() else null
      } catch (_: Exception) {
        null
      }
}
