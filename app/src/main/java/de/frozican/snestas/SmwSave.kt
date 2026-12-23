package de.frozican.snestas

/**
 * Super Mario World (SNES) SRAM save editor logic.
 *
 * SRAM is 2048 bytes. Three files (Mario A/B/C), each stored twice
 * (primary + backup copy). One slot is 143 bytes:
 *   0x00..0x5F  overworld level tile flags (96 bytes)
 *   0x60..0x6E  overworld event flags, 1 bit per event, MSB first
 *   0x6F..0x70  current submap Mario / Luigi
 *   0x71..0x74  overworld animation Mario / Luigi
 *   0x75..0x7C  overworld position Mario X/Y, Luigi X/Y (16-bit LE)
 *   0x7D..0x84  grid-aligned position Mario X/Y, Luigi X/Y (16-bit LE)
 *   0x85..0x88  switch palace flags (Green, Yellow, Blue, Red)
 *   0x89..0x8B  unused / cleared on load
 *   0x8C        exit counter (0..96)
 *   0x8D..0x8E  checksum word (LE): 0x5A5A - sum(bytes 0x00..0x8C)
 * so sum(data) + checksum == 0x5A5A, exactly like the game's own
 * save routine. Lives/coins/power-up/Yoshi are NOT stored in SRAM
 * (the game resets them when a file is loaded); the editor applies
 * those live to WRAM instead.
 */
object SmwSave {
    const val SRAM_SIZE = 2048
    const val SLOT_SIZE = 143
    val SLOT_OFFSETS = intArrayOf(0x000, 0x08F, 0x11E)
    val BACKUP_OFFSETS = intArrayOf(0x1AD, 0x23C, 0x2CB)

    /** The 96 event ids that count toward the exit counter, in
     *  roughly the order a player clears them. */
    val EXIT_EVENTS = intArrayOf(
        0x01, 0x02, 0x03, 0x04, 0x05, 0x06, // Yoshi's Island
        0x07, 0x08, 0x09, 0x0A, 0x28, 0x0B, 0x0C, 0x0D, 0x0E, 0x0F,
        0x10, 0x11, 0x12, 0x13, 0x14, // Donut Plains
        0x15, 0x16, 0x17, 0x18, 0x29, 0x19, 0x1A, 0x1B, 0x1C,
        0x1D, 0x1E, 0x1F, 0x20, 0x21, // Vanilla Dome
        0x22, 0x23, 0x25, 0x26, 0x27, 0x60, 0x24, // Twin Bridges
        0x2A, 0x2B, 0x2C, 0x2D, 0x37, 0x2E, 0x2F, 0x30, 0x31,
        0x32, 0x33, 0x34, 0x35, 0x61, // Forest of Illusion
        0x62, 0x63, 0x46, 0x47, 0x48, 0x49, 0x4A, 0x4B, 0x4C,
        0x4D, 0x4F, // Chocolate Island
        0x4E, 0x38, 0x39, 0x3A, 0x3B, 0x3C, 0x3D, 0x3E, 0x3F,
        0x41, 0x40, // Valley of Bowser
        0x51, 0x52, 0x54, 0x55, 0x57, 0x58, 0x5A, 0x5B, 0x5D,
        0x5E, // Star World (normal + secret both count)
        0x65, 0x66, 0x67, 0x68, 0x69, 0x6A, 0x6B, 0x6C, // Special Zone
    )
    val STAR_EVENTS = intArrayOf(0x51, 0x52, 0x54, 0x55, 0x57, 0x58, 0x5A, 0x5B, 0x5D, 0x5E)
    val SPECIAL_EVENTS = intArrayOf(0x65, 0x66, 0x67, 0x68, 0x69, 0x6A, 0x6B, 0x6C)
    // Switch palace event ids in flag order Green, Yellow, Blue, Red.
    val SWITCH_EVENTS = intArrayOf(0x28, 0x02, 0x37, 0x29)

    fun checksum(slot: ByteArray): Int {
        var sum = 0
        for (i in 0 until 141) sum = (sum + (slot[i].toInt() and 0xFF)) and 0xFFFF
        return (0x5A5A - sum) and 0xFFFF
    }
    fun fixChecksum(slot: ByteArray) {
        val c = checksum(slot)
        slot[141] = (c and 0xFF).toByte()
        slot[142] = (c shr 8).toByte()
    }
    fun checksumValid(slot: ByteArray): Boolean {
        if (slot.size < SLOT_SIZE) return false
        val stored = (slot[141].toInt() and 0xFF) or ((slot[142].toInt() and 0xFF) shl 8)
        return stored == checksum(slot)
    }
    fun isEmpty(slot: ByteArray): Boolean =
        slot.all { it == 0.toByte() } || slot.all { it == 0xFF.toByte() }

    fun getSlot(sram: ByteArray, index: Int): ByteArray {
        val out = ByteArray(SLOT_SIZE)
        val off = SLOT_OFFSETS[index]
        if (off + SLOT_SIZE <= sram.size)
            System.arraycopy(sram, off, out, 0, SLOT_SIZE)
        // Fall back to the backup copy if the primary is corrupt,
        // like the game itself does on the file-select screen.
        if (!checksumValid(out) || isEmpty(out)) {
            val bak = ByteArray(SLOT_SIZE)
            val boff = BACKUP_OFFSETS[index]
            if (boff + SLOT_SIZE <= sram.size)
                System.arraycopy(sram, boff, bak, 0, SLOT_SIZE)
            if (checksumValid(bak) && !isEmpty(bak)) return bak
        }
        return out
    }
    /** Writes slot to primary + backup copy and fixes the checksum. */
    fun putSlot(sram: ByteArray, index: Int, slot: ByteArray) {
        fixChecksum(slot)
        for (off in intArrayOf(SLOT_OFFSETS[index], BACKUP_OFFSETS[index]))
            if (off + SLOT_SIZE <= sram.size)
                System.arraycopy(slot, 0, sram, off, SLOT_SIZE)
    }
    fun clearSlot(sram: ByteArray, index: Int) {
        for (off in intArrayOf(SLOT_OFFSETS[index], BACKUP_OFFSETS[index]))
            if (off + SLOT_SIZE <= sram.size)
                for (i in 0 until SLOT_SIZE) sram[off + i] = 0
    }

    /** A fresh file, exactly like the game initializes it
     *  (Yoshi's Island submap, standing at Yoshi's House). */
    fun newSlot(): ByteArray {
        val s = ByteArray(SLOT_SIZE)
        // initial level tile flags
        val init = intArrayOf(0x0328, 0x014D, 0x0152, 0x0153, 0x085B, 0x025C, 0x0457, 0x0130)
        for (v in init) s[v and 0xFF] = (v shr 8).toByte()
        // submap/animation/positions (Mario + Luigi)
        val pos = intArrayOf(
            0x01, 0x01, 0x02, 0x00, 0x02, 0x00,
            0x68, 0x00, 0x78, 0x00, 0x68, 0x00, 0x78, 0x00,
            0x06, 0x00, 0x07, 0x00, 0x06, 0x00, 0x07, 0x00)
        for (i in pos.indices) s[0x6F + i] = pos[i].toByte()
        fixChecksum(s)
        return s
    }

    fun eventCleared(slot: ByteArray, eventId: Int): Boolean =
        slot[0x60 + (eventId shr 3)].toInt() and (0x80 shr (eventId and 7)) != 0
    fun setEvent(slot: ByteArray, eventId: Int, cleared: Boolean) {
        val i = 0x60 + (eventId shr 3)
        val bit = 0x80 shr (eventId and 7)
        val v = slot[i].toInt() and 0xFF
        slot[i] = (if (cleared) v or bit else v and bit.inv()).toByte()
    }
    fun exitCount(slot: ByteArray): Int = EXIT_EVENTS.count { eventCleared(slot, it) }
    fun recordedExits(slot: ByteArray): Int = slot[0x8C].toInt() and 0xFF
    private fun syncCounter(slot: ByteArray) { slot[0x8C] = exitCount(slot).toByte() }
    private fun syncSwitches(slot: ByteArray) {
        for (i in 0..3) slot[0x85 + i] = if (eventCleared(slot, SWITCH_EVENTS[i])) 1 else 0
    }

    /** Set the first [n] exits (in clear order), clear the rest. */
    fun setExits(slot: ByteArray, n: Int) {
        val count = n.coerceIn(0, 96)
        EXIT_EVENTS.forEachIndexed { i, ev -> setEvent(slot, ev, i < count) }
        syncSwitches(slot); syncCounter(slot); fixChecksum(slot)
    }
    fun setSwitch(slot: ByteArray, index: Int, on: Boolean) {
        slot[0x85 + index] = if (on) 1 else 0
        setEvent(slot, SWITCH_EVENTS[index], on)
        syncCounter(slot); fixChecksum(slot)
    }
    fun switchOn(slot: ByteArray, index: Int): Boolean =
        slot[0x85 + index].toInt() != 0 || eventCleared(slot, SWITCH_EVENTS[index])
    fun setEvents(slot: ByteArray, events: IntArray, on: Boolean) {
        for (ev in events) setEvent(slot, ev, on)
        syncSwitches(slot); syncCounter(slot); fixChecksum(slot)
    }
    fun allEventsOn(slot: ByteArray, events: IntArray): Boolean =
        events.all { eventCleared(slot, it) }

    /**
     * Complete 96-exit file: all event flags, beaten level tiles and
     * walkable paths, all switch palaces, Mario on the main map.
     * Verified by loading it in snes9x: file select shows 96,
     * overworld loads with all switches active.
     */
    fun allExitsSlot(): ByteArray {
        val hex =
            "008383048F87898A818E8D8383C38787" +
            "868C048D84CE08008A008E85898A0183" +
            "85858A8F8E898C8503898A85018E8C85" +
            "0506048D8E8C00898B8B83838DCC8788" +
            "8C878B8D8F838C870183838383018383" +
            "838303058A04890686858B090A000000" +
            "7FFFFFFFFFFFFDFFC3FF6DB6F7F80000" +
            "00020002005800A8005800A80005000A" +
            "0005000A000101010100000060"
        val s = ByteArray(SLOT_SIZE)
        for (i in 0 until 141)
            s[i] = hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        // make sure every counted exit + switch really is set
        for (ev in EXIT_EVENTS) setEvent(s, ev, true)
        syncSwitches(s); syncCounter(s); fixChecksum(s)
        return s
    }
}
