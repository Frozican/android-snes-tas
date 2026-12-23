# Android SNES TAS 🍄

A Chimera-like TAS tool for your phone: load an SNES ROM, play frame by
frame, edit inputs in a piano roll, and save your movie.

## Features (v0.13)
- Load a ROM via file picker (your own `.sfc`/`.smc`, copied internally)
- Play/pause, frame advance, rewind (−60 frames), reset/seek
- Speed 0.25× / 0.5× / 1× / 2× / 4× / 10×
- Resumes at the frame from your last session
- REC mode (on-screen gamepad, inputs recorded per frame)
  and PLAYBACK mode (plays the movie back; Play never overwrites inputs)
- **Piano roll** (vertical, portrait): columns = 12 buttons
  (B Y Select Start ↑ ↓ ← → A X L R), rows = frames going down.
  Tap/drag a cell to set/clear an input, tap a frame number to seek,
  drag the header/numbers to scroll, zoom +/−, playhead follows playback
- Savestates: 4 slots (state + frame + movie), plus automatic
  snapshots every 120 frames for seek/rewind
- Input display + RAM watch (SMW: Mario X/Y, X/Y speed, game mode)
- Save/load movies as JSON
- **Import and export Snes9x `.smv`** movies (v1.43/v1.51 layout,
  controller 1; sync in Snes9x-rr is **not guaranteed** because
  libretro-snes9x timing can differ)
- **Video export**: render the movie to MP4 (H.264 + AAC, 512×448,
  60 fps, nearest-neighbor upscale, with sound), in the background
  with progress bar and cancel button
- **SMW save editor** (☰ menu): edit Mario A/B/C files — exits 0–96
  (incl. all-exits ★96 preset), switch palaces, Star World / Special
  Zone completion, new/erase file, checksum auto-repair, primary +
  backup slot copies, `.srm` import/export, SRAM backup/restore.
  Applying writes the SRAM to the core and resets. Lives/coins/
  power-up/item box/Yoshi are not stored in SMW SRAM, so those are
  applied live to the running game instead.
- ☰ hamburger menu (drawer): ROM/movie/savestates/settings
- Sound (AudioTrack, toggle in menu), app icon
- **Language switch German/English** in the menu settings (persistent,
  default German)
- Movie autosave; ROM + movie are restored on startup

## Limitations
- 1 controller only, NTSC assumption (60 fps)
- Core: snes9x (libretro, arm64-v8a + x86_64), custom JNI frontend
- No Lua, no TAS search — you TAS yourself 😉

## Building
First run `./fetch-core.sh` (downloads the snes9x core), then open the
project in Android Studio and run it. Or use Gradle:
`gradle assembleDebug` (generate the wrapper once with `gradle wrapper`
if it is missing).

CI builds the APK via GitHub Actions on every push to `main` and
publishes it as a release automatically.

## Movie format (JSON)
```json
{"format":"android-snes-tas","version":1,"rom":"game.sfc",
 "buttons":["B","Y","Select","Start","Up","Down","Left","Right","A","X","L","R"],
 "inputs":[0,0,128]}
```
`inputs[i]` is the bitmask for frame `i`; bit `j` is `buttons[j]`.

## License / Credits
Own code: MIT. snes9x core: see the snes9x license (non-commercial).
No ROMs included — bring your own.
