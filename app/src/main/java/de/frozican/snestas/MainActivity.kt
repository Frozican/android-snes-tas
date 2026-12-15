package de.frozican.snestas

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.io.File

class GameView(ctx: android.content.Context) : View(ctx) {
    var bitmap: Bitmap? = null
    private val paint = Paint().apply { isFilterBitmap = false }
    override fun onDraw(c: Canvas) {
        c.drawColor(Color.BLACK)
        val b = bitmap ?: run {
            paint.color = Color.WHITE; paint.textSize = 44f
            c.drawText("☰ Menü → ROM laden", 40f, height / 2f, paint); return
        }
        val scale = minOf(width.toFloat() / b.width, height.toFloat() / b.height)
        val w = (b.width * scale).toInt(); val h = (b.height * scale).toInt()
        val x = (width - w) / 2; val y = (height - h) / 2
        c.drawBitmap(b, Rect(0, 0, b.width, b.height), Rect(x, y, x + w, y + h), paint)
    }
}

class MainActivity : Activity() {
    private val movie = Movie()
    private var romLoaded = false
    private var playing = false
    // Default PLAYBACK: pressing Play must never overwrite existing piano-roll
    // inputs. Only explicit REC mode records/overwrites movie frames.
    private var recordMode = false
    private var frame = 0
    private var liveButtons = 0
    private var speedIdx = 2
    private val speeds = doubleArrayOf(0.25, 0.5, 1.0, 2.0, 4.0)
    private var slot = 1
    private val snapshots = sortedMapOf<Int, ByteArray>() // frame -> state BEFORE that frame
    private val handler = Handler(Looper.getMainLooper())
    private var accumulator = 0.0
    private var lastTick = 0L

    private lateinit var game: GameView
    private lateinit var piano: PianoRollView
    private lateinit var info: TextView
    private lateinit var playBtn: Button
    private lateinit var modeBtn: Button
    private lateinit var speedBtn: Button
    private lateinit var slotBtn: Button
    private lateinit var drawer: LinearLayout
    private lateinit var scrim: View
    private var soundOn = true
    private var ramWatch = true
    private var audioTrack: AudioTrack? = null
    private var audioRate = 0

    private val tick = object : Runnable {
        override fun run() {
            if (!playing) return
            val now = System.nanoTime()
            if (lastTick != 0L) accumulator += (now - lastTick) / 1e9 * 60.0 * speeds[speedIdx]
            lastTick = now
            var n = accumulator.toInt(); accumulator -= n
            if (n > 240) n = 240
            repeat(n) { stepFrame() }
            if (n > 0) { pumpAudio(); refresh() }
            handler.postDelayed(this, 8)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences("settings", MODE_PRIVATE)
        soundOn = prefs.getBoolean("sound", true)
        ramWatch = prefs.getBoolean("ram", true)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.rgb(18, 18, 24))
        }
        // top bar with hamburger menu
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.rgb(28, 28, 40)); setPadding(4, 4, 12, 4)
        }
        topBar.addView(Button(this).apply {
            text = "☰"; textSize = 22f; setPadding(18, 2, 18, 2)
            setOnClickListener { setDrawer(true) }
        })
        topBar.addView(TextView(this).apply {
            text = "SNES TAS"; setTextColor(Color.WHITE); textSize = 18f
        })
        root.addView(topBar)
        game = GameView(this)
        root.addView(game, LinearLayout.LayoutParams(-1, 0, 1.15f))
        info = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 14f; setPadding(16, 6, 16, 6)
            text = "SNES TAS — ☰ Menü → ROM laden"
        }
        root.addView(info)
        root.addView(row(
            btn("▶ Play") { togglePlay() }.also { playBtn = it },
            btn("Frame ›") { pause(); stepFrame(); discardAudio(); refresh() },
            btn("‹‹ 60") { pause(); seekTo(maxOf(0, frame - 60)) },
            btn("▶ PLAYBACK") { recordMode = !recordMode; updateLabels() }.also { modeBtn = it },
            btn("1×") { speedIdx = (speedIdx + 1) % speeds.size; updateLabels() }.also { speedBtn = it },
        ))
        // live gamepad (for REC mode)
        root.addView(row(
            padBtn("←", 6), padBtn("↑", 4), padBtn("↓", 5), padBtn("→", 7),
            padBtn("Y", 1), padBtn("X", 9), padBtn("B", 0), padBtn("A", 8),
            padBtn("L", 10), padBtn("R", 11), padBtn("Sel", 2), padBtn("Sta", 3),
        ))
        piano = PianoRollView(this).apply {
            movie = this@MainActivity.movie
            onEdit = { f ->
                snapshots.keys.removeAll { it > f }
                if (f < frame) info.text = "Frame $f editiert — Header antippen zum Seeken, dann Play"
                autosave()
            }
            onSeek = { f -> pause(); seekTo(f) }
        }
        root.addView(piano, LinearLayout.LayoutParams(-1, 0, 1f))
        // drawer overlay: scrim + sliding menu panel from the left
        val frameLayout = FrameLayout(this)
        frameLayout.addView(root, FrameLayout.LayoutParams(-1, -1))
        scrim = View(this).apply {
            setBackgroundColor(Color.argb(150, 0, 0, 0)); visibility = View.GONE
            setOnClickListener { setDrawer(false) }
        }
        frameLayout.addView(scrim, FrameLayout.LayoutParams(-1, -1))
        drawer = buildDrawer()
        frameLayout.addView(drawer, FrameLayout.LayoutParams(
            (resources.displayMetrics.widthPixels * 0.78).toInt(), -1, Gravity.START))
        drawer.post { drawer.translationX = -drawer.width.toFloat(); drawer.visibility = View.GONE }
        setContentView(frameLayout)
        // restore previous ROM + movie if present
        val romFile = File(filesDir, "rom.sfc")
        val movieFile = File(filesDir, "autosave.json")
        if (movieFile.exists()) runCatching { movie.loadJson(movieFile.readText()) }
        if (romFile.exists()) loadRom(romFile, movie.romName.ifEmpty { "rom.sfc" })
        updateLabels(); refresh()
    }

    private fun row(vararg views: View) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
        views.forEach { addView(it, LinearLayout.LayoutParams(0, -2, 1f)) }
    }
    private fun btn(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label; textSize = 13f; setPadding(2, 8, 2, 8)
        setOnClickListener { onClick() }
    }
    private fun padBtn(label: String, bit: Int) = Button(this).apply {
        text = label; textSize = 13f; setPadding(0, 10, 0, 10)
        setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> liveButtons = liveButtons or (1 shl bit)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    liveButtons = liveButtons and (1 shl bit).inv()
            }
            true
        }
    }
    private fun setDrawer(open: Boolean) {
        if (open) {
            drawer.visibility = View.VISIBLE; scrim.visibility = View.VISIBLE
            drawer.animate().translationX(0f).setDuration(180).start()
        } else {
            scrim.visibility = View.GONE
            drawer.animate().translationX(-drawer.width.toFloat()).setDuration(180)
                .withEndAction { drawer.visibility = View.GONE }.start()
        }
    }
    @Deprecated("back closes drawer first")
    override fun onBackPressed() {
        if (drawer.visibility == View.VISIBLE) setDrawer(false) else super.onBackPressed()
    }
    private fun menuItem(label: String, action: () -> Unit) = Button(this).apply {
        text = label; textSize = 16f; gravity = Gravity.START or Gravity.CENTER_VERTICAL
        setPadding(36, 22, 16, 22)
        setOnClickListener { setDrawer(false); action() }
    }
    private fun menuHeader(label: String) = TextView(this).apply {
        text = label; setTextColor(Color.rgb(150, 150, 175)); textSize = 13f
        setPadding(36, 26, 16, 6)
    }
    private fun buildDrawer(): LinearLayout {
        val prefs = getSharedPreferences("settings", MODE_PRIVATE)
        lateinit var soundItem: Button
        lateinit var ramItem: Button
        lateinit var speedItem: Button
        fun soundLabel() = "🔊 Ton: ${if (soundOn) "AN" else "AUS"}"
        fun ramLabel() = "RAM-Watch: ${if (ramWatch) "AN" else "AUS"}"
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.rgb(26, 26, 38))
        }
        panel.addView(TextView(this).apply {
            text = "🍄 SNES TAS"; setTextColor(Color.WHITE); textSize = 20f
            setPadding(36, 36, 16, 4)
        })
        panel.addView(menuHeader("DATEI"))
        panel.addView(menuItem("📂 ROM laden") { pickFile(REQ_ROM) })
        panel.addView(menuItem("💾 Movie speichern (JSON)") {
            createFile(REQ_MOVIE_SAVE, "movie.json", "application/json") })
        panel.addView(menuItem("📥 Movie laden (JSON)") { pickFile(REQ_MOVIE_LOAD) })
        panel.addView(menuItem("⬇ .smv exportieren") {
            createFile(REQ_SMV, "movie.smv", "application/octet-stream") })
        panel.addView(menuHeader("SAVESTATES"))
        panel.addView(menuItem("Slot wählen (1–4)") {
            slot = slot % 4 + 1; updateLabels(); toast("Slot $slot") }
            .also { slotBtn = it })
        panel.addView(menuItem("💾 Savestate speichern") { saveSlot() })
        panel.addView(menuItem("📥 Savestate laden") { loadSlot() })
        panel.addView(menuItem("↺ Reset (Frame 0)") { pause(); seekTo(0) })
        panel.addView(menuHeader("EINSTELLUNGEN"))
        panel.addView(menuItem("Geschwindigkeit: 1×") {
            speedIdx = (speedIdx + 1) % speeds.size; updateLabels()
            speedItem.text = "Geschwindigkeit: ${speeds[speedIdx]}×" }
            .also { speedItem = it })
        panel.addView(menuItem(soundLabel()) {
            soundOn = !soundOn
            prefs.edit().putBoolean("sound", soundOn).apply()
            soundItem.text = soundLabel()
            if (!soundOn) flushAudio()
            toast(if (soundOn) "Ton an" else "Ton aus") }
            .also { soundItem = it })
        panel.addView(menuItem(ramLabel()) {
            ramWatch = !ramWatch
            prefs.edit().putBoolean("ram", ramWatch).apply()
            ramItem.text = ramLabel(); refresh() }
            .also { ramItem = it })
        panel.addView(menuItem("Piano Roll Zoom +") { piano.zoom(1.3f) })
        panel.addView(menuItem("Piano Roll Zoom −") { piano.zoom(1 / 1.3f) })
        panel.addView(menuHeader("INFO"))
        panel.addView(menuItem("❓ Hilfe") { help() })
        panel.addView(menuItem("ℹ Über") { about() })
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(ScrollView(this@MainActivity).apply { addView(panel) },
                LinearLayout.LayoutParams(-1, -1))
        }
    }
    private fun about() = AlertDialog.Builder(this).setTitle("SNES TAS v0.3.0").setMessage(
        "Chimera-artiges TAS-Tool fürs Handy.\n" +
        "Piano Roll, Frame Advance, Savestates, RAM-Watch, Ton, " +
        "Movie JSON + .smv-Export.\nCore: snes9x (libretro).\n" +
        "ROMs lädst du selbst (eigene .sfc/.smc).\n" +
        "github.com/Frozican/android-snes-tas"
    ).setPositiveButton("OK", null).show()

    // ---- audio (AudioTrack, stereo int16 from core) ----
    private fun ensureAudio() {
        if (!romLoaded) return
        val rate = Native.audioRate()
        if (audioTrack != null && rate == audioRate) return
        audioTrack?.release(); audioTrack = null; audioRate = rate
        val minBuf = AudioTrack.getMinBufferSize(rate,
            AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) return
        audioTrack = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_GAME)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(AudioFormat.Builder()
                .setSampleRate(rate)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(maxOf(minBuf, rate / 5 * 4))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
    }
    private fun pumpAudio() {
        val samples = Native.getAudio()
        if (!soundOn || samples.isEmpty()) return
        ensureAudio()
        val t = audioTrack ?: return
        if (t.playState != AudioTrack.PLAYSTATE_PLAYING) t.play()
        t.write(samples, 0, samples.size, AudioTrack.WRITE_NON_BLOCKING)
    }
    private fun discardAudio() { if (romLoaded) Native.getAudio() }
    private fun flushAudio() {
        discardAudio()
        audioTrack?.let { runCatching { it.pause(); it.flush() } }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
    private fun updateLabels() {
        modeBtn.text = if (recordMode) "● REC" else "▶ PLAYBACK"
        speedBtn.text = "${speeds[speedIdx]}×"
        slotBtn.text = "Slot wählen: aktuell $slot"
        playBtn.text = if (playing) "⏸ Pause" else "▶ Play"
    }
    private fun help() = AlertDialog.Builder(this).setTitle("SNES TAS Hilfe").setMessage(
        "1. ROM laden (deine eigene .sfc/.smc).\n" +
        "2. REC: mit Gamepad-Buttons spielen, Inputs werden pro Frame aufgenommen. " +
        "PLAYBACK: Movie-Inputs werden abgespielt.\n" +
        "3. Piano Roll (vertikal): Spalten = Buttons, Zeilen = Frames nach unten. " +
        "Zelle antippen/ziehen = Input setzen/löschen. " +
        "Frame-Nummer links antippen = zu Frame springen (Seek). " +
        "Header/Nummern ziehen = scrollen.\n" +
        "4. Frame › = 1 Frame vor. ‹‹60 = 60 Frames zurück (Rewind). " +
        "Save/Load = Savestate-Slots 1–4 (inkl. Frame+Movie-Stand).\n" +
        "5. Movie ↓/↑ = JSON speichern/laden, .smv ↓ = Snes9x-Export " +
        "(Sync in Snes9x-rr nicht garantiert).\n" +
        "RAM-Anzeige: SMW Mario X/Y/Speed + Gamemode.\n" +
        "☰-Menü oben links: ROM/Movie/Savestates/Einstellungen (Ton, Speed, RAM).\n" +
        "Core: snes9x (libretro)."
    ).setPositiveButton("OK", null).show()

    // ---- emulation core glue ----
    private fun corePath(): String {
        val dir = applicationInfo.nativeLibraryDir
        return "$dir/libcore_snes9x.so"
    }
    private fun loadRom(file: File, name: String) {
        pause()
        if (!File(corePath()).exists()) { toast("Core fehlt: ${corePath()}"); return }
        if (Native.init(corePath(), file.absolutePath, filesDir.absolutePath)) {
            romLoaded = true; movie.romName = name; frame = 0
            snapshots.clear(); snapshotAt(0)
            Native.runFrame(0) // first picture; counts as frame 0 input? no: undo below
            // re-init state to true frame 0 for clean TAS start
            snapshots[0]?.let { Native.unserialize(it) }
            audioTrack?.release(); audioTrack = null; audioRate = 0; discardAudio()
            toast("ROM geladen: $name"); refresh()
        } else toast("ROM laden fehlgeschlagen: ${Native.lastError()}")
    }
    private fun snapshotAt(f: Int) {
        Native.serialize()?.let { snapshots[f] = it }
        // cap: snes9x state ~0.8 MB each
        while (snapshots.size > 60) snapshots.remove(snapshots.keys.firstOrNull { it != 0 } ?: break)
    }
    private fun stepFrame() {
        if (!romLoaded) return
        if (frame % 120 == 0 && !snapshots.containsKey(frame)) snapshotAt(frame)
        val input = if (recordMode) {
            val v = liveButtons; movie.set(frame, v); v
        } else movie.get(frame)
        Native.runFrame(input)
        frame++
    }
    private fun seekTo(target: Int) {
        if (!romLoaded) return
        val base = snapshots.keys.lastOrNull { it <= target } ?: 0
        snapshots[base]?.let { Native.unserialize(it) }
        frame = base
        while (frame < target) {
            if (frame % 120 == 0 && !snapshots.containsKey(frame)) snapshotAt(frame)
            Native.runFrame(movie.get(frame)); frame++
        }
        discardAudio(); flushAudio()
        refresh()
    }
    private fun togglePlay() {
        if (!romLoaded) { toast("Erst ROM laden"); return }
        if (!playing && recordMode && frame < movie.inputs.size) {
            // Protect existing inputs: Play over already-recorded frames is
            // playback, not rerecording. REC can be re-enabled explicitly
            // during playback if overwriting is really intended.
            recordMode = false
            toast("PLAYBACK: Inputs bleiben erhalten")
        }
        playing = !playing; lastTick = 0; accumulator = 0.0
        if (playing) handler.post(tick) else autosave()
        updateLabels()
    }
    private fun pause() {
        if (playing) { playing = false; updateLabels(); autosave() }
        flushAudio()
    }
    override fun onPause() { super.onPause(); pause() }
    override fun onDestroy() { audioTrack?.release(); audioTrack = null; super.onDestroy() }

    private fun refresh() {
        if (romLoaded) {
            val infoArr = Native.frameInfo(); val w = infoArr[0]; val h = infoArr[1]
            val pixels = Native.getFrame()
            if (pixels.size == w * h && w > 0) {
                val bmp = game.bitmap?.takeIf { it.width == w && it.height == h }
                    ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                bmp.setPixels(pixels, 0, w, 0, 0, w, h); game.bitmap = bmp
            }
            val ram = Native.readRam(0, 0x200)
            fun u16(a: Int) = if (ram != null && a + 1 < ram.size)
                (ram[a].toInt() and 0xFF) or ((ram[a + 1].toInt() and 0xFF) shl 8) else 0
            fun s8(a: Int) = ram?.getOrNull(a)?.toInt() ?: 0
            val cur = movie.get(frame)
            info.text = "Frame $frame / ${movie.inputs.size}  " +
                "${if (recordMode) "REC" else "PLAY"}  Input: ${inputToString(if (recordMode) liveButtons else cur)}" +
                if (ramWatch) "\nSMW X=${u16(0x94)} Y=${u16(0x96)} Xspd=${s8(0x7B)} Yspd=${s8(0x7D)} " +
                    "Mode=${"%02X".format(ram?.getOrNull(0x100)?.toInt()?.and(0xFF) ?: 0)}" else ""
        }
        piano.currentFrame = frame
        game.invalidate(); piano.invalidate()
    }

    // ---- savestate slots ----
    private fun saveSlot() {
        if (!romLoaded) return
        val state = Native.serialize() ?: run { toast("Serialize fehlgeschlagen"); return }
        File(filesDir, "slot$slot.state").writeBytes(state)
        File(filesDir, "slot$slot.meta").writeText("$frame\n${movie.toJson()}")
        toast("Slot $slot gespeichert (Frame $frame)")
    }
    private fun loadSlot() {
        val sf = File(filesDir, "slot$slot.state"); val mf = File(filesDir, "slot$slot.meta")
        if (!sf.exists()) { toast("Slot $slot leer"); return }
        pause()
        if (Native.unserialize(sf.readBytes())) {
            val lines = mf.readText().split("\n", limit = 2)
            frame = lines[0].toIntOrNull() ?: 0
            if (lines.size > 1) runCatching { movie.loadJson(lines[1]) }
            snapshots.keys.removeAll { it > frame }; snapshotAt(frame)
            toast("Slot $slot geladen (Frame $frame)"); refresh()
        } else toast("Load fehlgeschlagen")
    }
    private fun autosave() {
        runCatching { File(filesDir, "autosave.json").writeText(movie.toJson()) }
    }

    // ---- file picker (SAF) ----
    private fun pickFile(req: Int) {
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE); type = "*/*"
        }, req)
    }
    private fun createFile(req: Int, name: String, mime: String) {
        startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE); type = mime
            putExtra(Intent.EXTRA_TITLE, name)
        }, req)
    }
    @Deprecated("SAF")
    override fun onActivityResult(req: Int, result: Int, data: Intent?) {
        super.onActivityResult(req, result, data)
        val uri: Uri = data?.data ?: return
        if (result != RESULT_OK) return
        runCatching {
            when (req) {
                REQ_ROM -> {
                    val bytes = contentResolver.openInputStream(uri)!!.readBytes()
                    val f = File(filesDir, "rom.sfc"); f.writeBytes(bytes)
                    val name = uri.lastPathSegment?.substringAfterLast('/') ?: "rom.sfc"
                    loadRom(f, name)
                }
                REQ_MOVIE_LOAD -> {
                    val text = contentResolver.openInputStream(uri)!!.bufferedReader().readText()
                    pause(); movie.loadJson(text); snapshots.keys.removeAll { it > 0 }
                    seekTo(0); toast("Movie geladen: ${movie.inputs.size} Frames")
                }
                REQ_MOVIE_SAVE -> contentResolver.openOutputStream(uri)!!.use {
                    it.write(movie.toJson().toByteArray()) }
                REQ_SMV -> contentResolver.openOutputStream(uri)!!.use { it.write(movie.toSmv()) }
            }
        }.onFailure { toast("Fehler: ${it.message}") }
        refresh()
    }
    companion object {
        const val REQ_ROM = 1; const val REQ_MOVIE_LOAD = 2
        const val REQ_MOVIE_SAVE = 3; const val REQ_SMV = 4
    }
}
