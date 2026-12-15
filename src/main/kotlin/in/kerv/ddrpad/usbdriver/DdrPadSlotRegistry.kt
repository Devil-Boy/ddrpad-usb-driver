package `in`.kerv.ddrpad.usbdriver

/**
 * Thread-safe registry tracking currently active DDRPad devices and assigning each a unique,
 * deterministic 1-based controller slot (`1`, `2`, ...).
 *
 * This serves two purposes:
 * 1. Deduplicating devices across the initial USB scan and hotplug callbacks so we never launch two
 *    coroutines for the same physical DDRPad.
 * 2. Assigning distinct virtual controller identifiers per slot (and recycling freed slots when a
 *    pad is unplugged) so multiple pads do not collide in Steam Input / SDL.
 */
class DdrPadSlotRegistry<K : Any> {
  private val lock = Any()
  private val deviceToSlot = HashMap<K, Int>()
  private val occupiedSlots = HashSet<Int>()

  /**
   * Attempts to register [device] and allocate the lowest available 1-based slot number.
   *
   * @return The allocated slot number (`>= 1`), or `null` if [device] is already active.
   */
  fun tryAcquireSlot(device: K): Int? =
      synchronized(lock) {
        if (deviceToSlot.containsKey(device)) {
          return null
        }

        var candidateSlot = 1
        while (occupiedSlots.contains(candidateSlot)) {
          candidateSlot++
        }

        deviceToSlot[device] = candidateSlot
        occupiedSlots.add(candidateSlot)
        candidateSlot
      }

  /**
   * Releases the slot held by [device], making both the device key and slot number available again.
   *
   * @return The freed slot number, or `null` if [device] was not registered.
   */
  fun releaseSlot(device: K): Int? =
      synchronized(lock) {
        val slot = deviceToSlot.remove(device) ?: return null
        occupiedSlots.remove(slot)
        slot
      }

  /** Returns the slot number currently assigned to [device], or `null` if not active. */
  fun getSlot(device: K): Int? = synchronized(lock) { deviceToSlot[device] }

  /** Returns the number of currently active DDRPads. */
  fun activeCount(): Int = synchronized(lock) { deviceToSlot.size }
}
