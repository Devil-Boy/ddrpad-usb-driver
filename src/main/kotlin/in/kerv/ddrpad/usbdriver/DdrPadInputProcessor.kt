package `in`.kerv.ddrpad.usbdriver

import java.util.EnumSet

@OptIn(ExperimentalUnsignedTypes::class)
object DdrPadInputProcessor {

  /**
   * Wraps a raw byte array received from the DDRPad USB device into a [ControlBytes] value class
   * with zero copying or heap allocation.
   */
  fun ByteArray.toControlBytes(): ControlBytes = ControlBytes(this)

  /** Zero-copy conversion from a [UByteArray] into [ControlBytes]. */
  fun UByteArray.toControlBytes(): ControlBytes = ControlBytes(this.asByteArray())

  /**
   * Unboxed 10-bit bitmask of currently pressed [DdrPadButton]s (`1 shl button.ordinal`), allowing
   * the 1000 Hz USB polling loop to decode and diff button transitions with zero heap allocations.
   */
  @JvmInline
  value class ButtonStateMask(val mask: Int) {
    val isEmpty: Boolean
      get() = mask == 0

    val isNotEmpty: Boolean
      get() = mask != 0

    operator fun contains(button: DdrPadButton): Boolean = (mask and button.stateBit) != 0

    /** Returns a mask of buttons pressed in `this` that were not pressed in [previous]. */
    fun newlyPressedFrom(previous: ButtonStateMask): ButtonStateMask =
        ButtonStateMask(mask and previous.mask.inv())

    /** Returns a mask of buttons pressed in [previous] that are no longer pressed in `this`. */
    fun newlyReleasedFrom(previous: ButtonStateMask): ButtonStateMask =
        ButtonStateMask(previous.mask and mask.inv())

    /** Iterates over each active [DdrPadButton] in ordinal order without allocating an iterator. */
    inline fun forEachButton(action: (DdrPadButton) -> Unit) {
      var remaining = mask
      while (remaining != 0) {
        val ordinal = Integer.numberOfTrailingZeros(remaining)
        action(DdrPadButton.ALL[ordinal])
        remaining = remaining and (remaining - 1)
      }
    }

    /** Materializes this bitmask into a [Set] of [DdrPadButton]s for logging or testing. */
    fun toButtonSet(): Set<DdrPadButton> {
      if (mask == 0) {
        return emptySet()
      }
      val buttons = EnumSet.noneOf(DdrPadButton::class.java)
      forEachButton { buttons.add(it) }
      return buttons
    }

    override fun toString(): String = toButtonSet().toString()

    companion object {
      val NONE = ButtonStateMask(0)

      fun of(vararg buttons: DdrPadButton): ButtonStateMask {
        var bits = 0
        for (button in buttons) {
          bits = bits or button.stateBit
        }
        return ButtonStateMask(bits)
      }

      fun fromSet(buttons: Set<DdrPadButton>): ButtonStateMask {
        var bits = 0
        for (button in buttons) {
          bits = bits or button.stateBit
        }
        return ButtonStateMask(bits)
      }
    }
  }

  /**
   * A value class representing the raw input report bytes received from the DDRPad. These bytes
   * encode the state of the buttons according to the active [ControlScheme].
   *
   * Wrapping [ByteArray] directly in a `@JvmInline value class` avoids both wrapper objects and
   * defensive array copies on each USB interrupt poll.
   */
  @JvmInline
  value class ControlBytes(val bytes: ByteArray) {

    /** Resolves the [ControlScheme] matching this input report, or `null` if unrecognized. */
    fun resolveControlScheme(): ControlScheme? = DdrPadInputProcessor.resolveControlScheme(bytes)

    /**
     * Decodes currently pressed buttons into an unboxed [ButtonStateMask] with zero heap
     * allocations.
     */
    fun getPressedButtonsMask(scheme: ControlScheme? = resolveControlScheme()): ButtonStateMask {
      requireNotNull(scheme) {
        "Unrecognized DDRPad control report (${bytes.size} bytes: ${toHexString()})"
      }

      var bits = 0
      val allButtons = DdrPadButton.ALL
      for (ordinal in allButtons.indices) {
        val signature = scheme.signatureForOrdinal(ordinal)
        if (signature.byteIndex < bytes.size &&
            (bytes[signature.byteIndex].toUByte() and signature.bitMask) != 0.toUByte()) {
          bits = bits or (1 shl ordinal)
        }
      }
      return ButtonStateMask(bits)
    }

    /**
     * Returns a set of [DdrPadButton]s that are currently pressed, based on the control bytes.
     *
     * @param scheme Optional pre-resolved [ControlScheme] to avoid re-detecting on every packet.
     * @return A [Set] of [DdrPadButton]s that are pressed.
     */
    fun getPressedButtons(scheme: ControlScheme? = resolveControlScheme()): Set<DdrPadButton> =
        getPressedButtonsMask(scheme).toButtonSet()

    /**
     * Checks if the raw report bytes represented by this [ControlBytes] object differ from [other].
     */
    fun changedFrom(other: ControlBytes): Boolean = !bytes.contentEquals(other.bytes)

    /** Formats the raw bytes as space-separated two-digit hex values for diagnostics. */
    fun toHexString(): String =
        bytes.joinToString(" ") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

    /**
     * Returns a string representation of the currently pressed buttons for debugging/development
     * purposes.
     */
    override fun toString(): String {
      val scheme = resolveControlScheme()
      val parsed = scheme?.let { getPressedButtons(it).toString() } ?: "<unrecognized>"
      return "Raw: ${bytes.size}[${bytes.toBinaryStrings()}], Parsed: $parsed"
    }

    private fun ByteArray.toBinaryStrings(): String =
        this.joinToString { (it.toInt() and 0xff).toString(2).padStart(8, '0') }
  }

  /** Represents the individual buttons on a DDRPad. */
  enum class DdrPadButton {
    UP,
    DOWN,
    LEFT,
    RIGHT,
    UP_LEFT,
    UP_RIGHT,
    DOWN_LEFT,
    DOWN_RIGHT,
    START,
    SELECT;

    /** Bit flag (`1 shl ordinal`) representing this button in [ButtonStateMask]. */
    val stateBit: Int = 1 shl ordinal

    companion object {
      val ALL: Array<DdrPadButton> = entries.toTypedArray()
    }
  }

  data class ControlSignature(val byteIndex: Int, val bitMask: UByte)

  val controlSchemeA =
      mapOf(
          DdrPadButton.UP to ControlSignature(2, 0b00000001.toUByte()),
          DdrPadButton.DOWN to ControlSignature(2, 0b00000010.toUByte()),
          DdrPadButton.LEFT to ControlSignature(2, 0b00000100.toUByte()),
          DdrPadButton.RIGHT to ControlSignature(2, 0b00001000.toUByte()),
          DdrPadButton.UP_LEFT to ControlSignature(4, 0b11111111.toUByte()),
          DdrPadButton.UP_RIGHT to ControlSignature(5, 0b11111111.toUByte()),
          DdrPadButton.DOWN_LEFT to ControlSignature(7, 0b11111111.toUByte()),
          DdrPadButton.DOWN_RIGHT to ControlSignature(6, 0b11111111.toUByte()),
          DdrPadButton.START to ControlSignature(2, 0b00010000.toUByte()),
          DdrPadButton.SELECT to ControlSignature(2, 0b00100000.toUByte()),
      )

  val controlSchemeB =
      mapOf(
          DdrPadButton.UP to ControlSignature(2, 0b00010000.toUByte()),
          DdrPadButton.DOWN to ControlSignature(2, 0b01000000.toUByte()),
          DdrPadButton.LEFT to ControlSignature(2, 0b10000000.toUByte()),
          DdrPadButton.RIGHT to ControlSignature(2, 0b00100000.toUByte()),
          DdrPadButton.UP_LEFT to ControlSignature(3, 0b00100000.toUByte()),
          DdrPadButton.UP_RIGHT to ControlSignature(3, 0b01000000.toUByte()),
          DdrPadButton.DOWN_LEFT to ControlSignature(3, 0b10000000.toUByte()),
          DdrPadButton.DOWN_RIGHT to ControlSignature(3, 0b00010000.toUByte()),
          DdrPadButton.START to ControlSignature(2, 0b00001000.toUByte()),
          DdrPadButton.SELECT to ControlSignature(2, 0b00000001.toUByte()),
      )

  private const val GENERIC_HID_REPORT_SIZE = 8
  private const val PS3_SIXAXIS_REPORT_SIZE = 49
  private const val PS3_FULL_PACKET_REPORT_SIZE = 64
  private const val PS3_MIN_BUTTON_REPORT_SIZE = 4
  private const val PS3_INPUT_REPORT_ID: Byte = 0x01

  /** Recognized input report formats emitted by DDRPad controller boards. */
  enum class ControlScheme(
      val displayName: String,
      val signatures: Map<DdrPadButton, ControlSignature>,
  ) {
    SCHEME_A("Scheme A (8-byte generic HID)", controlSchemeA),
    SCHEME_B("Scheme B (PS3 Sixaxis HID)", controlSchemeB);

    private val signaturesByOrdinal: Array<ControlSignature> =
        Array(DdrPadButton.ALL.size) { ordinal -> signatures.getValue(DdrPadButton.ALL[ordinal]) }

    internal fun signatureForOrdinal(ordinal: Int): ControlSignature = signaturesByOrdinal[ordinal]
  }

  /**
   * Determines which [ControlScheme] corresponds to a raw USB input report.
   *
   * Third-party PS3/PC dance pad controller chips switch between an 8-byte generic PC HID report
   * ([ControlScheme.SCHEME_A]) and a PS3 Sixaxis HID input report ([ControlScheme.SCHEME_B],
   * standard 49 bytes or 64-byte full USB packet, or shorter vendor variants prefixed with PS3
   * Report ID `0x01`).
   */
  fun resolveControlScheme(bytes: ByteArray): ControlScheme? =
      when {
        bytes.size == GENERIC_HID_REPORT_SIZE -> ControlScheme.SCHEME_A
        bytes.size == PS3_SIXAXIS_REPORT_SIZE || bytes.size == PS3_FULL_PACKET_REPORT_SIZE ->
            ControlScheme.SCHEME_B
        bytes.size >= PS3_MIN_BUTTON_REPORT_SIZE && bytes[0] == PS3_INPUT_REPORT_ID ->
            ControlScheme.SCHEME_B
        else -> null
      }

  /** Overload accepting [UByteArray] without copying. */
  fun resolveControlScheme(bytes: UByteArray): ControlScheme? =
      resolveControlScheme(bytes.asByteArray())
}
