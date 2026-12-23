package de.frozican.snestas

object Native {
    init { System.loadLibrary("tas") }
    external fun init(corePath: String, romPath: String, dir: String): Boolean
    external fun runFrame(buttons: Int)
    external fun reset()
    external fun frameInfo(): IntArray
    external fun getFrame(): IntArray
    external fun serialize(): ByteArray?
    external fun unserialize(data: ByteArray): Boolean
    external fun readRam(addr: Int, len: Int): ByteArray?
    external fun writeRam(addr: Int, data: ByteArray): Boolean
    /** Battery-backed SRAM of the running game (SMW: 2048 bytes). */
    external fun getSram(): ByteArray?
    external fun setSram(data: ByteArray): Boolean
    external fun audioRate(): Int
    /** Core timing fps (SNES NTSC ~60.0988), 0 if unknown. */
    external fun fps(): Double
    /** Drains buffered stereo int16 samples from the core. */
    external fun getAudio(): ShortArray
    external fun lastError(): String
}

/** Button order = libretro joypad ids. Bit i of a movie input = BUTTONS[i]. */
val BUTTONS = listOf("B","Y","Select","Start","Up","Down","Left","Right","A","X","L","R")
val BUTTON_SHORT = listOf("B","Y","Sel","Sta","↑","↓","←","→","A","X","L","R")
fun inputToString(v: Int): String =
    BUTTONS.indices.filter { v shr it and 1 == 1 }.joinToString("+") { BUTTONS[it] }.ifEmpty { "-" }
