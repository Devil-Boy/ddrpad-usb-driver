package `in`.kerv.ddrpad.usbdriver

import `in`.kerv.ddrpad.usbdriver.DdrPadInputProcessor.ButtonStateMask
import `in`.kerv.ddrpad.usbdriver.DdrPadInputProcessor.ControlScheme
import `in`.kerv.ddrpad.usbdriver.DdrPadInputProcessor.DdrPadButton
import `in`.kerv.ddrpad.usbdriver.DdrPadInputProcessor.toControlBytes
import `in`.kerv.ddrpad.usbdriver.VirtualDdrPadMappings.toEventCode
import io.github.oshai.kotlinlogging.KotlinLogging
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeoutOrNull
import net.codecrete.usb.Usb
import net.codecrete.usb.UsbDevice
import net.codecrete.usb.UsbDirection
import net.codecrete.usb.UsbException
import net.codecrete.usb.UsbTimeoutException
import net.codecrete.usb.linux.LinuxUsbException

private const val ENODEV_ERROR_CODE = 19

/**
 * Bounded timeout (in milliseconds) passed to `UsbDevice.transferIn` on the DDRPad's Full-Speed USB
 * interrupt endpoint (`bInterval = 1`, i.e., 1 ms / 1000 Hz hardware polling).
 *
 * When the pad streams reports every 1 ms, `transferIn` returns immediately on each 1 ms USB frame
 * without ever timing out. If a pad enters HID idle mode (reporting only on button changes), this
 * timeout allows periodic coroutine cancellation checks without adding any latency when a step
 * arrives.
 */
internal const val USB_INTERRUPT_READ_TIMEOUT_MS = 100
private const val HOTPLUG_KERNEL_PROBE_SETTLE_MS = 120L
private const val SHUTDOWN_JOIN_TIMEOUT_MS = 2_000L

private data class PendingDdrPad(
    val device: UsbDevice,
    val slotNumber: Int,
    val fromHotplug: Boolean,
)

private val unhandledDdrPads = Channel<PendingDdrPad>(Channel.UNLIMITED)
private val slotRegistry = DdrPadSlotRegistry<UsbDevice>()
private val activeInboundEndpoints = ConcurrentHashMap<UsbDevice, Int>()
private val shuttingDown = AtomicBoolean(false)

// Lazy so --debug can configure slf4j-simple system properties before SLF4J binds its logger.
private val logger by lazy { KotlinLogging.logger {} }

/** Main entry point for the DDRPad USB driver. */
@OptIn(ExperimentalUnsignedTypes::class)
fun main(args: Array<String>) {
  val cliConfig =
      try {
        DriverCliConfig.parse(args)
      } catch (exception: IllegalArgumentException) {
        System.err.println(exception.message)
        exitProcess(2)
      }

  if (cliConfig.showHelp) {
    println(DriverCliConfig.USAGE_TEXT)
    return
  }

  if (cliConfig.showVersion) {
    println("ddrpad-usb-driver ${DriverCliConfig.DRIVER_VERSION}")
    return
  }

  if (cliConfig.debugLogging) {
    System.setProperty("org.slf4j.simpleLogger.defaultLogLevel", "debug")
  }

  runDriverDaemon(cliConfig)
}

@OptIn(ExperimentalUnsignedTypes::class)
private fun runDriverDaemon(cliConfig: DriverCliConfig) = runBlocking {
  val driverJob = launch {
    supervisorScope {
      for (pendingDdrPad in unhandledDdrPads) {
        val (unhandledDdrPad, slotNumber, fromHotplug) = pendingDdrPad
        logger.info {
          "Assigned slot #$slotNumber to USB device ${unhandledDdrPad.debugIdentifierString()}"
        }
        launch(Dispatchers.IO) {
          try {
            logger.debug {
              "Dispatched coroutine for slot #$slotNumber (${unhandledDdrPad.debugIdentifierString()})"
            }
            continuouslyMapDdrPadInputsToVirtualGamepad(
                ddrPadHandle = unhandledDdrPad,
                slotNumber = slotNumber,
                fromHotplug = fromHotplug,
                cliConfig = cliConfig,
            )
          } catch (cancellation: CancellationException) {
            throw cancellation
          } catch (exception: Exception) {
            logger.error(exception) {
              "Unhandled error on DDRPad slot #$slotNumber (${unhandledDdrPad.debugIdentifierString()})"
            }
          } finally {
            slotRegistry.releaseSlot(unhandledDdrPad)
            logger.info {
              "Released slot #$slotNumber for USB device ${unhandledDdrPad.debugIdentifierString()}"
            }
          }
        }
      }
    }
  }

  val shutdownHook =
      Thread(
          {
            initiateGracefulShutdown(
                driverJob = driverJob,
                activeEndpoints = activeInboundEndpoints,
                detachHotplugListener = { runCatching { Usb.setOnDeviceConnected(null) } },
            )
          },
          "ddrpad-shutdown-hook",
      )
  Runtime.getRuntime().addShutdownHook(shutdownHook)

  // Register the hotplug callback before enumerating existing devices so no plug-in event can slip
  // between the initial scan and listener registration; slotRegistry deduplicates any overlap.
  listenForAndCollectNewlyConnectedDdrPads()
  collectAnyAlreadyConnectedDdrPads()

  logger.info {
    "DDRPad USB driver ${DriverCliConfig.DRIVER_VERSION} started (dumpRaw=${cliConfig.dumpRawReports}, claimAllPs3=${cliConfig.claimAllPs3Devices}); waiting for DDRPad devices..."
  }

  try {
    driverJob.join()
  } finally {
    if (!shuttingDown.get()) {
      runCatching { Runtime.getRuntime().removeShutdownHook(shutdownHook) }
    }
  }
}

/**
 * Gracefully stops hotplug intake, aborts any in-flight USB interrupt reads so blocked `transferIn`
 * calls wake immediately, and waits for per-pad coroutines to release held virtual buttons, destroy
 * `uinput` controllers, and release USB interfaces.
 */
internal fun initiateGracefulShutdown(
    driverJob: Job,
    activeEndpoints: Map<UsbDevice, Int>,
    shutdownFlag: AtomicBoolean = shuttingDown,
    channelToClose: Channel<*> = unhandledDdrPads,
    detachHotplugListener: () -> Unit = {},
    joinTimeoutMs: Long = SHUTDOWN_JOIN_TIMEOUT_MS,
) {
  if (!shutdownFlag.compareAndSet(false, true)) {
    return
  }

  logger.info { "Shutting down DDRPad USB driver; cleaning up virtual controllers and USB claims..." }
  detachHotplugListener()
  channelToClose.close()
  driverJob.cancel()

  for ((device, endpointNumber) in activeEndpoints) {
    try {
      if (device.isOpened) {
        device.abortTransfers(UsbDirection.IN, endpointNumber)
      }
    } catch (exception: UsbException) {
      logger.debug(exception) {
        "Ignoring error aborting transfers during shutdown on ${device.debugIdentifierString()}"
      }
    }
  }

  runBlocking {
    val completedInTime = withTimeoutOrNull(joinTimeoutMs) { driverJob.cancelAndJoin() } != null
    if (!completedInTime) {
      logger.warn { "Timed out after ${joinTimeoutMs}ms waiting for DDRPad workers to finish cleanup" }
    }
  }
}

private fun collectAnyAlreadyConnectedDdrPads() {
  for (ddrPad in Usb.findDevices(DdrPadUsbIds::matches)) {
    enqueueDdrPadIfUnhandled(ddrPad, fromHotplug = false)
  }
}

/** Sets up a listener to collect newly connected DDRPads. */
private fun listenForAndCollectNewlyConnectedDdrPads() {
  Usb.setOnDeviceConnected { device ->
    if (!shuttingDown.get() && DdrPadUsbIds.matches(device)) {
      enqueueDdrPadIfUnhandled(device, fromHotplug = true)
    }
  }
}

private fun enqueueDdrPadIfUnhandled(ddrPad: UsbDevice, fromHotplug: Boolean) {
  if (shuttingDown.get()) {
    return
  }

  val slotNumber =
      slotRegistry.tryAcquireSlot(ddrPad)
          ?: run {
            logger.debug {
              "Ignoring duplicate registration for already-active DDRPad ${ddrPad.debugIdentifierString()}"
            }
            return
          }

  val result = unhandledDdrPads.trySend(PendingDdrPad(ddrPad, slotNumber, fromHotplug))
  if (result.isFailure) {
    slotRegistry.releaseSlot(ddrPad)
    if (!shuttingDown.get()) {
      logger.error {
        "Failed to enqueue DDRPad ${ddrPad.debugIdentifierString()} for slot #$slotNumber"
      }
    }
  }
}

/**
 * Continuously maps inputs from a physical DDRPad to a virtual gamepad.
 *
 * This function handles the entire lifecycle of a single DDRPad device, from claiming its interface
 * to continuously reading its input at the USB interrupt endpoint's native 1000 Hz rate and
 * translating changes into atomic `SYN_REPORT` virtual gamepad frames.
 *
 * @param ddrPadHandle The [UsbDevice] representing the physical DDRPad.
 * @param slotNumber The 1-based controller slot assigned to this DDRPad.
 */
@OptIn(ExperimentalUnsignedTypes::class)
private suspend fun continuouslyMapDdrPadInputsToVirtualGamepad(
    ddrPadHandle: UsbDevice,
    slotNumber: Int,
    fromHotplug: Boolean,
    cliConfig: DriverCliConfig,
) {
  if (!cliConfig.claimAllPs3Devices) {
    val deviceKey = ddrPadHandle.sourceDeviceKey()
    if (fromHotplug && !DdrPadUsbIds.hasActiveKernelInputDevice(deviceKey)) {
      // Give the kernel's hid-sony driver ~120ms on hotplug to either finish initializing a genuine
      // DualShock 3 input node or fail Feature Report 0xf2 on a DDRPad.
      delay(HOTPLUG_KERNEL_PROBE_SETTLE_MS.milliseconds)
    }
    if (DdrPadUsbIds.hasActiveKernelInputDevice(deviceKey)) {
      logger.info {
        "Skipping ${ddrPadHandle.debugIdentifierString()}: kernel hid-sony already registered an active input device (likely a genuine PS3 controller; pass --claim-all-ps3 to override)"
      }
      return
    }
  }

  customDriverContext(ddrPadHandle) {
    deviceCommunicationContext(ddrPadHandle) {
      logger.debug { "Interfaces: ${ddrPadHandle.interfaces}" }

      if (ddrPadHandle.interfaces.size != 1) {
        // As far as we know, the DDRPad only has a single interface on it
        logger.warn {
          "Skipping ${ddrPadHandle.debugIdentifierString()}: expected 1 USB interface, found ${ddrPadHandle.interfaces.size}"
        }
        return@deviceCommunicationContext
      }

      val usbInterface =
          try {
            ddrPadHandle.interfaces.single()
          } catch (exception: UsbException) {
            logger.debug(exception) { "Failed to grab interface!" }
            return@deviceCommunicationContext
          }

      logger.debug { "Alternates: ${usbInterface.alternates}" }

      if (usbInterface.alternates.size != 1) {
        // As far as we know, the DDRPad only has a single alternate interface on it
        logger.warn {
          "Skipping ${ddrPadHandle.debugIdentifierString()}: expected 1 alternate setting, found ${usbInterface.alternates.size}"
        }
        return@deviceCommunicationContext
      }

      val usbInterfaceAlternate = usbInterface.alternates.single()

      logger.debug {
        "Endpoints: ${usbInterfaceAlternate.endpoints.joinToString { "${it.direction}@${it.number}" }}"
      }

      val usbInboundEndpoints =
          usbInterfaceAlternate.endpoints.filter { it.direction == UsbDirection.IN }
      if (usbInboundEndpoints.size != 1) {
        // As far as we know, the DDRPad only has a single input endpoint on it
        logger.warn {
          "Skipping ${ddrPadHandle.debugIdentifierString()}: expected 1 inbound endpoint, found ${usbInboundEndpoints.size}"
        }
        return@deviceCommunicationContext
      }

      val usbInboundEndpointNumber = usbInboundEndpoints.single().number

      interfaceContext(ddrPadHandle, usbInterface.number) {
        activeInboundEndpoints[ddrPadHandle] = usbInboundEndpointNumber
        try {
          virtualControllerContext(slotNumber, ddrPadHandle.sourceDeviceKey()) { virtualDdrPad ->
            var previousControlBytes =
                readNextControlBytesOrNull(
                    ddrPadHandle = ddrPadHandle,
                    endpointNumber = usbInboundEndpointNumber,
                    isInitialRead = true,
                ) ?: return@virtualControllerContext

            if (cliConfig.dumpRawReports) {
              logger.info {
                "[${virtualDdrPad.identity.name} raw] (${previousControlBytes.bytes.size} bytes) hex=[${previousControlBytes.toHexString()}] $previousControlBytes"
              }
            }

            var activeScheme: ControlScheme =
                previousControlBytes.resolveControlScheme()
                    ?: run {
                      logger.error {
                        "Unrecognized DDRPad control report (${previousControlBytes.bytes.size} bytes: ${previousControlBytes.toHexString()}) on ${ddrPadHandle.debugIdentifierString()}"
                      }
                      return@virtualControllerContext
                    }

            logger.info {
              "Detected ${activeScheme.displayName} (${previousControlBytes.bytes.size} bytes) for ${virtualDdrPad.identity.name} on ${ddrPadHandle.debugIdentifierString()}"
            }

            var previouslyPressedMask = previousControlBytes.getPressedButtonsMask(activeScheme)
            // Emit any buttons that were already held down when the first packet arrived.
            if (previouslyPressedMask.isNotEmpty) {
              try {
                applyButtonMaskTransitions(
                    currentlyPressedMask = previouslyPressedMask,
                    previouslyPressedMask = ButtonStateMask.NONE,
                    virtualDdrPad = virtualDdrPad,
                )
              } catch (exception: IOException) {
                logger.error(exception) {
                  "Failed to emit initial button state to ${virtualDdrPad.identity.name}"
                }
                return@virtualControllerContext
              }
            }

            val coroutineCtx = currentCoroutineContext()
            while (coroutineCtx.isActive) {
              val currentControlBytes =
                  readNextControlBytesOrNull(
                      ddrPadHandle = ddrPadHandle,
                      endpointNumber = usbInboundEndpointNumber,
                      isInitialRead = false,
                  ) ?: break

              if (currentControlBytes.changedFrom(previousControlBytes)) {
                if (cliConfig.dumpRawReports) {
                  logger.info {
                    "[${virtualDdrPad.identity.name} raw] (${currentControlBytes.bytes.size} bytes) hex=[${currentControlBytes.toHexString()}] $currentControlBytes"
                  }
                }

                val packetScheme = currentControlBytes.resolveControlScheme()
                if (packetScheme == null) {
                  logger.warn {
                    "Ignoring unrecognized control report (${currentControlBytes.bytes.size} bytes: ${currentControlBytes.toHexString()}) on ${ddrPadHandle.debugIdentifierString()}"
                  }
                } else {
                  if (packetScheme != activeScheme) {
                    logger.info {
                      "Control scheme changed from ${activeScheme.displayName} to ${packetScheme.displayName} (${currentControlBytes.bytes.size} bytes) on ${ddrPadHandle.debugIdentifierString()}"
                    }
                    activeScheme = packetScheme
                  }

                  try {
                    previouslyPressedMask =
                        handleInputChangeMask(
                            currentControlBytes = currentControlBytes,
                            previouslyPressedMask = previouslyPressedMask,
                            virtualDdrPad = virtualDdrPad,
                            controlScheme = activeScheme,
                        )
                    previousControlBytes = currentControlBytes
                  } catch (exception: IOException) {
                    logger.error(exception) {
                      "Failed writing virtual gamepad event to ${virtualDdrPad.identity.name}; stopping pad loop"
                    }
                    break
                  }
                }
              }
            }
          }
        } finally {
          activeInboundEndpoints.remove(ddrPadHandle)
        }
      }
    }
  }
}

/**
 * Reads the next non-empty USB interrupt packet from [endpointNumber], pacing naturally on the USB
 * host controller's 1 ms interrupt frame (`bInterval = 1`) without artificial sleep delays.
 *
 * Uses a bounded [timeoutMs] so pads in HID idle mode (reporting only on button changes) periodically
 * yield to check coroutine cancellation during shutdown.
 *
 * @return The next [DdrPadInputProcessor.ControlBytes] report, or `null` if the device disconnected,
 *   encountered a USB error, or the coroutine was cancelled.
 */
internal suspend fun readNextControlBytesOrNull(
    ddrPadHandle: UsbDevice,
    endpointNumber: Int,
    timeoutMs: Int = USB_INTERRUPT_READ_TIMEOUT_MS,
    isInitialRead: Boolean = false,
): DdrPadInputProcessor.ControlBytes? {
  val coroutineCtx = currentCoroutineContext()
  while (coroutineCtx.isActive) {
    val rawBytes =
        try {
          ddrPadHandle.transferIn(endpointNumber, timeoutMs)
        } catch (_: UsbTimeoutException) {
          coroutineCtx.ensureActive()
          continue
        } catch (exception: UsbException) {
          if (!coroutineCtx.isActive || shuttingDown.get()) {
            logger.debug(exception) {
              "USB read aborted during shutdown on ${ddrPadHandle.debugIdentifierString()}"
            }
          } else if (isInitialRead) {
            logger.error(exception) {
              "Failed first attempt to read control bytes on ${ddrPadHandle.debugIdentifierString()}! Maybe this isn't a DDRPad?"
            }
          } else {
            logger.info {
              "USB read ended on ${ddrPadHandle.debugIdentifierString()}: ${exception.message}"
            }
            logger.debug(exception) {
              "If the DDRPad was unplugged, this is intended. Otherwise, something went wrong."
            }
          }
          return null
        }

    if (rawBytes.isEmpty()) {
      // Zero-length USB packets carry no HID payload; await the next interrupt frame.
      continue
    }

    return rawBytes.toControlBytes()
  }
  return null
}

/**
 * Zero-allocation hot-path handler that decodes [currentControlBytes] into an unboxed
 * [ButtonStateMask] and emits all button presses/releases in one atomic `SYN_REPORT` frame.
 */
internal fun handleInputChangeMask(
    currentControlBytes: DdrPadInputProcessor.ControlBytes,
    previouslyPressedMask: ButtonStateMask,
    virtualDdrPad: VirtualDdrPad,
    controlScheme: ControlScheme,
): ButtonStateMask {
  val currentlyPressedMask = currentControlBytes.getPressedButtonsMask(controlScheme)
  applyButtonMaskTransitions(currentlyPressedMask, previouslyPressedMask, virtualDdrPad)
  return currentlyPressedMask
}

/**
 * Emits all newly pressed and newly released buttons in [currentlyPressedMask] vs
 * [previouslyPressedMask], flushing them together with a single [VirtualDdrPad.sync] (`SYN_REPORT`)
 * so simultaneous jumps register on the exact same `evdev` timestamp.
 */
internal fun applyButtonMaskTransitions(
    currentlyPressedMask: ButtonStateMask,
    previouslyPressedMask: ButtonStateMask,
    virtualDdrPad: VirtualDdrPad,
) {
  val newlyPressed = currentlyPressedMask.newlyPressedFrom(previouslyPressedMask)
  val newlyReleased = currentlyPressedMask.newlyReleasedFrom(previouslyPressedMask)

  if (newlyPressed.isEmpty && newlyReleased.isEmpty) {
    return
  }

  logger.debug {
    "[${virtualDdrPad.identity.name}] Newly pressed: $newlyPressed, Newly released: $newlyReleased"
  }

  newlyPressed.forEachButton { button ->
    virtualDdrPad.emitKeyChange(button.toEventCode(), pressed = true)
  }

  newlyReleased.forEachButton { button ->
    virtualDdrPad.emitKeyChange(button.toEventCode(), pressed = false)
  }

  virtualDdrPad.sync()
}

/** Set-based convenience wrapper around [handleInputChangeMask] for callers/tests using [Set]. */
internal fun handleInputChange(
    currentControlBytes: DdrPadInputProcessor.ControlBytes,
    previouslyPressedButtons: Set<DdrPadButton>,
    virtualDdrPad: VirtualDdrPad,
    controlScheme: ControlScheme,
): Set<DdrPadButton> =
    handleInputChangeMask(
            currentControlBytes = currentControlBytes,
            previouslyPressedMask = ButtonStateMask.fromSet(previouslyPressedButtons),
            virtualDdrPad = virtualDdrPad,
            controlScheme = controlScheme,
        )
        .toButtonSet()

/**
 * Executes a block of code within the context of a virtual DDRPad controller.
 *
 * This manages the lifecycle of the virtual device with per-slot unique identifiers (`name`,
 * `product`, `version`, `BUS_VIRTUAL`, and `UI_SET_PHYS`) so multiple connected pads don't collide
 * in Steam Input or leave dangling virtual controllers on disconnect.
 */
private inline fun virtualControllerContext(
    slotNumber: Int,
    sourceDeviceId: String,
    block: (virtualDdrPad: VirtualDdrPad) -> Unit,
) {
  val identity = VirtualControllerIdentity.forSlot(slotNumber, sourceDeviceId)
  val virtualDdrPad = UInputVirtualDdrPad(identity)

  try {
    virtualDdrPad.open()
    logger.info {
      "Opened virtual gamepad '${identity.name}' (product=0x${identity.productId.toUShort().toString(16).padStart(4, '0')}, phys=${identity.phys})"
    }
  } catch (exception: IOException) {
    logger.error(exception) { "Failed to open virtual gamepad '${identity.name}'!" }
    return
  }

  try {
    block(virtualDdrPad)
  } finally {
    try {
      virtualDdrPad.close()
    } catch (exception: IOException) {
      logger.error(exception) {
        "Failed to close virtual gamepad '${identity.name}'. The virtual device may remain registered until exit."
      }
    }
  }
}

/**
 * Executes a block of code within the context of a claimed USB interface.
 *
 * Safely handles rapid unplugs where `java-does-usb`'s background `udev` monitor closes the
 * [UsbDevice] before `releaseInterface` runs (throwing base [UsbException]) or where the kernel
 * returns `ENODEV` (`19`).
 */
internal inline fun interfaceContext(
    usbDeviceHandle: UsbDevice,
    interfaceNumber: Int,
    block: () -> Unit,
) {
  usbDeviceHandle.claimInterface(interfaceNumber)
  try {
    block()
  } finally {
    if (usbDeviceHandle.isOpened) {
      try {
        usbDeviceHandle.releaseInterface(interfaceNumber)
      } catch (exception: LinuxUsbException) {
        if (exception.errorCode != ENODEV_ERROR_CODE) {
          logger.warn(exception) {
            "Failed to release USB interface $interfaceNumber on ${usbDeviceHandle.debugIdentifierString()}"
          }
        }
      } catch (exception: UsbException) {
        logger.debug(exception) {
          "USB device closed concurrently while releasing interface $interfaceNumber on ${usbDeviceHandle.debugIdentifierString()}"
        }
      }
    }
  }
}

/**
 * Executes a block of code within the context of an opened USB device.
 *
 * This manages the lifecycle of USB communication so we don't leak file descriptors.
 */
internal inline fun deviceCommunicationContext(usbDeviceHandle: UsbDevice, block: () -> Unit) {
  usbDeviceHandle.open()
  try {
    block()
  } finally {
    try {
      usbDeviceHandle.close()
    } catch (exception: UsbException) {
      logger.debug(exception) {
        "Error while closing USB device ${usbDeviceHandle.debugIdentifierString()}"
      }
    }
  }
}

/**
 * Executes a block of code within a custom driver context, detaching and reattaching standard
 * drivers.
 *
 * Our driver exists because the standard driver is insufficient. However, out of respect, we should
 * return things to how they were before we executed whenever the device is still closed cleanly.
 */
internal inline fun customDriverContext(usbDeviceHandle: UsbDevice, block: () -> Unit) {
  usbDeviceHandle.detachStandardDrivers()
  try {
    block()
  } finally {
    if (!usbDeviceHandle.isOpened) {
      try {
        usbDeviceHandle.attachStandardDrivers()
      } catch (exception: UsbException) {
        logger.debug(exception) {
          "Error while restoring standard driver flag on ${usbDeviceHandle.debugIdentifierString()}"
        }
      }
    }
  }
}

/**
 * Extracts a stable OS-level device key from [UsbDevice] (e.g. `/dev/bus/usb/002/003` on Linux).
 *
 * DDRPads report `SerialNumber=0` (`serialNumber == null`), so we parse the `ID:` suffix exposed by
 * `JavaDoesUSB`'s `UsbDeviceImpl.toString()` and fall back to serial/identity hash if absent.
 */
internal fun UsbDevice.sourceDeviceKey(): String {
  val rawToString = toString()
  val idFromToString = rawToString.substringAfterLast(", ID: ", missingDelimiterValue = "").trim()
  if (idFromToString.isNotEmpty()) {
    return idFromToString
  }
  return serialNumber ?: "usb-${Integer.toHexString(System.identityHashCode(this))}"
}

/** Returns a distinct human-readable identifier for logging a [UsbDevice]. */
internal fun UsbDevice.debugIdentifierString(): String {
  val serialPart = serialNumber?.let { ", serial=$it" } ?: ""
  return "<id=${sourceDeviceKey()}$serialPart>"
}
