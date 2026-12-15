package `in`.kerv.ddrpad.usbdriver

@OptIn(ExperimentalUnsignedTypes::class)
object DdrPadInputProcessor {

  /** Converts a raw byte array received from the DDRPad USB device into a [ControlBytes] object. */
  fun ByteArray.toControlBytes() = ControlBytes(this.toUByteArray())

  /**
   * A value class representing the raw input report bytes received from the DDRPad. These bytes
   * encode the state of the buttons according to the active [ControlScheme].
   *
   * Using a value class helps us avoid initializing a new wrapper object on the heap while also
   * allowing us to code object-orientedly.
   */
  @JvmInline
  value class ControlBytes(val bytes: UByteArray) {

    /**
     * Resolves the [ControlScheme] matching this input report, or `null` if unrecognized.
     */
    fun resolveControlScheme(): ControlScheme? = DdrPadInputProcessor.resolveControlScheme(bytes)

    /**
     * Returns a set of [DdrPadButton]s that are currently pressed, based on the control bytes.
     *
     * @param scheme Optional pre-resolved [ControlScheme] to avoid re-detecting on every packet.
     * @return A [Set] of [DdrPadButton]s that are pressed.
     */
    fun getPressedButtons(scheme: ControlScheme? = resolveControlScheme()): Set<DdrPadButton> {
      requireNotNull(scheme) {
        "Unrecognized DDRPad control report (${bytes.size} bytes: ${toHexString()})"
      }

      return scheme.signatures
          .filterValues { signature ->
            signature.byteIndex < bytes.size &&
                (bytes[signature.byteIndex] and signature.bitMask) != 0.toUByte()
          }
          .keys
    }

    /**
     * Checks if the button states represented by this [ControlBytes] object are different from
     * another [ControlBytes] object.
     *
     * This is how we efficiently detect changes.
     *
     * @param other The other [ControlBytes] object to compare against.
     * @return `true` if the button states are different, `false` otherwise.
     */
    fun changedFrom(other: ControlBytes) = !bytes.contentEquals(other.bytes)

    /** Formats the raw bytes as space-separated two-digit hex values for diagnostics. */
    fun toHexString(): String = bytes.joinToString(" ") { it.toInt().toString(16).padStart(2, '0') }

    /**
     * Returns a string representation of the currently pressed buttons for debugging/development
     * purposes.
     */
    override fun toString(): String {
      val scheme = resolveControlScheme()
      val parsed = scheme?.let { getPressedButtons(it).toString() } ?: "<unrecognized>"
      return "Raw: ${bytes.size}[${bytes.toBinaryStrings()}], Parsed: $parsed"
    }

    private fun UByteArray.toBinaryStrings() =
        this.joinToString { it.toString(2).padStart(8, '0') }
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
    SELECT,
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
  private val PS3_INPUT_REPORT_ID: UByte = 0x01u

  /** Recognized input report formats emitted by DDRPad controller boards. */
  enum class ControlScheme(
      val displayName: String,
      val signatures: Map<DdrPadButton, ControlSignature>,
  ) {
    SCHEME_A("Scheme A (8-byte generic HID)", controlSchemeA),
    SCHEME_B("Scheme B (PS3 Sixaxis HID)", controlSchemeB),
  }

  /**
   * Determines which [ControlScheme] corresponds to a raw USB input report.
   *
   * Third-party PS3/PC dance pad controller chips switch between an 8-byte generic PC HID report
   * ([ControlScheme.SCHEME_A]) and a PS3 Sixaxis HID input report ([ControlScheme.SCHEME_B],
   * standard 49 bytes or 64-byte full USB packet, or shorter vendor variants prefixed with PS3
   * Report ID `0x01`).
   */
  fun resolveControlScheme(bytes: UByteArray): ControlScheme? =
      when {
        bytes.size == GENERIC_HID_REPORT_SIZE -> ControlScheme.SCHEME_A
        bytes.size == PS3_SIXAXIS_REPORT_SIZE || bytes.size == PS3_FULL_PACKET_REPORT_SIZE ->
            ControlScheme.SCHEME_B
        bytes.size >= PS3_MIN_BUTTON_REPORT_SIZE && bytes[0] == PS3_INPUT_REPORT_ID ->
            ControlScheme.SCHEME_B
        else -> null
      }
}
