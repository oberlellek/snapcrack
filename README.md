# Snapcrack

Eine schlanke, private Snap-App für den Freundeskreis: Kamera auf, Filter drauf, Foto oder Video an Freunde schicken.
Flüssig, ohne Werbung, ohne Feed, Ende-zu-Ende-verschlüsselt und so viel wie möglich lokal auf dem Handy.

> **Status: Phase 2.** Kamera mit Filtern, Freunde, Ende-zu-Ende-verschlüsselte Snaps und Chat, Lese-, Screenshot- und
> Speicher-Benachrichtigungen. Der Server ist ein kleiner selbst gehosteter Briefkasten ([`deploy/`](deploy/README.md)).

## Loslegen

1. **Server aufsetzen:** siehe [`deploy/README.md`](deploy/README.md) (Docker Compose + Ansible + nginx).
2. **App installieren** (siehe unten) und unten links auf das Chat-Symbol tippen. Unter GrapheneOS muss die Berechtigung
   „Netzwerk“ an sein; fehlt sie, zeigt die App einen Hinweis mit Knopf dorthin.
3. **Konto erstellen:** Server-Adresse (z. B. `snap.example.org`), Benutzername und den Einladungscode deines Servers eingeben.
4. **Freunde hinzufügen:** In „Chats“ oben auf das Person-Symbol → Benutzername eingeben. Anfragen an dich erscheinen direkt oben in „Chats“.
   Wer einen Freund entfernt, löscht damit den kompletten Chat, auf beiden Handys.
5. **Push-Benachrichtigungen:** [ntfy](https://ntfy.sh) installieren (F-Droid oder Play Store), dann in Snapcrack unter
   *Einstellungen → Push einrichten*. Ohne ntfy kommen neue Snaps beim Öffnen der App und etwa alle 30 Minuten.
6. **Sicherheitsnummer vergleichen:** im Chat über ⓘ. Ist sie auf beiden Handys gleich, kann niemand mitlesen, auch nicht der Server.

## Installieren

* **Neuester Build vom `main`-Branch:** [`snapcrack.apk`](../../releases/download/latest-build/snapcrack.apk) direkt auf dem Handy herunterladen und öffnen.
  Android fragt einmal nach der Erlaubnis, Apps aus dieser Quelle zu installieren.
* **Build eines bestimmten Commits oder Branches:** unter *Actions* den Lauf öffnen, Artefakt `snapcrack-<nr>` herunterladen (ZIP mit `snapcrack.apk`, `snapcrack-debug.apk` und `snapcrack-matrix.apk`).
* Tipp für automatische Updates: [Obtainium](https://github.com/ImranR98/Obtainium) mit der Repo-URL und „Pre-Releases einbeziehen“.

`snapcrack.apk` ist der optimierte Release-Build: **damit Performance testen.**
`snapcrack-debug.apk` lässt sich parallel installieren (eigenes Icon-Label, Paket `…snapcrack.debug`). Er ist deutlich langsamer und nur zur Fehlersuche gedacht.

## Matrix-Testversion („Snapcrack Matrix“)

Eine zweite Variante der App, die statt des eigenen Briefkasten-Servers das [Matrix](https://matrix.org)-Protokoll nutzt
(Synapse als Server, Verschlüsselung und Sync über das [Matrix Rust SDK](https://github.com/matrix-org/matrix-rust-sdk)).
Kamera, Filter, Chats und Snap-Viewer sind dieselben. Sie lässt sich **parallel** zur normalen App installieren
(Paket `…snapcrack.matrix`): [`snapcrack-matrix.apk`](../../releases/download/latest-build/snapcrack-matrix.apk).

**Was anders ist**

* **Konto mit Passwort, mehrere Geräte.** Auf einem weiteren Handy mit Benutzername und Passwort anmelden; danach das
  neue Gerät auf einem schon angemeldeten bestätigen: Dort erscheint eine Anfrage, beide zeigen 7 Emojis, die man
  vergleicht. Ohne anderes Gerät geht es mit dem **Wiederherstellungsschlüssel**, den die App beim Anlegen des Kontos
  einmal anzeigt. Erst bestätigte Geräte bekommen die Schlüssel für neue Snaps, und Freunde vertrauen ihnen.
* **Neu installieren / Handy verloren:** einfach wieder anmelden und mit dem anderen Gerät oder dem Schlüssel bestätigen.
* **Freunde verifizieren** per Emoji-Vergleich (Freundes-Details), statt die Sicherheitsnummer abzulesen.
* **Löschen:** Ein angesehener Snap wird auf dem Server gelöscht (Redaction). Alles andere löscht der Server nach
  7 Tagen. Ansehen auf einem Gerät gilt für alle Geräte des Kontos.
* **Der Server weiß mehr als der Briefkasten:** wer mit wem in einem Raum ist, wann Nachrichten kommen, welche Geräte
  ein Konto hat. Inhalte, Bilder und Dateinamen bleiben Ende-zu-Ende-verschlüsselt.
* Die APK ist größer (~58 MB statt ~7 MB), weil das Matrix SDK als native Bibliothek mitkommt.

Einrichten: Server siehe [`deploy/README.md`](deploy/README.md#matrix-homeserver-für-die-testversion-snapcrack-matrix),
in der App „Konto erstellen“ mit Matrix-Server, Benutzername, Passwort und Registrierungs-Token.

## Bedienung

| Geste | Aktion |
|---|---|
| Auslöser **tippen** | Foto (direkt aus der gefilterten Vorschau, ohne Auslöseverzögerung) |
| Auslöser **halten** | Video (max. 60 s), loslassen beendet |
| Beim Halten **nach oben wischen** | Zoom während der Aufnahme |
| Vorschau **links/rechts wischen** | Filter wechseln |
| Vorschau **tippen** oder zoomen | Fokus und Zoom-Tasten 0,5× / 1× / 2× einblenden |
| Unten rechts | Kamera wechseln |
| Vor dem Senden | Foto: Anzeigedauer (3/5/10 s/∞) · Video: einmal abspielen oder 🔁 Schleife |
| Angesehenen Snap im Chat antippen | einmal wiederholen (bis 24 h danach, dann wird er gelöscht) |
| **Zwei Finger** | Zoom |
| **Tippen** in die Vorschau | Fokus/Belichtung auf diesen Punkt |
| **Doppeltippen** | Kamera wechseln |

Oben links: Blitz (hinten: Taschenlampe, vorne: weißer Bildschirm) und 30/60 fps. Oben rechts: Diagnose-Overlay und Kamerawechsel.

## Was beim Testen interessant ist

Das **Diagnose-Overlay** (ⓘ) zeigt live:

* **Vorschau-fps:** wie viele Bilder pro Sekunde die Filter-Pipeline tatsächlich schafft. Ziel: 60 bzw. 30, auch mit Filtern wie *VHS* oder *Comic*.
* **Modus:** ob 60 fps fix gebunden wurde oder das Gerät zurückfallen musste und ob die Filter aktiv sind.
* **fps Kamera / fps Session:** welche Bildraten die Kamera meldet und welche davon in unserer Kombination (Vorschau + Video + Filter) erlaubt sind.
  Fehlt dort „60“, gibt der Hersteller 60 fps für Drittanbieter-Apps nicht frei.
* **Stream-, Video- und Fotoauflösung**, **GPU-Name**.

Nach einer Videoaufnahme zeigt die Vorschau oben links die **technischen Daten der Datei**: Auflösung, echte fps, Bitrate, Tonformat (Codec, kbit/s, Mono/Stereo).
Damit lässt sich die Tonqualität direkt mit Snapchat vergleichen.

Stürzt die App ab, erscheint beim nächsten Start der Fehlerbericht zum Kopieren. Den einfach weiterschicken.

## Wie Snaps verschickt werden

1. Die App verschlüsselt Foto oder Video mit einem neuen Zufallsschlüssel (AES-256-GCM, gestreamt) und lädt die Datei **einmal** hoch.
2. Für jeden Empfänger packt sie den Schlüssel und die Infos (Foto/Video, Anzeigedauer) in einen „Umschlag“.
   Der Umschlag wird mit dem eigenen Ed25519-Schlüssel signiert und mit HPKE (X25519 + ChaCha20-Poly1305) für genau diesen Empfänger verschlüsselt.
3. Der Server weckt den Empfänger per ntfy (ohne Inhalt) oder per Live-Verbindung, wenn die App offen ist.
4. Das Handy des Empfängers holt Umschlag und Datei, prüft die Signatur, entschlüsselt alles und **bestätigt den Empfang**.
   Der Server löscht beides sofort. Was nie abgeholt wird, löscht er nach 7 Tagen.
5. Nach dem Ansehen kann man den Snap einmal wiederholen (innerhalb von 24 h); danach löscht die App ihn auch auf dem Handy,
   außer er wurde gespeichert. Der Absender erfährt „geöffnet“, „nochmal angesehen“, „Screenshot“ (Android 14+) oder
   „gespeichert“, ebenfalls Ende-zu-Ende-verschlüsselt.

Chats bleiben nur lokal auf den Handys. Private Schlüssel und der Login-Token liegen verschlüsselt mit einem Schlüssel aus dem Android-Keystore.

## Technik

* **Kotlin + Jetpack Compose**, nur Android (iOS ist für später).
  Keine Google-Play-Dienste nötig, läuft also auch auf GrapheneOS und ist F-Droid-tauglich.
* **CameraX 1.7** mit einem eigenen `SurfaceProcessor` (`camera/gl/`):
  Das Kamerabild wird als GPU-Textur durch einen OpenGL-ES-Shader gezogen und landet von dort direkt in Vorschau, Video-Encoder und Fotoaufnahme.
  Kein Umweg über die CPU, was du siehst, wird auch aufgenommen.
* **Filter** sind kleine GLSL-Funktionen in [`Filters.kt`](app/src/main/java/io/github/oberlellek/snapcrack/camera/filter/Filters.kt). Ein neuer Filter ist ein neuer Eintrag in der Liste.
* **Video:** 1080p, 60 fps wenn das Gerät es in dieser Kombination kann (sonst automatisch), H.264 mit 16 bzw. 10 Mbit/s.
* **Ton:** Mikrofonquelle `CAMCORDER` (nicht das Telefonie-Profil mit aggressiver Rauschunterdrückung), AAC mit 192 kbit/s, Stereo wenn verfügbar.
* Aufnahmen liegen nur im App-Cache, bis man sie speichert, verschickt oder verwirft. Keine Cloud-Backups (`data_extraction_rules.xml`).
* **Verschlüsselung:** [Tink](https://github.com/tink-crypto/tink-java) (`crypto/Crypto.kt`), **Netz:** OkHttp + kotlinx.serialization (`net/Api.kt`),
  **Chats:** lokales SQLite (`data/Db.kt`), **Push:** [UnifiedPush](https://unifiedpush.org) (`messaging/Background.kt`).
* **Server:** Go + SQLite, siehe [`server/`](server) und [`deploy/`](deploy/README.md).

## Bauen

```bash
./gradlew assembleClassicRelease   # app/build/outputs/apk/classic/release/app-classic-release.apk
./gradlew assembleMatrixRelease    # Matrix-Testversion
./gradlew testClassicDebugUnitTest testMatrixDebugUnitTest lintClassicDebug lintMatrixDebug
```

Die App gibt es in zwei Varianten (Product Flavors): `classic` mit eigenem Server und `matrix`. Gemeinsamer Code
liegt in `app/src/main`, der jeweilige `Messenger` und die Bildschirme für Konto und Einstellungen in `app/src/classic`
bzw. `app/src/matrix`.

Mit laufendem Server testen die Integrationstests das komplette Protokoll, inklusive zweier simulierter Handys (Robolectric):

```bash
(cd server && SNAPCRACK_DATA_DIR=/tmp/snapcrack SNAPCRACK_INVITE_CODE=integration-invite SNAPCRACK_LISTEN=127.0.0.1:18080 go run .) &
SNAPCRACK_TEST_SERVER=http://127.0.0.1:18080 SNAPCRACK_TEST_INVITE=integration-invite ./gradlew testClassicDebugUnitTest
```

Für die Matrix-Variante: `SNAPCRACK_TEST_MATRIX=http://127.0.0.1:8089 SNAPCRACK_TEST_MATRIX_TOKEN=<token> ./gradlew testMatrixDebugUnitTest`
gegen einen Synapse, und der Gerätetest (zwei Freunde, Snaps, zweites Gerät per Emoji-Vergleich) auf Emulator oder Handy:

```bash
./gradlew connectedMatrixDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.matrixServer=http://10.0.2.2:8089 \
  -Pandroid.testInstrumentationRunnerArguments.matrixToken=<token>
```

Benötigt JDK 21 und das Android SDK (Plattform `android-37.2`).

### CI

[`.github/workflows/android.yml`](.github/workflows/android.yml) baut bei jedem Push die APKs beider Varianten, startet einen Testserver, führt alle Tests
(inklusive Integrationstests) und Lint aus und prüft alle Shader mit `glslangValidator`. Ein zweiter Job setzt Synapse mit der
Ansible-Rolle auf und lässt den Matrix-Gerätetest auf einem Android-Emulator laufen.
[`.github/workflows/server.yml`](.github/workflows/server.yml) testet den Server, baut das Docker-Image, prüft das Ansible-Playbook und spielt das
komplette Deployment (Server, ntfy, Synapse, nginx, fail2ban) auf dem Runner durch.
Auf `main` wird außerdem das Pre-Release `latest-build` mit den aktuellen APKs ersetzt.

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
2. **Senden & Empfangen** ✅ Konten, Freunde, Ende-zu-Ende-verschlüsselte Snaps und Text-Chat, Löschen nach Zustellung,
   Benachrichtigung bei Screenshot und beim Speichern, Push über UnifiedPush/ntfy
   * offen: Freunde per QR-Code, Variante mit Google-Push (FCM) für Freunde ohne ntfy
3. **Musik:** eigene lokale Tracks unter Snaps legen (Ausschnitt wählen, Lautstärke mischen)
4. **Gesichtsfilter** (MediaPipe, läuft ohne Google-Dienste) und Verzerrungen
5. iOS
