package de.frozican.snestas

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream

/** Movie = one input bitmask per frame (bit i = BUTTONS[i]). */
class Movie {
    val inputs = mutableListOf<Int>()
    var romName: String = ""
    fun ensure(frame: Int) { while (inputs.size <= frame) inputs.add(0) }
    fun get(frame: Int): Int = if (frame in inputs.indices) inputs[frame] else 0
    fun set(frame: Int, v: Int) { ensure(frame); inputs[frame] = v }
    fun toggle(frame: Int, button: Int) { set(frame, get(frame) xor (1 shl button)) }

    fun toJson(): String {
        val arr = JSONArray(); inputs.forEach { arr.put(it) }
        return JSONObject()
            .put("format", "android-snes-tas").put("version", 1)
            .put("rom", romName).put("buttons", JSONArray(BUTTONS))
            .put("inputs", arr).toString()
    }
    fun loadJson(text: String) {
        val o = JSONObject(text)
        romName = o.optString("rom")
        val arr = o.getJSONArray("inputs")
        inputs.clear(); for (i in 0 until arr.length()) inputs.add(arr.getInt(i))
    }
    /** Snes9x .smv v1.43, reset-anchored (SRAM block = zeros). Sync with
     *  Snes9x-rr is NOT guaranteed (libretro snes9x timing differs). */
    fun toSmv(): ByteArray {
        val meta = "Android SNES TAS".toByteArray(Charsets.UTF_16LE)
        val sramGz = ByteArrayOutputStream().also { bos ->
            GZIPOutputStream(bos).use { it.write(ByteArray(0x20000)) }
        }.toByteArray()
        val saveOff = 32 + meta.size
        val ctrlOff = saveOff + sramGz.size
        val out = ByteArrayOutputStream()
        fun u32(v: Int) { for (i in 0..3) out.write(v shr (8 * i) and 0xFF) }
        out.write(byteArrayOf(0x53, 0x4D, 0x56, 0x1A)) // SMV\x1A
        u32(1)                       // version 1.43
        u32((System.currentTimeMillis() / 1000).toInt()) // uid
        u32(0)                       // rerecords
        u32(inputs.size)             // frames
        out.write(1)                 // controller 1
        out.write(1)                 // movie options: reset + SRAM, NTSC
        out.write(0); out.write(0)   // sync options
        u32(saveOff); u32(ctrlOff)
        out.write(meta); out.write(sramGz)
        // SMV button bits (2 bytes/frame, as stored): see TASVideos SMV spec
        // Spec byte pairs: byte0 A=80 X=40 L=20 R=10; byte1 B=80 Y=40
        // Select=20 Start=10 Up=08 Down=04 Left=02 Right=01.
        val byte0 = intArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0x80, 0x40, 0x20, 0x10)
        val byte1 = intArrayOf(0x80, 0x40, 0x20, 0x10, 0x08, 0x04, 0x02, 0x01, 0, 0, 0, 0)
        for (f in 0..inputs.size) { // frames+1 entries
            val v = if (f < inputs.size) inputs[f] else 0
            var b0 = 0; var b1 = 0
            for (b in 0..11) if (v shr b and 1 == 1) { b0 = b0 or byte0[b]; b1 = b1 or byte1[b] }
            out.write(b0); out.write(b1)
        }
        return out.toByteArray()
    }
}
