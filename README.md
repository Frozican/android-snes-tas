# Android SNES TAS 🍄

Chimera-artiges TAS-Tool fürs Handy: SNES-ROM laden, framegenau spielen,
Inputs in einer Piano Roll editieren, Movie speichern.

## Features (v0.3)
- ROM laden per Dateiauswahl (eigene `.sfc`/`.smc`, wird intern kopiert)
- Play/Pause, Frame Advance, Rewind (−60 Frames), Reset/Seek
- Geschwindigkeit 0,25× / 0,5× / 1× / 2× / 4×
- REC-Modus (On-Screen-Gamepad, Inputs werden pro Frame aufgenommen)
  und PLAYBACK-Modus (Movie abspielen)
- **Piano Roll**: Spalten = Frames, Zeilen = 12 Buttons
  (B Y Select Start ↑ ↓ ← → A X L R). Zelle antippen/ziehen = setzen/löschen,
  Frame-Nummern oben antippen = Seek, Header ziehen = scrollen, Zoom +/−,
  Playhead folgt dem aktuellen Frame
- Savestates: 4 Slots (State + Frame + Movie), plus automatische
  Snapshots alle 120 Frames für Seek/Rewind
- Input-Display + RAM-Watch (SMW: Mario X/Y, X/Y-Speed, Gamemode)
- Movie speichern/laden als JSON, Export als Snes9x `.smv` (v1.43,
  reset-anchored; Sync in Snes9x-rr **nicht garantiert**, da libretro-snes9x
  Timing abweichen kann)
- ☰-Menü (Drawer): ROM/Movie/Savestates/Einstellungen
- Ton (AudioTrack, im Menü an/aus), App-Icon
- Autosave des Movies, ROM+Movie werden beim Start wiederhergestellt

## Einschränkungen
- Nur 1 Controller, NTSC-Annahme (60 fps)
- Core: snes9x (libretro, arm64-v8a + x86_64), Frontend eigener JNI-Code
- Kein Lua, kein TAS-Search — du TASst selbst 😉

## Bauen
Erst `./fetch-core.sh` (snes9x-Core laden), dann Android Studio: Projekt öffnen, Run. Oder Gradle:
`./gradlew assembleDebug` (Wrapper einmalig mit `gradle wrapper` erzeugen,
falls nicht vorhanden).

Die hier ausgelieferte APK wurde ohne Gradle gebaut (kotlinc + aapt2 + d8 +
NDK-clang + apksigner), weil die Build-Umgebung kein Java-Netzwerk für
Gradle-Dependencies hatte. Quellcode ist derselbe.

## Movie-Format (JSON)
```json
{"format":"android-snes-tas","version":1,"rom":"game.sfc",
 "buttons":["B","Y","Select","Start","Up","Down","Left","Right","A","X","L","R"],
 "inputs":[0,0,128]}
```
`inputs[i]` = Bitmaske für Frame i, Bit j = `buttons[j]`.

## Lizenz / Credits
Eigener Code: MIT. snes9x-Core: siehe snes9x-Lizenz (nicht-kommerziell).
Keine ROMs enthalten — eigene ROM mitbringen.

CI builds the APK via GitHub Actions and publishes it as a release.
