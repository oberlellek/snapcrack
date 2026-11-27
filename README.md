# Snapcrack

Eine schlanke, private Snap-App für den Freundeskreis: Kamera auf, Filter drauf, Foto oder Video an Freunde schicken.
Flüssig, ohne Werbung, ohne Feed, Ende-zu-Ende-verschlüsselt und so viel wie möglich lokal auf dem Handy.

> **Status: Kamera-Prototyp (Phase 1).** Aufnehmen, Filter und Speichern funktionieren. Senden, Freunde und Chat kommen in Phase 2.

## Installieren

* **Neuester Build vom `main`-Branch:** [`snapcrack.apk`](../../releases/download/latest-build/snapcrack.apk) direkt auf dem Handy herunterladen und öffnen.
  Android fragt einmal nach der Erlaubnis, Apps aus dieser Quelle zu installieren.
* **Build eines bestimmten Commits oder Branches:** unter *Actions* den Lauf öffnen, Artefakt `snapcrack-<nr>` herunterladen (ZIP mit `snapcrack.apk` und `snapcrack-debug.apk`).
* Tipp für automatische Updates: [Obtainium](https://github.com/ImranR98/Obtainium) mit der Repo-URL und „Pre-Releases einbeziehen“.

`snapcrack.apk` ist der optimierte Release-Build: **damit Performance testen.**
`snapcrack-debug.apk` lässt sich parallel installieren (eigenes Icon-Label, Paket `…snapcrack.debug`). Er ist deutlich langsamer und nur zur Fehlersuche gedacht.

## Bedienung

| Geste | Aktion |
|---|---|
| Auslöser **tippen** | Foto |
| Auslöser **halten** | Video (max. 60 s), loslassen beendet |
| Beim Halten **nach oben wischen** | Zoom während der Aufnahme |
| Vorschau **links/rechts wischen** | Filter wechseln |
| **Zwei Finger** | Zoom |
| **Tippen** in die Vorschau | Fokus/Belichtung auf diesen Punkt |
| **Doppeltippen** | Kamera wechseln |

Oben links: Blitz (hinten: Taschenlampe, vorne: weißer Bildschirm) und 30/60 fps. Oben rechts: Diagnose-Overlay und Kamerawechsel.

## Was beim Testen interessant ist

Das **Diagnose-Overlay** (ⓘ) zeigt live:

* **Vorschau-fps:** wie viele Bilder pro Sekunde die Filter-Pipeline tatsächlich schafft. Ziel: 60 bzw. 30, auch mit Filtern wie *VHS* oder *Comic*.
* **Modus:** ob 60 fps fix gebunden wurde oder das Gerät zurückfallen musste und ob die Filter aktiv sind.
* **Stream-, Video- und Fotoauflösung**, **GPU-Name**.

Nach einer Videoaufnahme zeigt die Vorschau oben links die **technischen Daten der Datei**: Auflösung, echte fps, Bitrate, Tonformat (Codec, kbit/s, Mono/Stereo).
Damit lässt sich die Tonqualität direkt mit Snapchat vergleichen.

Stürzt die App ab, erscheint beim nächsten Start der Fehlerbericht zum Kopieren. Den einfach weiterschicken.

## Technik

* **Kotlin + Jetpack Compose**, nur Android (iOS ist für später).
  Keine Google-Play-Dienste nötig, läuft also auch auf GrapheneOS und ist F-Droid-tauglich.
* **CameraX 1.7** mit einem eigenen `SurfaceProcessor` (`camera/gl/`):
  Das Kamerabild wird als GPU-Textur durch einen OpenGL-ES-Shader gezogen und landet von dort direkt in Vorschau, Video-Encoder und Fotoaufnahme.
  Kein Umweg über die CPU, was du siehst, wird auch aufgenommen.
* **Filter** sind kleine GLSL-Funktionen in [`Filters.kt`](app/src/main/java/io/github/oberlellek/snapcrack/camera/filter/Filters.kt). Ein neuer Filter ist ein neuer Eintrag in der Liste.
* **Video:** 1080p, 60 fps wenn das Gerät es in dieser Kombination kann (sonst automatisch), H.264 mit 16 bzw. 10 Mbit/s.
* **Ton:** Mikrofonquelle `CAMCORDER` (nicht das Telefonie-Profil mit aggressiver Rauschunterdrückung), AAC mit 192 kbit/s, Stereo wenn verfügbar.
* Aufnahmen liegen nur im App-Cache, bis man sie speichert oder verwirft. Keine Cloud-Backups (`data_extraction_rules.xml`).

## Bauen

```bash
./gradlew assembleRelease        # app/build/outputs/apk/release/app-release.apk
./gradlew testDebugUnitTest lintDebug
```

Benötigt JDK 21 und das Android SDK (Plattform `android-37.2`).

### CI

[`.github/workflows/android.yml`](.github/workflows/android.yml) baut bei jedem Push beide APKs, führt Tests und Lint aus und prüft alle Shader mit `glslangValidator`.
Auf `main` wird außerdem das Pre-Release `latest-build` mit der aktuellen APK ersetzt.

### Signatur

Damit Updates sich über die vorherige Version installieren lassen, muss jede APK mit demselben Schlüssel signiert sein.

* **Standard:** der Dev-Schlüssel [`app/signing/dev.keystore`](app/signing/) (Passwort `snapcrack-dev`). Er liegt absichtlich im Repo.
  Da das Repo öffentlich ist, kann damit allerdings jeder eine APK signieren, die Android als Update akzeptieren würde.
  Für den Prototyp ist das okay, solange APKs nur aus diesem Repo installiert werden.
* **Eigener privater Schlüssel (empfohlen, bevor Freunde mittesten):** Schlüssel erzeugen und als Repository-Secrets hinterlegen.
  CI nutzt ihn dann automatisch.

  ```bash
  keytool -genkeypair -keystore release.keystore -storetype PKCS12 -alias snapcrack \
    -keyalg RSA -keysize 4096 -validity 36500
  base64 -w0 release.keystore   # Ausgabe als Secret SNAPCRACK_KEYSTORE_BASE64
  ```

  Weitere Secrets: `SNAPCRACK_KEYSTORE_PASSWORD`, `SNAPCRACK_KEY_ALIAS` (`snapcrack`), `SNAPCRACK_KEY_PASSWORD`.
  Den Keystore sicher aufbewahren: Wer ihn verliert, kann keine Updates mehr ausliefern.
  Ein Wechsel vom Dev- zum privaten Schlüssel erfordert einmal Deinstallieren und Neuinstallieren.

## Fahrplan

1. **Kamera-Prototyp** ✅ Filter-Pipeline, Foto/Video, 60 fps, guter Ton, Diagnose
2. **Senden & Empfangen:** Konten, Freunde per Einladungslink/QR, Ende-zu-Ende-verschlüsselte Snaps und Text-Chat,
   Lesebestätigung löscht den Snap sofort vom Server, Benachrichtigung bei Screenshot und beim Speichern
3. **Musik:** eigene lokale Tracks unter Snaps legen (Ausschnitt wählen, Lautstärke mischen)
4. **Gesichtsfilter** (MediaPipe, läuft ohne Google-Dienste) und Verzerrungen
5. iOS
