package `in`.kerv.ddrpad.usbdriver

import `in`.kerv.ddrpad.usbdriver.DdrPadInputProcessor.ControlScheme
import `in`.kerv.ddrpad.usbdriver.DdrPadInputProcessor.DdrPadButton
import `in`.kerv.ddrpad.usbdriver.DdrPadInputProcessor.toControlBytes
import `in`.kerv.ddrpad.usbdriver.VirtualDdrPadMappings.toEventCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalUnsignedTypes::class)
class DdrPadInputProcessorTest {

  @Test
  fun `all buttons have distinct signatures and virtual event mappings`() {
    assertEquals(DdrPadButton.entries.size, DdrPadInputProcessor.controlSchemeA.size)
    assertEquals(
        DdrPadButton.entries.size,
        DdrPadInputProcessor.controlSchemeA.values.toSet().size,
        "controlSchemeA must give each button a distinct (byteIndex, bitMask)",
    )

    assertEquals(DdrPadButton.entries.size, DdrPadInputProcessor.controlSchemeB.size)
    assertEquals(
        DdrPadButton.entries.size,
        DdrPadInputProcessor.controlSchemeB.values.toSet().size,
        "controlSchemeB must give each button a distinct (byteIndex, bitMask)",
    )

    val mappedCodes = DdrPadButton.entries.map { it.toEventCode() }
    assertEquals(
        DdrPadButton.entries.size,
        mappedCodes.toSet().size,
        "Every DdrPadButton must map to a distinct non-null EventCode",
    )
  }

  @Test
  fun `resolves and parses 8-byte generic HID reports under Scheme A`() {
    for (expectedButton in DdrPadButton.entries) {
      val report = ByteArray(8)
      val sig = DdrPadInputProcessor.controlSchemeA.getValue(expectedButton)
      report[sig.byteIndex] = sig.bitMask.toByte()

      val controlBytes = report.toControlBytes()
      assertEquals(ControlScheme.SCHEME_A, controlBytes.resolveControlScheme())
      assertEquals(setOf(expectedButton), controlBytes.getPressedButtons())
    }
  }

  @Test
  fun `resolves and parses 49-byte and 64-byte PS3 Sixaxis HID reports under Scheme B`() {
    for (packetSize in listOf(49, 64)) {
      for (expectedButton in DdrPadButton.entries) {
        val report = ByteArray(packetSize)
        report[0] = 0x01 // Standard PS3 Sixaxis input Report ID
        val sig = DdrPadInputProcessor.controlSchemeB.getValue(expectedButton)
        report[sig.byteIndex] = sig.bitMask.toByte()

        val controlBytes = report.toControlBytes()
        assertEquals(ControlScheme.SCHEME_B, controlBytes.resolveControlScheme())
        assertEquals(
            setOf(expectedButton),
            controlBytes.getPressedButtons(),
            "Failed decoding $expectedButton in $packetSize-byte Scheme B report",
        )
      }
    }
  }

  @Test
  fun `falls back to Scheme B for non-standard length reports prefixed with PS3 Report ID 0x01`() {
    val report = ByteArray(19)
    report[0] = 0x01
    // Simultaneous LEFT + RIGHT jump + START under Scheme B
    report[2] = (0b10000000 or 0b00100000 or 0b00001000).toByte()

    val controlBytes = report.toControlBytes()
    assertEquals(ControlScheme.SCHEME_B, controlBytes.resolveControlScheme())
    assertEquals(
        setOf(DdrPadButton.LEFT, DdrPadButton.RIGHT, DdrPadButton.START),
        controlBytes.getPressedButtons(),
    )
  }

  @Test
  fun `handles unrecognized report lengths gracefully without AssertionError`() {
    val shortReport = byteArrayOf(0x01, 0x00, 0x10).toControlBytes()
    assertNull(shortReport.resolveControlScheme())
    assertTrue(shortReport.toString().contains("<unrecognized>"))

    val unknownTwelveByteReport = ByteArray(12) { 0x02 }.toControlBytes()
    assertNull(unknownTwelveByteReport.resolveControlScheme())
    assertFailsWith<IllegalArgumentException> { unknownTwelveByteReport.getPressedButtons() }
  }

  @Test
  fun `toControlBytes wraps ByteArray without copying and ButtonStateMask diffs transitions accurately`() {
    val raw = ByteArray(8)
    val wrapped = raw.toControlBytes()
    assertTrue(raw === wrapped.bytes, "ControlBytes must wrap the underlying ByteArray without copying")

    val mask1 =
        DdrPadInputProcessor.ButtonStateMask.of(
            DdrPadButton.LEFT,
            DdrPadButton.RIGHT,
        )
    val mask2 =
        DdrPadInputProcessor.ButtonStateMask.of(
            DdrPadButton.RIGHT,
            DdrPadButton.UP,
            DdrPadButton.DOWN,
        )

    assertTrue(DdrPadButton.LEFT in mask1)
    assertEquals(
        setOf(DdrPadButton.UP, DdrPadButton.DOWN),
        mask2.newlyPressedFrom(mask1).toButtonSet(),
    )
    assertEquals(
        setOf(DdrPadButton.LEFT),
        mask2.newlyReleasedFrom(mask1).toButtonSet(),
    )
  }
}
