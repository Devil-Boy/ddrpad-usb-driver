package `in`.kerv.ddrpad.usbdriver

import `in`.kerv.ddrpad.usbdriver.DdrPadInputProcessor.ControlScheme
import `in`.kerv.ddrpad.usbdriver.DdrPadInputProcessor.DdrPadButton
import `in`.kerv.ddrpad.usbdriver.DdrPadInputProcessor.toControlBytes
import `in`.kerv.ddrpad.usbdriver.VirtualDdrPadMappings.toEventCode
import io.github.oshai.kotlinlogging.KotlinLogging
import java.io.IOException
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import net.codecrete.usb.Usb
import net.codecrete.usb.UsbDevice
import net.codecrete.usb.UsbDirection
import net.codecrete.usb.UsbException
import net.codecrete.usb.linux.LinuxUsbException

private const val ENODEV_ERROR_CODE = 19

private data class PendingDdrPad(val device: UsbDevice, val slotNumber: Int)

private val unhandledDdrPads = Channel<PendingDdrPad>(Channel.UNLIMITED)
private val slotRegistry = DdrPadSlotRegistry<UsbDevice>()

private val logger = KotlinLogging.logger {}

/** Main entry point for the DDRPad USB driver. */
@OptIn(ExperimentalUnsignedTypes::class)
fun main() = runBlocking {
  // Register the hotplug callback before enumerating existing devices so no plug-in event can slip
  // between the initial scan and listener registration; slotRegistry deduplicates any overlap.
  listenForAndCollectNewlyConnectedDdrPads()
  collectAnyAlreadyConnectedDdrPads()

  logger.info { "DDRPad USB driver started; waiting for DDRPad devices..." }

  supervisorScope {
    for (pendingDdrPad in unhandledDdrPads) {
      val (unhandledDdrPad, slotNumber) = pendingDdrPad
      logger.info {
        "Assigned slot #$slotNumber to USB device ${unhandledDdrPad.debugIdentifierString()}"
      }
      launch(Dispatchers.IO) {
        try {
          logger.debug {
            "Dispatched coroutine for slot #$slotNumber (${unhandledDdrPad.debugIdentifierString()})"
          }
          continuouslyMapDdrPadInputsToVirtualGamepad(unhandledDdrPad, slotNumber)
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

private fun collectAnyAlreadyConnectedDdrPads() {
  for (ddrPad in Usb.findDevices(DdrPadUsbIds::matches)) {
    enqueueDdrPadIfUnhandled(ddrPad)
  }
}

/** Sets up a listener to collect newly connected DDRPads. */
private fun listenForAndCollectNewlyConnectedDdrPads() {
  Usb.setOnDeviceConnected { device ->
    if (DdrPadUsbIds.matches(device)) {
      enqueueDdrPadIfUnhandled(device)
    }
  }
}

private fun enqueueDdrPadIfUnhandled(ddrPad: UsbDevice) {
  val slotNumber =
      slotRegistry.tryAcquireSlot(ddrPad)
          ?: run {
            logger.debug {
              "Ignoring duplicate registration for already-active DDRPad ${ddrPad.debugIdentifierString()}"
            }
            return
          }

  val result = unhandledDdrPads.trySend(PendingDdrPad(ddrPad, slotNumber))
  if (result.isFailure) {
    slotRegistry.releaseSlot(ddrPad)
    logger.error {
      "Failed to enqueue DDRPad ${ddrPad.debugIdentifierString()} for slot #$slotNumber"
    }
  }
}

/**
 * Continuously maps inputs from a physical DDRPad to a virtual gamepad.
 *
 * This function handles the entire lifecycle of a single DDRPad device, from claiming its interface
 * to continuously reading its input and translating it into virtual gamepad events. It also manages
 * error handling and resource cleanup for the device.
 *
 * @param ddrPadHandle The [UsbDevice] representing the physical DDRPad.
 * @param slotNumber The 1-based controller slot assigned to this DDRPad.
 */
@OptIn(ExperimentalUnsignedTypes::class)
private suspend fun continuouslyMapDdrPadInputsToVirtualGamepad(
    ddrPadHandle: UsbDevice,
    slotNumber: Int,
) {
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
        virtualControllerContext(slotNumber, ddrPadHandle.sourceDeviceKey()) { virtualDdrPad ->
          var previousControlBytes =
              try {
                ddrPadHandle.transferIn(usbInboundEndpointNumber).toControlBytes()
              } catch (exception: UsbException) {
                logger.error(exception) {
                  "Failed first attempt to read the control bytes on ${ddrPadHandle.debugIdentifierString()}! Maybe this isn't a DDRPad?"
                }
                return@virtualControllerContext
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

          var previouslyPressedButtons = previousControlBytes.getPressedButtons(activeScheme)
          // Emit any buttons that were already held down when the first packet arrived.
          if (previouslyPressedButtons.isNotEmpty()) {
            try {
              applyButtonTransitions(
                  currentlyPressedButtons = previouslyPressedButtons,
                  previouslyPressedButtons = emptySet(),
                  virtualDdrPad = virtualDdrPad,
              )
            } catch (exception: IOException) {
              logger.error(exception) {
                "Failed to emit initial button state to ${virtualDdrPad.identity.name}"
              }
              return@virtualControllerContext
            }
          }

          while (true) {
            val currentControlBytes =
                try {
                  ddrPadHandle.transferIn(usbInboundEndpointNumber).toControlBytes()
                } catch (exception: UsbException) {
                  logger.info {
                    "USB read ended for ${virtualDdrPad.identity.name} (${ddrPadHandle.debugIdentifierString()}): ${exception.message}"
                  }
                  logger.debug(exception) {
                    "If the DDRPad was unplugged, this is intended. Otherwise, something went wrong."
                  }
                  break
                }

            // Used to discover the dance pad raw input values
            // logger.debug { currentControlBytes }

            if (currentControlBytes.changedFrom(previousControlBytes)) {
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
                  previouslyPressedButtons =
                      handleInputChange(
                          currentControlBytes = currentControlBytes,
                          previouslyPressedButtons = previouslyPressedButtons,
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

            // This is just an arbitrarily low value right now. We can probably go lower before
            // failing reads, but this works fine based on my limited testing. (A better DDR player
            // can correct me.)
            delay(2.milliseconds)
          }
        }
      }
    }
  }
}

/**
 * Handles changes in the DDRPad input, pressing or releasing virtual keys accordingly.
 *
 * @param currentControlBytes The current state of the DDRPad control bytes.
 * @param previouslyPressedButtons The buttons pressed as of the last processed packet.
 * @param virtualDdrPad The virtual input device representing the DDRPad.
 * @param controlScheme The [ControlScheme] describing [currentControlBytes].
 * @return The updated set of currently pressed [DdrPadButton]s.
 */
internal fun handleInputChange(
    currentControlBytes: DdrPadInputProcessor.ControlBytes,
    previouslyPressedButtons: Set<DdrPadButton>,
    virtualDdrPad: VirtualDdrPad,
    controlScheme: ControlScheme,
): Set<DdrPadButton> {
  val currentlyPressedButtons = currentControlBytes.getPressedButtons(controlScheme)
  applyButtonTransitions(currentlyPressedButtons, previouslyPressedButtons, virtualDdrPad)
  return currentlyPressedButtons
}

internal fun applyButtonTransitions(
    currentlyPressedButtons: Set<DdrPadButton>,
    previouslyPressedButtons: Set<DdrPadButton>,
    virtualDdrPad: VirtualDdrPad,
) {
  val newlyPressedButtons = currentlyPressedButtons subtract previouslyPressedButtons
  val newlyReleasedButtons = previouslyPressedButtons subtract currentlyPressedButtons

  if (newlyPressedButtons.isEmpty() && newlyReleasedButtons.isEmpty()) {
    return
  }

  logger.debug {
    "[${virtualDdrPad.identity.name}] Newly pressed: $newlyPressedButtons, Newly released: $newlyReleasedButtons"
  }

  for (newlyPressedButton in newlyPressedButtons) {
    virtualDdrPad.pressKey(newlyPressedButton.toEventCode())
  }

  for (newlyReleasedButton in newlyReleasedButtons) {
    virtualDdrPad.releaseKey(newlyReleasedButton.toEventCode())
  }
}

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
