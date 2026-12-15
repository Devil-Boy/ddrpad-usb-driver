package `in`.kerv.ddrpad.usbdriver

import com.sun.jna.Native
import com.sun.jna.NativeLong
import com.sun.jna.Structure
import io.github.oshai.kotlinlogging.KotlinLogging
import java.io.Closeable
import java.io.IOException
import uk.co.bithatch.linuxio.CLib
import uk.co.bithatch.linuxio.EventCode
import uk.co.bithatch.linuxio.Input
import uk.co.bithatch.linuxio.Ioctl
import uk.co.bithatch.linuxio.UInput

private val logger by lazy { KotlinLogging.logger {} }

/**
 * Distinct `uinput` metadata assigned to a virtual DDRPad instance so Linux `evdev`, SDL, and Steam
 * Input treat multiple connected dance pads as separate controllers rather than colliding or
 * crashing when grouping devices.
 */
data class VirtualControllerIdentity(
    val slotNumber: Int,
    val name: String,
    val busType: Short,
    val vendorId: Short,
    val productId: Short,
    val version: Short,
    val phys: String,
) {
  companion object {
    /** Open-source hardware `pid.codes` vendor ID (fits in a positive signed 16-bit short). */
    const val DEFAULT_VENDOR_ID: Int = 0x1209
    const val BASE_PRODUCT_ID: Int = 0x0dd0
    const val BASE_VERSION: Int = 0x0100
    private const val MAX_PHYS_SOURCE_LENGTH = 40

    /**
     * Builds a unique [VirtualControllerIdentity] for a 1-based [slotNumber] and physical
     * [sourceDeviceId].
     *
     * Note: The device name intentionally uses `"Virtual DDRPad #<slot>"` rather than lowercase
     * `"pad <digit>"` so SDL's `GetSteamVirtualGamepadSlot` heuristic does not confuse it with
     * Steam's own virtual Xbox controller slots.
     */
    fun forSlot(slotNumber: Int, sourceDeviceId: String): VirtualControllerIdentity {
      require(slotNumber >= 1) { "slotNumber must be >= 1 (was $slotNumber)" }

      val sanitizedSource =
          sourceDeviceId
              .replace(Regex("[^A-Za-z0-9._/-]"), "_")
              .trim('_')
              .ifEmpty { "usb" }
              .takeLast(MAX_PHYS_SOURCE_LENGTH)

      return VirtualControllerIdentity(
          slotNumber = slotNumber,
          name = "Virtual DDRPad #$slotNumber",
          busType = UInput.BUS_VIRTUAL.toShort(),
          vendorId = DEFAULT_VENDOR_ID.toShort(),
          productId = ((BASE_PRODUCT_ID + slotNumber) and 0x7fff).toShort(),
          version = ((BASE_VERSION + slotNumber) and 0x7fff).toShort(),
          phys = "ddrpad-usb-driver/slot-$slotNumber/$sanitizedSource",
      )
    }
  }
}

/** Abstraction over a virtual gamepad device for input emission and lifecycle management. */
interface VirtualDdrPad : Closeable {
  val identity: VirtualControllerIdentity

  /**
   * Queues a single key press (`pressed = true`) or release (`pressed = false`) event without
   * emitting `SYN_REPORT`, allowing multiple simultaneous button transitions (such as jumps) to be
   * flushed together in one atomic frame via [sync].
   */
  @Throws(IOException::class) fun emitKeyChange(code: EventCode, pressed: Boolean)

  /** Emits a `SYN_REPORT` event to flush queued key changes as a single atomic `evdev` frame. */
  @Throws(IOException::class) fun sync()

  @Throws(IOException::class)
  fun pressKey(code: EventCode) {
    emitKeyChange(code, pressed = true)
    sync()
  }

  @Throws(IOException::class)
  fun releaseKey(code: EventCode) {
    emitKeyChange(code, pressed = false)
    sync()
  }
}

/** Low-level native operations required to manage a Linux `/dev/uinput` file descriptor. */
internal interface UInputBackend {
  fun open(path: String, flags: Int): Int

  fun close(fd: Int): Int

  fun ioctl(fd: Int, cmd: Int): Int

  fun ioctl(fd: Int, cmd: Int, value: Int): Int

  fun ioctl(fd: Int, cmd: Int, bytes: ByteArray): Int

  fun ioctl(fd: Int, cmd: Int, struct: Structure): Int

  fun writeEvent(fd: Int, type: Short, code: Short, value: Int): Boolean

  fun lastError(): Int
}

/**
 * Default JNA-backed [UInputBackend] delegating to `linuxio4j`'s [CLib].
 *
 * Reuses a per-thread [Input.input_event] native buffer so emitting `EV_KEY` and `SYN_REPORT` at
 * 1000 Hz does not allocate JNA `Structure`/`Memory` objects on every step.
 */
internal object JnaUInputBackend : UInputBackend {
  private class ReusableInputEvent {
    val zeroTime = NativeLong(0)
    val event =
        Input.input_event().apply {
          time.tv_sec = zeroTime
          time.tv_usec = zeroTime
        }
    val byteSize = NativeLong(event.size().toLong())
  }

  private val threadLocalEvent = ThreadLocal.withInitial { ReusableInputEvent() }

  override fun open(path: String, flags: Int): Int = CLib.INSTANCE.open(path, flags)

  override fun close(fd: Int): Int = CLib.INSTANCE.close(fd)

  override fun ioctl(fd: Int, cmd: Int): Int = CLib.INSTANCE.ioctl(fd, cmd)

  override fun ioctl(fd: Int, cmd: Int, value: Int): Int = CLib.INSTANCE.ioctl(fd, cmd, value)

  override fun ioctl(fd: Int, cmd: Int, bytes: ByteArray): Int = CLib.INSTANCE.ioctl(fd, cmd, bytes)

  override fun ioctl(fd: Int, cmd: Int, struct: Structure): Int =
      CLib.INSTANCE.ioctl(fd, cmd, struct)

  override fun writeEvent(fd: Int, type: Short, code: Short, value: Int): Boolean {
    val holder = threadLocalEvent.get()
    val event = holder.event
    event.type = type
    event.code = code
    event.value = value
    event.time.tv_sec = holder.zeroTime
    event.time.tv_usec = holder.zeroTime
    return CLib.INSTANCE.write(fd, event, holder.byteSize).toLong() != -1L
  }

  override fun lastError(): Int = Native.getLastError()
}

/**
 * Linux `uinput` implementation of [VirtualDdrPad].
 *
 * Unlike `linuxio4j`'s higher-level `InputDevice` wrapper (which hardcodes empty `phys` metadata
 * before `UI_DEV_CREATE` and uses an invalid 32-bit `UI_SET_PHYS` constant on 64-bit systems), this
 * configures `UI_SET_PHYS`, `BUS_VIRTUAL`, and unique per-slot device IDs prior to `UI_DEV_CREATE`
 * and automatically releases any held keys on [close].
 */
class UInputVirtualDdrPad
internal constructor(
    override val identity: VirtualControllerIdentity,
    private val capabilities: Collection<EventCode> = VirtualDdrPadMappings.realToVirtual.values,
    private val uinputPath: String = DEFAULT_UINPUT_PATH,
    private val backend: UInputBackend = JnaUInputBackend,
) : VirtualDdrPad {

  constructor(
      identity: VirtualControllerIdentity,
      capabilities: Collection<EventCode> = VirtualDdrPadMappings.realToVirtual.values,
  ) : this(identity, capabilities, DEFAULT_UINPUT_PATH, JnaUInputBackend)

  private val lock = Any()
  private var fd: Int = -1
  private var created: Boolean = false
  private val heldKeys = LinkedHashSet<EventCode>()

  /** Opens `/dev/uinput`, registers capabilities, `phys`, and IDs, and creates the device. */
  @Throws(IOException::class)
  fun open() =
      synchronized(lock) {
        check(fd == -1) { "${identity.name} is already open" }

        val openedFd = backend.open(uinputPath, CLib.O_WRONLY or CLib.O_NONBLOCK)
        if (openedFd < 0) {
          throw IOException(
              "Cannot open $uinputPath for ${identity.name} (errno=${backend.lastError()})"
          )
        }
        fd = openedFd

        try {
          checkIoctl(
              backend.ioctl(fd, UInput.UI_SET_EVBIT, EventCode.Type.EV_KEY.code().toInt()),
              "UI_SET_EVBIT(EV_KEY)",
          )
          for (capability in capabilities) {
            checkIoctl(
                backend.ioctl(fd, UInput.UI_SET_KEYBIT, capability.code().toInt()),
                "UI_SET_KEYBIT($capability)",
            )
          }

          val physBytes = (identity.phys + "\u0000").toByteArray(Charsets.UTF_8)
          checkIoctl(backend.ioctl(fd, uiSetPhysIoctl(), physBytes), "UI_SET_PHYS(${identity.phys})")

          val setup =
              UInput.uinput_setup().apply {
                id.bustype = identity.busType
                id.vendor = identity.vendorId
                id.product = identity.productId
                id.version = identity.version
                val nameBytes = identity.name.toByteArray(Charsets.UTF_8)
                val copyLength = minOf(nameBytes.size, name.size - 1)
                System.arraycopy(nameBytes, 0, name, 0, copyLength)
              }
          checkIoctl(backend.ioctl(fd, UInput.UI_DEV_SETUP, setup), "UI_DEV_SETUP")
          checkIoctl(backend.ioctl(fd, UInput.UI_DEV_CREATE), "UI_DEV_CREATE")
          created = true
        } catch (exception: Throwable) {
          backend.close(fd)
          fd = -1
          throw exception
        }
      }

  @Throws(IOException::class)
  override fun emitKeyChange(code: EventCode, pressed: Boolean) {
    synchronized(lock) {
      ensureOpen()
      val value = if (pressed) 1 else 0
      if (!backend.writeEvent(fd, code.typeCode().toShort(), code.code().toShort(), value)) {
        throw IOException(
            "Failed to emit $code=$value to ${identity.name} (errno=${backend.lastError()})"
        )
      }
      if (pressed) {
        heldKeys.add(code)
      } else {
        heldKeys.remove(code)
      }
    }
  }

  @Throws(IOException::class)
  override fun sync() =
      synchronized(lock) {
        ensureOpen()
        if (!backend.writeEvent(
            fd,
            EventCode.SYN_REPORT.typeCode().toShort(),
            EventCode.SYN_REPORT.code().toShort(),
            0,
        )) {
          throw IOException(
              "Failed to emit SYN_REPORT to ${identity.name} (errno=${backend.lastError()})"
          )
        }
      }

  @Throws(IOException::class)
  override fun close() =
      synchronized(lock) {
        val currentFd = fd
        if (currentFd < 0) {
          return
        }
        fd = -1

        var destroyError: IOException? = null
        try {
          if (created) {
            releaseAnyHeldKeysBestEffort(currentFd)
            if (backend.ioctl(currentFd, UInput.UI_DEV_DESTROY) != 0) {
              destroyError =
                  IOException(
                      "UI_DEV_DESTROY failed for ${identity.name} (errno=${backend.lastError()})"
                  )
            }
          }
        } finally {
          created = false
          heldKeys.clear()
          val closeRc = backend.close(currentFd)
          if (closeRc != 0 && destroyError == null) {
            destroyError =
                IOException(
                    "close($uinputPath) failed for ${identity.name} (errno=${backend.lastError()})"
                )
          }
        }

        if (destroyError != null) {
          throw destroyError
        }
      }

  private fun releaseAnyHeldKeysBestEffort(targetFd: Int) {
    if (heldKeys.isEmpty()) {
      return
    }
    for (heldKey in heldKeys) {
      if (!backend.writeEvent(targetFd, heldKey.typeCode().toShort(), heldKey.code().toShort(), 0)) {
        logger.debug { "Best-effort key release failed for $heldKey on ${identity.name}" }
        return
      }
    }
    backend.writeEvent(
        targetFd,
        EventCode.SYN_REPORT.typeCode().toShort(),
        EventCode.SYN_REPORT.code().toShort(),
        0,
    )
  }

  private fun ensureOpen() {
    if (fd < 0 || !created) {
      throw IOException("${identity.name} is not open")
    }
  }

  @Throws(IOException::class)
  private fun checkIoctl(status: Int, operation: String) {
    if (status != 0) {
      throw IOException("$operation failed for ${identity.name} with errno=${backend.lastError()}")
    }
  }

  companion object {
    private const val DEFAULT_UINPUT_PATH = "/dev/uinput"
    private const val IOC_WRITE_DIRECTION = 1
    private const val UI_SET_PHYS_NR = 108

    /**
     * Computes the architecture-accurate `UI_SET_PHYS` (`_IOW('U', 108, char*)`) ioctl request
     * code (`0x4008556c` on 64-bit Linux, `0x4004556c` on 32-bit Linux).
     */
    internal fun uiSetPhysIoctl(pointerSize: Int = Native.POINTER_SIZE): Int =
        Ioctl.INSTANCE.ioc(
            IOC_WRITE_DIRECTION,
            UInput.UINPUT_IOCTL_BASE.toInt(),
            UI_SET_PHYS_NR,
            pointerSize,
        )
  }
}
