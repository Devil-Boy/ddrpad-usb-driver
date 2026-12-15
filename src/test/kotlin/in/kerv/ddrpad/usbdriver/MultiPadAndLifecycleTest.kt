package `in`.kerv.ddrpad.usbdriver

import com.sun.jna.Structure
import `in`.kerv.ddrpad.usbdriver.DdrPadInputProcessor.ControlScheme
import `in`.kerv.ddrpad.usbdriver.DdrPadInputProcessor.DdrPadButton
import `in`.kerv.ddrpad.usbdriver.DdrPadInputProcessor.toControlBytes
import `in`.kerv.ddrpad.usbdriver.VirtualDdrPadMappings.toEventCode
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import net.codecrete.usb.UsbDevice
import net.codecrete.usb.UsbException
import uk.co.bithatch.linuxio.EventCode
import uk.co.bithatch.linuxio.UInput

class MultiPadAndLifecycleTest {

  @Test
  fun `slot registry deduplicates active devices and recycles lowest freed slot`() {
    val registry = DdrPadSlotRegistry<String>()

    assertEquals(1, registry.tryAcquireSlot("/dev/bus/usb/002/003"))
    // Duplicate notification from startup scan + hotplug callback must be ignored
    assertNull(registry.tryAcquireSlot("/dev/bus/usb/002/003"))

    assertEquals(2, registry.tryAcquireSlot("/dev/bus/usb/002/004"))
    assertEquals(2, registry.activeCount())

    // Unplugging pad #1 frees slot 1 while pad #2 stays on slot 2
    assertEquals(1, registry.releaseSlot("/dev/bus/usb/002/003"))
    assertEquals(1, registry.activeCount())

    // Re-plugging into a new USB device address reclaims slot 1
    assertEquals(1, registry.tryAcquireSlot("/dev/bus/usb/002/005"))
    assertEquals(3, registry.tryAcquireSlot("/dev/bus/usb/002/006"))
  }

  @Test
  fun `virtual controller identities are distinct per slot and safe for Steam and SDL`() {
    val slot1 = VirtualControllerIdentity.forSlot(1, "/dev/bus/usb/002/003")
    val slot2 = VirtualControllerIdentity.forSlot(2, "/dev/bus/usb/002/004")

    assertNotEquals(slot1.name, slot2.name)
    assertNotEquals(slot1.productId, slot2.productId)
    assertNotEquals(slot1.version, slot2.version)
    assertNotEquals(slot1.phys, slot2.phys)

    for (identity in listOf(slot1, slot2)) {
      assertEquals(UInput.BUS_VIRTUAL.toShort(), identity.busType)
      assertTrue(identity.vendorId > 0, "vendorId should be a positive 16-bit short")
      assertTrue(identity.productId > 0, "productId should be a positive 16-bit short")
      assertTrue(identity.version > 0, "version should be a positive 16-bit short")
      // SDL's GetSteamVirtualGamepadSlot matches lowercase "pad <digit>"; ensure we never hit it.
      assertFalse(Regex("pad \\d").containsMatchIn(identity.name))
    }
  }

  @Test
  fun `UI_SET_PHYS ioctl constant matches Linux kernel header on 64-bit and 32-bit architectures`() {
    assertEquals(0x4008556c, UInputVirtualDdrPad.uiSetPhysIoctl(pointerSize = 8))
    assertEquals(0x4004556c, UInputVirtualDdrPad.uiSetPhysIoctl(pointerSize = 4))
  }

  @Test
  fun `UInputVirtualDdrPad configures UI_SET_PHYS before UI_DEV_CREATE and releases held keys on close`() {
    val recordedOps = mutableListOf<String>()
    val emittedEvents = mutableListOf<Triple<Short, Short, Int>>()

    val fakeBackend =
        object : UInputBackend {
          override fun open(path: String, flags: Int): Int {
            recordedOps += "open:$path"
            return 42
          }

          override fun close(fd: Int): Int {
            recordedOps += "close:$fd"
            return 0
          }

          override fun ioctl(fd: Int, cmd: Int): Int {
            when (cmd) {
              UInput.UI_DEV_CREATE -> recordedOps += "UI_DEV_CREATE"
              UInput.UI_DEV_DESTROY -> recordedOps += "UI_DEV_DESTROY"
              else -> recordedOps += "ioctl:$cmd"
            }
            return 0
          }

          override fun ioctl(fd: Int, cmd: Int, value: Int): Int {
            when (cmd) {
              UInput.UI_SET_EVBIT -> recordedOps += "UI_SET_EVBIT:$value"
              UInput.UI_SET_KEYBIT -> recordedOps += "UI_SET_KEYBIT:$value"
              else -> recordedOps += "ioctlInt:$cmd:$value"
            }
            return 0
          }

          override fun ioctl(fd: Int, cmd: Int, bytes: ByteArray): Int {
            assertEquals(UInputVirtualDdrPad.uiSetPhysIoctl(), cmd)
            assertEquals(0.toByte(), bytes.last(), "UI_SET_PHYS payload must be NUL-terminated")
            val physString = bytes.dropLast(1).toByteArray().toString(Charsets.UTF_8)
            recordedOps += "UI_SET_PHYS:$physString"
            return 0
          }

          override fun ioctl(fd: Int, cmd: Int, struct: Structure): Int {
            assertEquals(UInput.UI_DEV_SETUP, cmd)
            val setup = struct as UInput.uinput_setup
            val deviceName =
                setup.name.takeWhile { it != 0.toByte() }.toByteArray().toString(Charsets.UTF_8)
            recordedOps += "UI_DEV_SETUP:$deviceName:${setup.id.product}"
            return 0
          }

          override fun writeEvent(fd: Int, type: Short, code: Short, value: Int): Boolean {
            emittedEvents += Triple(type, code, value)
            return true
          }

          override fun lastError(): Int = 0
        }

    val identity = VirtualControllerIdentity.forSlot(2, "/dev/bus/usb/001/009")
    val pad =
        UInputVirtualDdrPad(
            identity = identity,
            capabilities = listOf(EventCode.BTN_NORTH, EventCode.BTN_EAST),
            uinputPath = "/dev/uinput",
            backend = fakeBackend,
        )

    pad.open()
    val setPhysIndex = recordedOps.indexOfFirst { it.startsWith("UI_SET_PHYS:") }
    val setupIndex = recordedOps.indexOfFirst { it.startsWith("UI_DEV_SETUP:") }
    val createIndex = recordedOps.indexOf("UI_DEV_CREATE")
    assertTrue(setPhysIndex in 1..<setupIndex, "UI_SET_PHYS must occur before UI_DEV_SETUP")
    assertTrue(setupIndex < createIndex, "UI_DEV_SETUP must occur before UI_DEV_CREATE")

    // Press BTN_NORTH and leave it held when closing (simulating USB disconnect mid-step)
    pad.pressKey(EventCode.BTN_NORTH)
    emittedEvents.clear()

    pad.close()

    // Held BTN_NORTH must be released + SYN_REPORT emitted before UI_DEV_DESTROY & close
    assertEquals(
        listOf(
            Triple(EventCode.BTN_NORTH.typeCode().toShort(), EventCode.BTN_NORTH.code().toShort(), 0),
            Triple(
                EventCode.SYN_REPORT.typeCode().toShort(),
                EventCode.SYN_REPORT.code().toShort(),
                0,
            ),
        ),
        emittedEvents,
    )
    assertEquals("UI_DEV_DESTROY", recordedOps[recordedOps.size - 2])
    assertEquals("close:42", recordedOps.last())
  }

  @Test
  fun `handleInputChange tracks transitions across Scheme A and Scheme B without duplicate presses`() {
    val events = mutableListOf<String>()
    val fakePad =
        object : VirtualDdrPad {
          override val identity = VirtualControllerIdentity.forSlot(1, "test")

          override fun emitKeyChange(code: EventCode, pressed: Boolean) {
            events += "${if (pressed) "press" else "release"}:$code"
          }

          override fun sync() {
            events += "sync"
          }

          override fun close() {}
        }

    // Packet 1 (Scheme A): simultaneous UP + LEFT jump -> both keys emitted in ONE sync frame
    val packet1 =
        ByteArray(8).apply {
          this[2] = (0b00000001 or 0b00000100).toByte()
        }
    var pressed =
        handleInputChange(packet1.toControlBytes(), emptySet(), fakePad, ControlScheme.SCHEME_A)
    assertEquals(setOf(DdrPadButton.UP, DdrPadButton.LEFT), pressed)
    assertEquals(
        listOf(
            "press:${DdrPadButton.UP.toEventCode()}",
            "press:${DdrPadButton.LEFT.toEventCode()}",
            "sync",
        ),
        events,
    )
    events.clear()

    // Packet 2 (Scheme B 49-byte switch!): UP still held, LEFT released, RIGHT pressed -> 1 sync
    val packet2 =
        ByteArray(49).apply {
          this[0] = 0x01
          this[2] = (0b00010000 or 0b00100000).toByte()
        }
    pressed = handleInputChange(packet2.toControlBytes(), pressed, fakePad, ControlScheme.SCHEME_B)
    assertEquals(setOf(DdrPadButton.UP, DdrPadButton.RIGHT), pressed)
    assertEquals(
        listOf(
            "press:${DdrPadButton.RIGHT.toEventCode()}",
            "release:${DdrPadButton.LEFT.toEventCode()}",
            "sync",
        ),
        events,
    )
  }

  @Test
  fun `interfaceContext and customDriverContext tolerate concurrent device close on USB unplug`() {
    var opened = true
    val usbStub =
        Proxy.newProxyInstance(
            UsbDevice::class.java.classLoader,
            arrayOf(UsbDevice::class.java),
        ) { proxy, method, _ ->
          when (method.name) {
            "isOpened" -> opened
            "detachStandardDrivers",
            "attachStandardDrivers",
            "claimInterface" -> Unit
            "releaseInterface" -> throw UsbException("device is not open")
            "getSerialNumber" -> null
            "toString" -> "VID: 0x054c, PID: 0x0268, serial: null, ID: /dev/bus/usb/002/007"
            "hashCode" -> System.identityHashCode(proxy)
            "equals" -> false
            else -> error("Unexpected call: ${method.name}")
          }
        } as UsbDevice

    assertEquals("/dev/bus/usb/002/007", usbStub.sourceDeviceKey())
    assertEquals("<id=/dev/bus/usb/002/007>", usbStub.debugIdentifierString())

    // Case 1: releaseInterface races with udev close and throws base UsbException("device is not open")
    interfaceContext(usbStub, 0) {
      // Simulate unplug race where isOpened is still true entering finally, then releaseInterface throws
    }

    // Case 2: udev already marked isOpened = false before finally runs
    customDriverContext(usbStub) {
      interfaceContext(usbStub, 0) {
        opened = false
      }
    }
  }
}
