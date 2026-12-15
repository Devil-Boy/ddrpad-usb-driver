package `in`.kerv.ddrpad.usbdriver

import com.sun.jna.Structure
import `in`.kerv.ddrpad.usbdriver.DdrPadInputProcessor.ButtonStateMask
import `in`.kerv.ddrpad.usbdriver.DdrPadInputProcessor.DdrPadButton
import `in`.kerv.ddrpad.usbdriver.VirtualDdrPadMappings.toEventCode
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import net.codecrete.usb.UsbDevice
import net.codecrete.usb.UsbDirection
import net.codecrete.usb.UsbException
import net.codecrete.usb.UsbTimeoutException
import uk.co.bithatch.linuxio.EventCode

class InputPrecisionAndShutdownTest {

  @Test
  fun `UInputVirtualDdrPad batches simultaneous jump keys into one SYN_REPORT frame`() {
    val emittedEvents = mutableListOf<Triple<Short, Short, Int>>()
    val fakeBackend =
        object : UInputBackend {
          override fun open(path: String, flags: Int): Int = 7

          override fun close(fd: Int): Int = 0

          override fun ioctl(fd: Int, cmd: Int): Int = 0

          override fun ioctl(fd: Int, cmd: Int, value: Int): Int = 0

          override fun ioctl(fd: Int, cmd: Int, bytes: ByteArray): Int = 0

          override fun ioctl(fd: Int, cmd: Int, struct: Structure): Int = 0

          override fun writeEvent(fd: Int, type: Short, code: Short, value: Int): Boolean {
            emittedEvents += Triple(type, code, value)
            return true
          }

          override fun lastError(): Int = 0
        }

    val pad =
        UInputVirtualDdrPad(
            identity = VirtualControllerIdentity.forSlot(1, "/dev/bus/usb/001/002"),
            backend = fakeBackend,
        )
    pad.open()

    // Simultaneous 4-panel quad press -> 4 EV_KEY=1 writes + 1 SYN_REPORT write (5 total, not 8)
    val quadMask =
        ButtonStateMask.of(
            DdrPadButton.UP,
            DdrPadButton.DOWN,
            DdrPadButton.LEFT,
            DdrPadButton.RIGHT,
        )
    applyButtonMaskTransitions(quadMask, ButtonStateMask.NONE, pad)

    assertEquals(
        listOf(
            Triple(
                DdrPadButton.UP.toEventCode().typeCode().toShort(),
                DdrPadButton.UP.toEventCode().code().toShort(),
                1,
            ),
            Triple(
                DdrPadButton.DOWN.toEventCode().typeCode().toShort(),
                DdrPadButton.DOWN.toEventCode().code().toShort(),
                1,
            ),
            Triple(
                DdrPadButton.LEFT.toEventCode().typeCode().toShort(),
                DdrPadButton.LEFT.toEventCode().code().toShort(),
                1,
            ),
            Triple(
                DdrPadButton.RIGHT.toEventCode().typeCode().toShort(),
                DdrPadButton.RIGHT.toEventCode().code().toShort(),
                1,
            ),
            Triple(
                EventCode.SYN_REPORT.typeCode().toShort(),
                EventCode.SYN_REPORT.code().toShort(),
                0,
            ),
        ),
        emittedEvents,
    )

    // Identical state produces zero writes
    emittedEvents.clear()
    applyButtonMaskTransitions(quadMask, quadMask, pad)
    assertTrue(emittedEvents.isEmpty())

    // Cleanly release before close so close() needs no extra release writes
    applyButtonMaskTransitions(ButtonStateMask.NONE, quadMask, pad)
    assertEquals(5, emittedEvents.size)
    pad.close()
  }

  @Test
  fun `readNextControlBytesOrNull retries across HID idle timeouts and skips zero-length packets`() =
      runBlocking {
        val callCount = AtomicInteger(0)
        val expectedPacket = ByteArray(8).apply { this[2] = 0b00000001 }

        val usbStub =
            Proxy.newProxyInstance(
                UsbDevice::class.java.classLoader,
                arrayOf(UsbDevice::class.java),
            ) { proxy, method, args ->
              when (method.name) {
                "transferIn" -> {
                  assertEquals(1, args[0])
                  assertEquals(25, args[1])
                  when (callCount.incrementAndGet()) {
                    1,
                    2 -> throw UsbTimeoutException("idle timeout")
                    3 -> ByteArray(0) // Zero-length USB packet
                    else -> expectedPacket
                  }
                }
                "getSerialNumber" -> null
                "toString" -> "VID: 0x054c, PID: 0x0268, serial: null, ID: /dev/bus/usb/001/003"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                else -> error("Unexpected call: ${method.name}")
              }
            } as UsbDevice

        val result = readNextControlBytesOrNull(usbStub, endpointNumber = 1, timeoutMs = 25)
        assertNotNull(result)
        assertTrue(expectedPacket === result.bytes)
        assertEquals(4, callCount.get())
      }

  @Test
  fun `readNextControlBytesOrNull exits promptly when cancelled during idle timeout`() =
      runBlocking {
        val enteredTransfer = CompletableDeferred<Unit>()

        val usbStub =
            Proxy.newProxyInstance(
                UsbDevice::class.java.classLoader,
                arrayOf(UsbDevice::class.java),
            ) { proxy, method, args ->
              when (method.name) {
                "transferIn" -> {
                  enteredTransfer.complete(Unit)
                  Thread.sleep(10)
                  throw UsbTimeoutException("idle timeout")
                }
                "getSerialNumber" -> null
                "toString" -> "VID: 0x054c, PID: 0x0268, serial: null, ID: /dev/bus/usb/001/004"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                else -> error("Unexpected call: ${method.name}")
              }
            } as UsbDevice

        var caughtCancellation = false
        val readerJob =
            launch(Dispatchers.IO) {
              try {
                readNextControlBytesOrNull(usbStub, endpointNumber = 1, timeoutMs = 10)
              } catch (_: CancellationException) {
                caughtCancellation = true
                throw CancellationException("cancelled")
              }
            }

        enteredTransfer.await()
        readerJob.cancel()
        readerJob.join()
        assertTrue(caughtCancellation)
      }

  @OptIn(DelicateCoroutinesApi::class)
  @Test
  fun `initiateGracefulShutdown aborts active endpoints, detaches hotplug, and cancels driver job`() =
      runBlocking {
        val abortedLatch = CountDownLatch(1)
        val abortedEndpoints = mutableListOf<Pair<UsbDirection, Int>>()
        val hotplugDetached = AtomicInteger(0)
        val shutdownFlag = AtomicBoolean(false)
        val channel = Channel<Unit>(Channel.UNLIMITED)

        val usbStub =
            Proxy.newProxyInstance(
                UsbDevice::class.java.classLoader,
                arrayOf(UsbDevice::class.java),
            ) { proxy, method, args ->
              when (method.name) {
                "isOpened" -> true
                "abortTransfers" -> {
                  abortedEndpoints += (args[0] as UsbDirection) to (args[1] as Int)
                  abortedLatch.countDown()
                  Unit
                }
                "transferIn" -> {
                  // Block until abortTransfers wakes us up, simulating an in-flight USB read
                  abortedLatch.await(2, TimeUnit.SECONDS)
                  throw UsbException("transfer aborted")
                }
                "getSerialNumber" -> null
                "toString" -> "VID: 0x054c, PID: 0x0268, serial: null, ID: /dev/bus/usb/001/005"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                else -> error("Unexpected call: ${method.name}")
              }
            } as UsbDevice

        val workerCleanedUp = AtomicBoolean(false)
        val workerStarted = CompletableDeferred<Unit>()

        val driverJob =
            launch(Dispatchers.IO) {
              try {
                workerStarted.complete(Unit)
                val packet = readNextControlBytesOrNull(usbStub, endpointNumber = 2, timeoutMs = 500)
                assertNull(packet)
                delay(500)
              } finally {
                workerCleanedUp.set(true)
              }
            }

        workerStarted.await()

        initiateGracefulShutdown(
            driverJob = driverJob,
            activeEndpoints = mapOf(usbStub to 2),
            shutdownFlag = shutdownFlag,
            channelToClose = channel,
            detachHotplugListener = { hotplugDetached.incrementAndGet() },
            joinTimeoutMs = 2_000L,
        )

        // Second invocation must be a no-op
        initiateGracefulShutdown(
            driverJob = driverJob,
            activeEndpoints = mapOf(usbStub to 2),
            shutdownFlag = shutdownFlag,
            channelToClose = channel,
            detachHotplugListener = { hotplugDetached.incrementAndGet() },
            joinTimeoutMs = 2_000L,
        )

        assertTrue(driverJob.isCompleted)
        assertTrue(workerCleanedUp.get(), "Worker finally cleanup must finish before shutdown returns")
        assertTrue(channel.isClosedForSend)
        assertEquals(1, hotplugDetached.get())
        assertEquals(listOf(UsbDirection.IN to 2), abortedEndpoints)
      }
}
