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
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.SeekBar
import android.widget.ScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.ProgressBar
import android.widget.Toast
import java.io.File

class GameView(ctx: android.content.Context) : View(ctx) {
    var bitmap: Bitmap? = null
    private val paint = Paint().apply { isFilterBitmap = false }
    override fun onDraw(c: Canvas) {
        c.drawColor(Color.BLACK)
        val b = bitmap ?: run {
            paint.color = Color.WHITE; paint.textSize = 44f
            c.drawText(L.t("☰ Menü → ROM laden", "☰ Menu → Load ROM"), 40f, height / 2f, paint); return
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
    private val speeds = doubleArrayOf(0.25, 0.5, 1.0, 2.0, 4.0, 10.0)
    private var slot = 1
    private val snapshots = sortedMapOf<Int, ByteArray>() // frame -> state BEFORE that frame
    private val handler = Handler(Looper.getMainLooper())
    private var accumulator = 0.0
    private var lastTick = 0L
    private var lastRefreshAt = 0L
    private var lastPersistedFrame = -1
    private var seeking = false
    private var seekTarget = 0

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
    // Working copy for the SMW save editor (2048-byte SRAM image).
    private var editorSram: ByteArray? = null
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
            var stepped = 0
            while (stepped < n) {
                // PLAYBACK stops at the end of the movie instead of
                // running empty frames forever (REC keeps going).
                if (!recordMode && frame >= movie.inputs.size) break
                stepFrame(); stepped++
            }
            val atEnd = !recordMode && frame >= movie.inputs.size
            if (stepped > 0) {
                // At >4x the audio backlog would only grow; discard it.
                if (speeds[speedIdx] > 4.0) discardAudio() else pumpAudio()
                // Throttle redraws to ~30 fps at high speed; the final
                // frame at movie end is always shown.
                val nowMs = System.currentTimeMillis()
                if (atEnd || speeds[speedIdx] <= 4.0 || nowMs - lastRefreshAt >= 33) {
                    lastRefreshAt = nowMs; refresh()
                }
            }
            if (atEnd) {
                playing = false; updateLabels(); autosave(); persistFrame(force = true)
                return
            }
            handler.postDelayed(this, 8)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences("settings", MODE_PRIVATE)
        L.lang = prefs.getString("lang", "de") ?: "de"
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
            text = L.t("SNES TAS — ☰ Menü → ROM laden", "SNES TAS — ☰ Menu → Load ROM")
        }
        root.addView(info)
        root.addView(row(
            btn("▶ Play") { togglePlay() }.also { playBtn = it },
            btn(L.t("Frame ›", "Frame ›")) { pause(); stepFrame(); discardAudio(); refresh() },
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
                if (f < frame) info.text = L.t(
                    "Frame $f editiert — Frame-Nummer antippen zum Seeken, dann Play",
                    "Frame $f edited — tap frame number to seek, then Play")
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
        if (romFile.exists()) loadRom(romFile, movie.romName.ifEmpty { "rom.sfc" }, clearSaved = false)
        // Restore the frame from the last session, but only for the same
        // ROM + movie (identity = ROM name + movie length); on mismatch
        // start at frame 0. The saved frame is kept, not deleted, so a
        // crash/restart lands on the same frame again.
        val savedFrame = prefs.getInt("frame", 0)
        val savedRom = prefs.getString("frameRom", null)
        val savedLen = prefs.getInt("frameMovieLen", -1)
        updateLabels(); refresh()
        // Restore last session AFTER the UI is on screen. Never seek
        // synchronously in onCreate: replaying ~80k frames on the UI
        // thread froze the app on the start screen (v0.8 bug).
        if (romLoaded && savedFrame > 0 && savedRom == movie.romName &&
            savedLen == movie.inputs.size) {
            val target = minOf(savedFrame, movie.inputs.size)
            handler.post { restoreSession(target) }
        }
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
        fun soundLabel() = L.t("🔊 Ton: ${if (soundOn) "AN" else "AUS"}", "🔊 Sound: ${if (soundOn) "ON" else "OFF"}")
        fun ramLabel() = L.t("RAM-Watch: ${if (ramWatch) "AN" else "AUS"}", "RAM watch: ${if (ramWatch) "ON" else "OFF"}")
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.rgb(26, 26, 38))
        }
        panel.addView(TextView(this).apply {
            text = "🍄 SNES TAS"; setTextColor(Color.WHITE); textSize = 20f
            setPadding(36, 36, 16, 4)
        })
        panel.addView(menuHeader(L.t("DATEI", "FILE")))
        panel.addView(menuItem(L.t("📂 ROM laden", "📂 Load ROM")) { pickFile(REQ_ROM) })
        panel.addView(menuItem(L.t("💾 Movie speichern (JSON)", "💾 Save movie (JSON)")) {
            createFile(REQ_MOVIE_SAVE, "movie.json", "application/json") })
        panel.addView(menuItem(L.t("📥 Movie laden (JSON)", "📥 Load movie (JSON)")) { pickFile(REQ_MOVIE_LOAD) })
        panel.addView(menuItem(L.t("⬇ .smv exportieren", "⬇ Export .smv")) {
            createFile(REQ_SMV, "movie.smv", "application/octet-stream") })
        panel.addView(menuItem(L.t("⬆ .smv laden", "⬆ Load .smv")) { pickFile(REQ_SMV_LOAD) })
        panel.addView(menuItem(L.t("🎬 Video exportieren (MP4)", "🎬 Export video (MP4)")) {
            if (!romLoaded) toast(L.t("Erst ROM laden", "Load a ROM first"))
            else if (movie.inputs.isEmpty())
                toast(L.t("Movie ist leer", "Movie is empty"))
            else createFile(REQ_VIDEO, "tas-video.mp4", "video/mp4") })
        panel.addView(menuHeader("SAVESTATES"))
        panel.addView(menuItem(L.t("Slot wählen (1–4)", "Select slot (1–4)")) {
            slot = slot % 4 + 1; updateLabels(); toast("Slot $slot") }
            .also { slotBtn = it })
        panel.addView(menuItem(L.t("💾 Savestate speichern", "💾 Save savestate")) { saveSlot() })
        panel.addView(menuItem(L.t("📥 Savestate laden", "📥 Load savestate")) { loadSlot() })
        panel.addView(menuItem(L.t("↺ Reset (Frame 0)", "↺ Reset (frame 0)")) { pause(); seekTo(0); clearSavedFrame() })
        panel.addView(menuHeader(L.t("SAVE-EDITOR (SMW)", "SAVE EDITOR (SMW)")))
        panel.addView(menuItem(L.t("🍄 SMW Save-Editor", "🍄 SMW save editor")) { openSaveEditor() })
        panel.addView(menuItem(L.t("⬆ .srm laden", "⬆ Load .srm")) { pickFile(REQ_SRM_LOAD) })
        panel.addView(menuItem(L.t("⬇ .srm exportieren", "⬇ Export .srm")) {
            createFile(REQ_SRM_SAVE, "save.srm", "application/octet-stream") })
        panel.addView(menuItem(L.t("↩ SRAM-Backup wiederherstellen", "↩ Restore SRAM backup")) {
            restoreSramBackup() })
        panel.addView(menuHeader(L.t("EINSTELLUNGEN", "SETTINGS")))
        panel.addView(menuItem(L.t("Geschwindigkeit: 1×", "Speed: 1×")) {
            speedIdx = (speedIdx + 1) % speeds.size; updateLabels()
            speedItem.text = L.t("Geschwindigkeit: ${speeds[speedIdx]}×", "Speed: ${speeds[speedIdx]}×") }
            .also { speedItem = it })
        panel.addView(menuItem(soundLabel()) {
            soundOn = !soundOn
            prefs.edit().putBoolean("sound", soundOn).apply()
            soundItem.text = soundLabel()
            if (!soundOn) flushAudio()
            toast(L.t(if (soundOn) "Ton an" else "Ton aus", if (soundOn) "Sound on" else "Sound off")) }
            .also { soundItem = it })
        panel.addView(menuItem(ramLabel()) {
            ramWatch = !ramWatch
            prefs.edit().putBoolean("ram", ramWatch).apply()
            ramItem.text = ramLabel(); refresh() }
            .also { ramItem = it })
        panel.addView(menuItem(L.t("🌐 Sprache: Deutsch", "🌐 Language: English")) {
            L.lang = if (L.isEn) "de" else "en"
            prefs.edit().putString("lang", L.lang).apply(); persistFrame(force = true)
            autosave(); recreate() })
        panel.addView(menuItem(L.t("Piano Roll Zoom +", "Piano roll zoom +")) { piano.zoom(1.3f) })
        panel.addView(menuItem(L.t("Piano Roll Zoom −", "Piano roll zoom −")) { piano.zoom(1 / 1.3f) })
        panel.addView(menuHeader("INFO"))
        panel.addView(menuItem(L.t("❓ Hilfe", "❓ Help")) { help() })
        panel.addView(menuItem(L.t("ℹ Über", "ℹ About")) { about() })
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(ScrollView(this@MainActivity).apply { addView(panel) },
                LinearLayout.LayoutParams(-1, -1))
        }
    }
    private fun about() = AlertDialog.Builder(this).setTitle("SNES TAS v0.13.0").setMessage(
        L.t("Chimera-artiges TAS-Tool fürs Handy.\n" +
            "Piano Roll, Frame Advance, Savestates, RAM-Watch, Ton, " +
            "Movie JSON, .smv Import/Export, Video-Export (MP4).\nCore: snes9x (libretro).\n" +
            "ROMs lädst du selbst (eigene .sfc/.smc).\n" +
            "github.com/Frozican/android-snes-tas",
            "Chimera-like TAS tool for your phone.\n" +
            "Piano roll, frame advance, savestates, RAM watch, sound, " +
            "movie JSON, .smv import/export, video export (MP4).\nCore: snes9x (libretro).\n" +
            "Bring your own ROM (.sfc/.smc).\n" +
            "github.com/Frozican/android-snes-tas")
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
        slotBtn.text = L.t("Slot wählen: aktuell $slot", "Select slot: current $slot")
        playBtn.text = if (playing) "⏸ Pause" else "▶ Play"
    }
    private fun help() = AlertDialog.Builder(this)
        .setTitle(L.t("SNES TAS Hilfe", "SNES TAS Help")).setMessage(
        L.t("1. ROM laden (deine eigene .sfc/.smc).\n" +
        "2. REC: mit Gamepad-Buttons spielen, Inputs werden pro Frame aufgenommen. " +
        "PLAYBACK: Movie-Inputs werden abgespielt.\n" +
        "3. Piano Roll (vertikal): Spalten = Buttons, Zeilen = Frames nach unten. " +
        "Zelle antippen/ziehen = Input setzen/löschen. " +
        "Frame-Nummer links antippen = zu Frame springen (Seek). " +
        "Header/Nummern ziehen = scrollen.\n" +
        "4. Frame › = 1 Frame vor. ‹‹60 = 60 Frames zurück (Rewind). " +
        "Save/Load = Savestate-Slots 1–4 (inkl. Frame+Movie-Stand).\n" +
        "5. Movie JSON speichern/laden, .smv laden/exportieren (Snes9x; " +
        "Sync in Snes9x-rr nicht garantiert).\n" +
        "6. 🎬 Video exportieren: rendert den Movie als MP4 (768×672, 60 fps, mit Ton).\n" +
        "RAM-Anzeige: SMW Mario X/Y/Speed + Gamemode.\n" +
        "☰-Menü oben links: ROM/Movie/Savestates/Einstellungen (Ton, Speed, RAM, Sprache DE/EN).\n" +
        "Core: snes9x (libretro).",
        "1. Load a ROM (your own .sfc/.smc).\n" +
        "2. REC: play with the gamepad buttons, inputs are recorded per frame. " +
        "PLAYBACK: movie inputs are played back.\n" +
        "3. Piano roll (vertical): columns = buttons, rows = frames going down. " +
        "Tap/drag a cell = set/clear input. " +
        "Tap a frame number on the left = seek to that frame. " +
        "Drag header/numbers = scroll.\n" +
        "4. Frame › = advance 1 frame. ‹‹60 = rewind 60 frames. " +
        "Save/load = savestate slots 1–4 (including frame + movie).\n" +
        "5. Save/load movie JSON, load/export .smv (Snes9x; " +
        "sync in Snes9x-rr is not guaranteed).\n" +
        "6. 🎬 Export video: renders the movie as MP4 (768×672, 60 fps, with sound).\n" +
        "RAM display: SMW Mario X/Y/speed + game mode.\n" +
        "☰ menu top left: ROM/movie/savestates/settings (sound, speed, RAM, language DE/EN).\n" +
        "Core: snes9x (libretro).")
    ).setPositiveButton("OK", null).show()

    // ---- emulation core glue ----
    private fun corePath(): String {
        val dir = applicationInfo.nativeLibraryDir
        return "$dir/libcore_snes9x.so"
    }
    private fun loadRom(file: File, name: String, clearSaved: Boolean = true) {
        pause()
        if (!File(corePath()).exists()) { toast(L.t("Core fehlt: ${corePath()}", "Core missing: ${corePath()}")); return }
        if (Native.init(corePath(), file.absolutePath, filesDir.absolutePath)) {
            romLoaded = true; movie.romName = name; frame = 0
            if (clearSaved) clearSavedFrame()
            snapshots.clear(); snapshotAt(0)
            Native.runFrame(0) // first picture; counts as frame 0 input? no: undo below
            // re-init state to true frame 0 for clean TAS start
            snapshots[0]?.let { Native.unserialize(it) }
            audioTrack?.release(); audioTrack = null; audioRate = 0; discardAudio()
            toast(L.t("ROM geladen: $name", "ROM loaded: $name")); refresh()
        } else toast(L.t("ROM laden fehlgeschlagen: ${Native.lastError()}", "Failed to load ROM: ${Native.lastError()}"))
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
        persistFrame()
        // Refresh the saved session state occasionally so a kill during
        // play still restores near-instantly (not every frame: serialize
        // + 0.8 MB write is too expensive for that).
        if (frame % 6000 == 0) persistFrame(force = true)
    }
    // Persist the current frame so the next session resumes here.
    // Throttled to every 120 frames during play; forced on pause.
    private fun persistFrame(force: Boolean = false) {
        if (!romLoaded || seeking) return
        if (!force && (frame % 120 != 0 || frame == lastPersistedFrame)) return
        lastPersistedFrame = frame
        getSharedPreferences("settings", MODE_PRIVATE).edit()
            .putInt("frame", frame)
            .putString("frameRom", movie.romName)
            .putInt("frameMovieLen", movie.inputs.size)
            .apply()
        // On pause/close also store the full core state, so the next
        // start restores instantly instead of replaying the whole movie.
        if (force) runCatching {
            Native.serialize()?.let { state ->
                File(filesDir, "session.state").writeBytes(state)
                File(filesDir, "session.meta").writeText(
                    "$frame\n${movie.romName}\n${movie.inputs.size}")
            }
        }
    }
    private fun clearSavedFrame() {
        lastPersistedFrame = -1
        getSharedPreferences("settings", MODE_PRIVATE).edit()
            .remove("frame").remove("frameRom").remove("frameMovieLen").apply()
        runCatching { File(filesDir, "session.state").delete() }
        runCatching { File(filesDir, "session.meta").delete() }
    }
    // Instant restore from the saved core state if it matches; otherwise
    // fall back to a chunked async seek (UI stays responsive).
    private fun restoreSession(target: Int) {
        val meta = runCatching { File(filesDir, "session.meta").readLines() }.getOrNull()
        val stateFile = File(filesDir, "session.state")
        val stateFrame = meta?.getOrNull(0)?.toIntOrNull() ?: -1
        if (meta != null && stateFile.exists() && stateFrame in 0..target &&
            meta.getOrNull(1) == movie.romName &&
            meta.getOrNull(2)?.toIntOrNull() == movie.inputs.size) {
            val ok = runCatching {
                Native.unserialize(stateFile.readBytes()); true
            }.getOrDefault(false)
            if (ok) {
                frame = stateFrame
                snapshots.keys.removeAll { it > frame }
                snapshotAt(frame)
                discardAudio(); flushAudio(); refresh()
                if (frame < target) seekTo(target) else lastPersistedFrame = frame
                return
            }
        }
        seekTo(target)
    }
    private fun seekTo(targetIn: Int) {
        if (!romLoaded || seeking) return
        val target = targetIn.coerceIn(0, movie.inputs.size)
        // Only rewind via snapshot when going backwards or far forwards;
        // small forward seeks just run from the current state.
        if (target < frame || target - frame > 600) {
            val base = snapshots.keys.lastOrNull { it <= target } ?: 0
            if (base < frame || target < frame) {
                snapshots[base]?.let { Native.unserialize(it) }
                frame = base
            }
        }
        if (target - frame <= 600) {
            while (frame < target) { Native.runFrame(movie.get(frame)); frame++ }
            discardAudio(); flushAudio(); refresh(); return
        }
        // Long seek: chunked on the main handler with a time budget,
        // progress in the info line, Play button cancels. No snapshot
        // every 120 frames (serialize is expensive); every 6000 only.
        seeking = true; seekTarget = target; playing = false
        playBtn.text = L.t("✕ Abbrechen", "✕ Cancel")
        val chunk = object : Runnable {
            override fun run() {
                if (!seeking) return
                val deadline = System.nanoTime() + 12_000_000L
                while (frame < seekTarget && System.nanoTime() < deadline) {
                    if (frame % 6000 == 0 && !snapshots.containsKey(frame)) snapshotAt(frame)
                    Native.runFrame(movie.get(frame)); frame++
                }
                discardAudio()
                if (frame >= seekTarget) {
                    seeking = false
                    snapshotAt(frame)
                    lastPersistedFrame = frame
                    updateLabels(); flushAudio(); refresh()
                } else {
                    info.text = L.t("Wiederherstellen… Frame $frame / $seekTarget (✕ = Abbrechen)",
                        "Restoring… frame $frame / $seekTarget (✕ = cancel)")
                    piano.currentFrame = frame; piano.invalidate()
                    handler.postDelayed(this, 1)
                }
            }
        }
        handler.post(chunk)
    }
    private fun cancelSeek() {
        if (!seeking) return
        seeking = false
        snapshotAt(frame)
        updateLabels(); discardAudio(); flushAudio(); refresh()
        persistFrame(force = true)
    }
    private fun togglePlay() {
        if (seeking) { cancelSeek(); return }
        if (!romLoaded) { toast(L.t("Erst ROM laden", "Load a ROM first")); return }
        if (!playing && recordMode && frame < movie.inputs.size) {
            // Protect existing inputs: Play over already-recorded frames is
            // playback, not rerecording. REC can be re-enabled explicitly
            // during playback if overwriting is really intended.
            recordMode = false
            toast(L.t("PLAYBACK: Inputs bleiben erhalten", "PLAYBACK: inputs are kept"))
        }
        playing = !playing; lastTick = 0; accumulator = 0.0
        if (playing) handler.post(tick) else { autosave(); persistFrame(force = true) }
        updateLabels()
    }
    private fun pause() {
        if (playing) { playing = false; updateLabels(); autosave() }
        persistFrame(force = true)
        flushAudio()
    }
    override fun onPause() { super.onPause(); pause() }
    override fun onDestroy() {
        seeking = false; handler.removeCallbacksAndMessages(null)
        audioTrack?.release(); audioTrack = null; super.onDestroy()
    }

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

    // ---- SMW save editor ----
    private fun workingSram(): ByteArray {
        editorSram?.let { return it }
        val fromCore = if (romLoaded) Native.getSram() else null
        val sram = ByteArray(SmwSave.SRAM_SIZE)
        if (fromCore != null)
            System.arraycopy(fromCore, 0, sram, 0, minOf(fromCore.size, sram.size))
        editorSram = sram
        return sram
    }
    private fun backupSram() {
        if (!romLoaded) return
        Native.getSram()?.let { runCatching { File(filesDir, "sram-backup.srm").writeBytes(it) } }
    }
    private fun applySramToGame() {
        if (!romLoaded) { toast(L.t("Erst ROM laden", "Load a ROM first")); return }
        backupSram()
        pause()
        if (!Native.setSram(workingSram())) {
            toast(L.t("SRAM setzen fehlgeschlagen", "Failed to set SRAM")); return
        }
        // Restart from power-on so the game reads the edited files.
        // This invalidates the current movie position/snapshots.
        Native.reset()
        frame = 0; snapshots.clear(); snapshotAt(0); clearSavedFrame()
        discardAudio(); flushAudio(); refresh()
        toast(L.t("Save angewendet + Reset (Backup gespeichert)",
            "Save applied + reset (backup stored)"))
    }
    private fun restoreSramBackup() {
        val f = File(filesDir, "sram-backup.srm")
        if (!f.exists()) { toast(L.t("Kein SRAM-Backup", "No SRAM backup")); return }
        val bytes = f.readBytes()
        val sram = ByteArray(SmwSave.SRAM_SIZE)
        System.arraycopy(bytes, 0, sram, 0, minOf(bytes.size, sram.size))
        editorSram = sram
        applySramToGame()
    }
    private fun applyLiveValues(lives: Int, coins: Int, powerup: Int, item: Int, yoshi: Int) {
        if (!romLoaded) { toast(L.t("Erst ROM laden", "Load a ROM first")); return }
        fun poke(addr: Int, v: Int) = Native.writeRam(addr, byteArrayOf(v.toByte()))
        // SMW does not store these in SRAM; poke Mario's WRAM values.
        poke(0x0DB4, (lives - 1).coerceIn(0, 98)) // Mario lives (stored -1)
        poke(0x0DBE, (lives - 1).coerceIn(0, 98)) // current lives
        poke(0x0DB6, coins.coerceIn(0, 99)); poke(0x0DBF, coins.coerceIn(0, 99))
        poke(0x0DB8, powerup); poke(0x0019, powerup)
        // item box: $0DBC 1=mushroom 2=cape 3=fire; $0DC2 1=mushroom 2=fire 4=cape
        poke(0x0DBC, item)
        poke(0x0DC2, when (item) { 2 -> 4; 3 -> 2; else -> item })
        // Yoshi: 0=none, else colour value (green 0x0A, yellow 4, blue 6, red 8)
        poke(0x0DBA, yoshi); poke(0x13C7, yoshi)
        poke(0x0DC1, if (yoshi != 0) 1 else 0)
        refresh()
        toast(L.t("Live-Werte angewendet", "Live values applied"))
    }
    private fun openSaveEditor() {
        pause()
        val sram = workingSram()
        var fileIdx = 2 // Mario C by default (Frozi's example: file 3)
        var slot = SmwSave.getSlot(sram, fileIdx)
        var lives = 5; var coins = 0; var powerup = 0; var item = 0; var yoshi = 0
        val powerNames = listOf(
            L.t("Klein", "Small"), L.t("Groß", "Big"), "Cape", L.t("Feuer", "Fire"))
        val itemNames = listOf(
            L.t("Leer", "Empty"), L.t("Pilz", "Mushroom"), "Cape", L.t("Feuerblume", "Fire flower"))
        val yoshiNames = listOf(
            L.t("Kein Yoshi", "No Yoshi"), L.t("Grün", "Green"),
            L.t("Gelb", "Yellow"), L.t("Blau", "Blue"), L.t("Rot", "Red"))
        val yoshiValues = intArrayOf(0, 0x0A, 4, 6, 8)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(40, 16, 40, 16)
        }
        fun label(text: String) = TextView(this).apply { this.text = text; textSize = 15f }
        fun cycleBtn(text: () -> String, onClick: () -> Unit): Button {
            val b = Button(this); b.text = text()
            b.setOnClickListener { onClick(); b.text = text() }
            return b
        }
        val status = label("")
        val exitsLabel = label("")
        val exitsBar = SeekBar(this).apply { max = 96 }
        val switchBoxes = Array(4) { CheckBox(this) }
        val switchNames = listOf(
            L.t("🟩 Grüner Switch", "🟩 Green switch"), L.t("🟨 Gelber Switch", "🟨 Yellow switch"),
            L.t("🟦 Blauer Switch", "🟦 Blue switch"), L.t("🟥 Roter Switch", "🟥 Red switch"))
        val starBox = CheckBox(this).apply { text = L.t("★ Star World komplett", "★ Star World complete") }
        val specialBox = CheckBox(this).apply { text = L.t("Special Zone komplett", "Special Zone complete") }
        fun refreshEditor() {
            val empty = SmwSave.isEmpty(slot)
            status.text = if (empty) L.t("File ${fileIdx + 1}: leer", "File ${fileIdx + 1}: empty")
            else L.t(
                "File ${fileIdx + 1}: ${SmwSave.recordedExits(slot)} Exits, Checksumme " +
                    if (SmwSave.checksumValid(slot)) "OK" else "kaputt (wird repariert)",
                "File ${fileIdx + 1}: ${SmwSave.recordedExits(slot)} exits, checksum " +
                    if (SmwSave.checksumValid(slot)) "OK" else "broken (will be repaired)")
            exitsBar.progress = SmwSave.exitCount(slot)
            exitsLabel.text = L.t("Exits: ${exitsBar.progress} / 96", "Exits: ${exitsBar.progress} / 96")
            for (i in 0..3) switchBoxes[i].isChecked = SmwSave.switchOn(slot, i)
            starBox.isChecked = SmwSave.allEventsOn(slot, SmwSave.STAR_EVENTS)
            specialBox.isChecked = SmwSave.allEventsOn(slot, SmwSave.SPECIAL_EVENTS)
        }
        fun commit() { SmwSave.putSlot(sram, fileIdx, slot); refreshEditor() }

        root.addView(cycleBtn({ L.t("File: ${fileIdx + 1} (Mario ${'A' + fileIdx})",
            "File: ${fileIdx + 1} (Mario ${'A' + fileIdx})") }) {
            fileIdx = (fileIdx + 1) % 3; slot = SmwSave.getSlot(sram, fileIdx); refreshEditor()
        })
        root.addView(status)
        root.addView(exitsLabel); root.addView(exitsBar)
        exitsBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                exitsLabel.text = L.t("Exits: $p / 96", "Exits: $p / 96")
                if (fromUser) { SmwSave.setExits(slot, p); commit() }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
        root.addView(row(
            btn(L.t("★ Alle Exits (96)", "★ All exits (96)")) {
                slot = SmwSave.allExitsSlot(); commit() },
            btn(L.t("Neues File", "New file")) { slot = SmwSave.newSlot(); commit() },
            btn(L.t("File löschen", "Erase file")) {
                SmwSave.clearSlot(sram, fileIdx); slot = SmwSave.getSlot(sram, fileIdx)
                refreshEditor() },
        ))
        for (i in 0..3) {
            switchBoxes[i].text = switchNames[i]
            switchBoxes[i].setOnCheckedChangeListener { _, on ->
                if (on != SmwSave.switchOn(slot, i)) { SmwSave.setSwitch(slot, i, on); commit() }
            }
            root.addView(switchBoxes[i])
        }
        starBox.setOnCheckedChangeListener { _, on ->
            if (on != SmwSave.allEventsOn(slot, SmwSave.STAR_EVENTS)) {
                SmwSave.setEvents(slot, SmwSave.STAR_EVENTS, on); commit() } }
        specialBox.setOnCheckedChangeListener { _, on ->
            if (on != SmwSave.allEventsOn(slot, SmwSave.SPECIAL_EVENTS)) {
                SmwSave.setEvents(slot, SmwSave.SPECIAL_EVENTS, on); commit() } }
        root.addView(starBox); root.addView(specialBox)
        root.addView(label(L.t(
            "Leben/Münzen/Power-up/Yoshi stehen nicht im SMW-Save — " +
                "die werden live ins laufende Spiel gesetzt:",
            "Lives/coins/power-up/Yoshi are not in the SMW save — " +
                "these are applied live to the running game:")))
        val livesLabel = label(""); val coinsLabel = label("")
        fun liveLabels() {
            livesLabel.text = L.t("Leben: $lives", "Lives: $lives")
            coinsLabel.text = L.t("Münzen: $coins", "Coins: $coins")
        }
        root.addView(livesLabel)
        root.addView(SeekBar(this).apply {
            max = 98; progress = lives - 1
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, u: Boolean) {
                    lives = p + 1; liveLabels() }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        })
        root.addView(coinsLabel)
        root.addView(SeekBar(this).apply {
            max = 99; progress = coins
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, u: Boolean) {
                    coins = p; liveLabels() }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        })
        liveLabels()
        root.addView(cycleBtn({ L.t("Power-up: ${powerNames[powerup]}", "Power-up: ${powerNames[powerup]}") }) {
            powerup = (powerup + 1) % 4 })
        root.addView(cycleBtn({ L.t("Item-Box: ${itemNames[item]}", "Item box: ${itemNames[item]}") }) {
            item = (item + 1) % 4 })
        var yoshiIdx = 0
        root.addView(cycleBtn({ "Yoshi: ${yoshiNames[yoshiIdx]}" }) {
            yoshiIdx = (yoshiIdx + 1) % yoshiNames.size; yoshi = yoshiValues[yoshiIdx] })
        root.addView(btn(L.t("Live-Werte anwenden", "Apply live values")) {
            applyLiveValues(lives, coins, powerup, item, yoshi) })
        refreshEditor()
        AlertDialog.Builder(this)
            .setTitle(L.t("🍄 SMW Save-Editor", "🍄 SMW save editor"))
            .setView(ScrollView(this).apply { addView(root) })
            .setPositiveButton(L.t("Anwenden + Reset", "Apply + reset")) { _, _ ->
                commit(); applySramToGame() }
            .setNeutralButton(L.t("Nur speichern (.srm)", "Keep for .srm export")) { _, _ -> commit() }
            .setNegativeButton(L.t("Abbrechen", "Cancel"), null)
            .show()
    }

    // ---- savestate slots ----
    private fun saveSlot() {
        if (!romLoaded) return
        val state = Native.serialize() ?: run { toast(L.t("Serialize fehlgeschlagen", "Serialize failed")); return }
        File(filesDir, "slot$slot.state").writeBytes(state)
        File(filesDir, "slot$slot.meta").writeText("$frame\n${movie.toJson()}")
        toast(L.t("Slot $slot gespeichert (Frame $frame)", "Slot $slot saved (frame $frame)"))
    }
    private fun loadSlot() {
        val sf = File(filesDir, "slot$slot.state"); val mf = File(filesDir, "slot$slot.meta")
        if (!sf.exists()) { toast(L.t("Slot $slot leer", "Slot $slot is empty")); return }
        pause()
        if (Native.unserialize(sf.readBytes())) {
            val lines = mf.readText().split("\n", limit = 2)
            frame = lines[0].toIntOrNull() ?: 0
            if (lines.size > 1) runCatching { movie.loadJson(lines[1]) }
            snapshots.keys.removeAll { it > frame }; snapshotAt(frame)
            toast(L.t("Slot $slot geladen (Frame $frame)", "Slot $slot loaded (frame $frame)")); refresh()
        } else toast(L.t("Load fehlgeschlagen", "Load failed"))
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
                    pause(); movie.loadJson(text); snapshots.keys.removeAll { it > 0 }; clearSavedFrame()
                    seekTo(0); toast(L.t("Movie geladen: ${movie.inputs.size} Frames", "Movie loaded: ${movie.inputs.size} frames"))
                }
                REQ_MOVIE_SAVE -> contentResolver.openOutputStream(uri)!!.use {
                    it.write(movie.toJson().toByteArray()) }
                REQ_SMV -> contentResolver.openOutputStream(uri)!!.use { it.write(movie.toSmv()) }
                REQ_SMV_LOAD -> {
                    val bytes = contentResolver.openInputStream(uri)!!.readBytes()
                    pause(); movie.loadSmv(bytes); snapshots.keys.removeAll { it > 0 }; clearSavedFrame()
                    seekTo(0)
                    toast(L.t(".smv geladen: ${movie.inputs.size} Frames",
                        ".smv loaded: ${movie.inputs.size} frames"))
                }
                REQ_SRM_LOAD -> {
                    val bytes = contentResolver.openInputStream(uri)!!.readBytes()
                    require(bytes.size >= 0x360) { ".srm too small (${bytes.size} bytes)" }
                    val sram = ByteArray(SmwSave.SRAM_SIZE)
                    System.arraycopy(bytes, 0, sram, 0, minOf(bytes.size, sram.size))
                    editorSram = sram
                    toast(L.t(".srm geladen — Save-Editor öffnen zum Anwenden",
                        ".srm loaded — open the save editor to apply"))
                    openSaveEditor()
                }
                REQ_SRM_SAVE -> contentResolver.openOutputStream(uri, "wt")!!.use {
                    it.write(workingSram()) }
                REQ_VIDEO -> { exportVideo(uri); return }
            }
        }.onFailure { toast(L.t("Fehler: ${it.message}", "Error: ${it.message}")) }
        refresh()
    }
    // ---- video export (background, cancelable, progress dialog) ----
    private fun exportVideo(uri: Uri) {
        pause()
        val savedState = Native.serialize()
        val savedFrame = frame
        // filesDir, not cacheDir: the system may purge cache files under
        // storage pressure, unlinking the file under the muxer (0 bytes).
        val tmp = File(filesDir, "export.mp4")
        val progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = movie.inputs.size; setPadding(48, 32, 48, 8)
        }
        val label = TextView(this).apply { setPadding(48, 8, 48, 24) }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; addView(progress); addView(label)
        }
        lateinit var exporter: VideoExporter
        val dialog = AlertDialog.Builder(this)
            .setTitle(L.t("🎬 Video rendern…", "🎬 Rendering video…"))
            .setView(container).setCancelable(false)
            .setNegativeButton(L.t("Abbrechen", "Cancel")) { _, _ -> exporter.cancelled.set(true) }
            .show()
        exporter = VideoExporter(movie, tmp, resetCore = {
            // Rewind before each encode attempt (codec fallback retry).
            snapshots[0]?.let { Native.unserialize(it) }
            discardAudio()
        }) { done, total ->
            runOnUiThread {
                progress.progress = done
                label.text = L.t("Frame $done / $total", "Frame $done / $total")
            }
        }
        Thread {
            var ok = false; var error: String? = null
            try {
                snapshots[0]?.let { Native.unserialize(it) }
                discardAudio()
                ok = exporter.export()
                if (ok) {
                    val expected = tmp.length()
                    var copied = 0L
                    // "wt" truncates an existing target file first.
                    contentResolver.openOutputStream(uri, "wt")!!.use { out ->
                        tmp.inputStream().use { copied = it.copyTo(out) }
                        out.flush()
                    }
                    if (copied != expected || expected < 1024) {
                        ok = false
                        error = "copy to target failed ($copied of $expected bytes)"
                    }
                }
            } catch (e: Exception) { error = e.message }
            // Only delete the rendered file after a verified copy; on
            // failure keep it so a good render is never thrown away.
            if (ok) tmp.delete()
            runOnUiThread {
                dialog.dismiss()
                if (savedState != null) Native.unserialize(savedState)
                frame = savedFrame; discardAudio(); flushAudio(); refresh()
                if (ok) toast(L.t("🎬 Video exportiert", "🎬 Video exported"))
                else if (exporter.cancelled.get())
                    toast(L.t("Export abgebrochen", "Export cancelled"))
                else AlertDialog.Builder(this)
                    .setTitle(L.t("Export fehlgeschlagen", "Export failed"))
                    .setMessage(error ?: exporter.lastError ?: "unknown error")
                    .setPositiveButton("OK", null).show()
            }
        }.start()
    }

    companion object {
        const val REQ_ROM = 1; const val REQ_MOVIE_LOAD = 2
        const val REQ_MOVIE_SAVE = 3; const val REQ_SMV = 4
        const val REQ_SMV_LOAD = 5; const val REQ_VIDEO = 6
        const val REQ_SRM_LOAD = 7; const val REQ_SRM_SAVE = 8
    }
}
