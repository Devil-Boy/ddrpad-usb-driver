package `in`.kerv.ddrpad.usbdriver

/** Parsed command-line configuration for the DDRPad USB driver daemon. */
data class DriverCliConfig(
    val debugLogging: Boolean = false,
    val dumpRawReports: Boolean = false,
    val claimAllPs3Devices: Boolean = false,
    val showHelp: Boolean = false,
    val showVersion: Boolean = false,
) {
  companion object {
    const val DRIVER_VERSION = "1.0.0"

    val USAGE_TEXT: String =
        """
        Usage: ddrpad-usb-driver [OPTIONS]

        User-space Linux USB driver for DDRPad.com dance pads (054c:0268).

        Options:
          -d, --debug           Enable verbose DEBUG logging
              --dump-raw        Log raw hex/binary USB input reports whenever bytes change
              --claim-all-ps3   Claim all 054c:0268 devices even if hid-sony already created
                                a working kernel input node (genuine DualShock 3 / Sixaxis)
          -v, --version         Print driver version and exit
          -h, --help            Show this help message and exit
        """
            .trimIndent()

    /**
     * Parses CLI arguments into a [DriverCliConfig].
     *
     * @throws IllegalArgumentException if an unknown flag is provided.
     */
    fun parse(args: Array<String>): DriverCliConfig {
      var debug = false
      var dumpRaw = false
      var claimAllPs3 = false
      var help = false
      var version = false

      for (arg in args) {
        when (arg) {
          "-d",
          "--debug" -> debug = true
          "--dump-raw" -> dumpRaw = true
          "--claim-all-ps3" -> claimAllPs3 = true
          "-h",
          "--help" -> help = true
          "-v",
          "--version" -> version = true
          else ->
              throw IllegalArgumentException(
                  "Unknown option: '$arg'. Run with --help to see supported options."
              )
        }
      }

      return DriverCliConfig(
          debugLogging = debug,
          dumpRawReports = dumpRaw,
          claimAllPs3Devices = claimAllPs3,
          showHelp = help,
          showVersion = version,
      )
    }
  }
}
