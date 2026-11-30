# Server betreiben

Der Snapcrack-Server ist ein kleiner Briefkasten: Er speichert nur **Ende-zu-Ende-verschlüsselte** Nachrichten und Dateien,
bis der Empfänger sie abholt und bestätigt. Danach löscht er sie sofort.
Was nie abgeholt wird, löscht er nach der Aufbewahrungszeit (Standard: 7 Tage).

Der Server kennt Benutzernamen, öffentliche Schlüssel, wer mit wem befreundet ist und wann wie große verschlüsselte Nachrichten verschickt werden.
Inhalte, Dateitypen (Foto/Video/Text/Lesebestätigung) und Bilder kann er nicht lesen.

## Bestandteile

| Datei | Zweck |
|---|---|
| [`../server/`](../server) | Go-Server mit SQLite, als Docker-Image gebaut |
| [`docker-compose.yml`](docker-compose.yml) | Server und optional ntfy, nur auf `127.0.0.1` erreichbar |
| [`ansible/snapcrack.yml`](ansible/snapcrack.yml) | Playbook, wendet die Rolle `snapcrack` an |
| [`ansible/roles/snapcrack/`](ansible/roles/snapcrack) | Idempotentes Deployment inklusive nginx-Site, Standardwerte in `defaults/main.yml` |
| [`ansible/roles/snapcrack/templates/snapcrack.nginx.conf.j2`](ansible/roles/snapcrack/templates/snapcrack.nginx.conf.j2) | nginx-Reverse-Proxy (TLS, Uploads, Live-Events) |
| [`ansible/roles/snapcrack/templates/homeserver.yaml.j2`](ansible/roles/snapcrack/templates/homeserver.yaml.j2) | Synapse-Konfiguration für die Matrix-Testversion (optional) |
| [`tests/matrix_smoke.py`](tests/matrix_smoke.py) | Prüft einen laufenden Matrix-Server von außen (auch in der CI) |

## Deployment mit Ansible

Voraussetzungen auf dem Server: Docker mit dem Compose-Plugin (`docker compose`) und nginx.
Zertifikate holst du selbst mit certbot. Das Playbook ruft certbot nie auf, es schaut nur, ob die Zertifikate da sind.
Auf deinem Rechner: `ansible-core`.

```bash
cd deploy/ansible
cp inventory.example.ini inventory.ini
mkdir -p group_vars && cp vars.example.yml group_vars/snapcrack.yml
```

In `inventory.ini` den Server eintragen, in `group_vars/snapcrack.yml` Domain und Einladungscode. Beide Dateien sind git-ignoriert.
Alles, was du dort setzt, überschreibt die Standardwerte der Rolle.
Den Einladungscode am besten verschlüsseln:

```bash
ansible-vault encrypt_string 'mein-langer-einladungscode' --name snapcrack_invite_code
```

Dann:

```bash
ansible-playbook -i inventory.ini snapcrack.yml
```

### Zertifikate (certbot machst du, nginx macht das Playbook)

Beim ersten Lauf gibt es noch kein Zertifikat. Die nginx-Site antwortet dann nur auf Port 80 mit „HTTPS is not set up yet“,
und das Playbook sagt am Ende, für welche Domain das Zertifikat fehlt. Hol es wie gewohnt, z. B. per DNS-Challenge:

```bash
sudo certbot certonly -d snap.example.org --dns-cloudflare --dns-cloudflare-credentials /root/.secrets/cloudflare.ini
```

Mit eigenem ntfy dasselbe für die Push-Domain. Danach das Playbook nochmal laufen lassen, und HTTPS ist aktiv.

Das Playbook sucht `/etc/letsencrypt/live/<name>/fullchain.pem` und `privkey.pem`, wobei `<name>` standardmäßig die Domain ist.
Deckt ein Zertifikat mehrere Domains ab oder ist es ein Wildcard-Zertifikat, setz `snapcrack_cert_name` bzw. `snapcrack_ntfy_cert_name`
auf den Ordnernamen. Fehlt certbots `options-ssl-nginx.conf` (z. B. wenn nur das DNS-Plugin installiert ist), setzt die Site selbst TLS 1.2/1.3.

Nach einer automatischen Verlängerung muss nginx das neue Zertifikat laden. Dafür legt das Playbook
`/etc/letsencrypt/renewal-hooks/deploy/snapcrack-reload-nginx.sh` an, sofern der Ordner existiert. Abschalten mit `snapcrack_certbot_reload_hook: false`.

Wichtig: `certbot certonly` verwenden, nicht `certbot --nginx` ohne `certonly`. Sonst schreibt certbot in die vom Playbook verwaltete Datei.
Für die HTTP-Challenge statt DNS: `snapcrack_acme_webroot: /var/www/certbot` setzen und `certbot certonly --webroot -w /var/www/certbot -d …` nehmen.

Wenn du nginx lieber komplett selbst pflegst: `snapcrack_manage_nginx: false` setzen und die Vorlage als Vorlage nehmen.

Nur den nginx-Teil ausführen bzw. vorher ansehen, was sich ändern würde:

```bash
ansible-playbook -i inventory.ini snapcrack.yml --tags nginx
```

```bash
ansible-playbook -i inventory.ini snapcrack.yml --check --diff
```

### Was das Playbook tut

1. Legt `/opt/snapcrack` an und kopiert Server-Quellcode und `docker-compose.yml` hinein.
2. Schreibt `.env` und `server.env` (nur für root lesbar).
3. `docker compose up -d --build`: Das Image wird auf dem Server gebaut, keine Registry nötig.
4. Wartet, bis `http://127.0.0.1:8087/healthz` antwortet.
5. Schreibt die nginx-Site (mit HTTPS, sobald die Zertifikate da sind), testet sie mit `nginx -t` und lädt nginx neu.

Updates: Repo aktualisieren und das Playbook erneut ausführen.

### Scanner und fail2ban

Sobald es ein Zertifikat gibt, steht die Subdomain in den öffentlichen Certificate-Transparency-Logs, und Bots probieren
massenhaft Pfade wie `/.env` oder `/wp-login.php` aus. Das ist harmlos, denn die API verlangt Token bzw. Einladungscode.
Trotzdem hält die nginx-Site das fern:

* Nur `/v1/…` wird an den Server weitergereicht. Alles andere beantwortet nginx selbst mit 404.
* Genau diese Anfragen, und nur diese, landen in `/var/log/nginx/snapcrack-junk.log`. Normaler App-Verkehr wird nicht geloggt.
* Beim eigenen ntfy ist fast jeder Pfad ein gültiges Topic. Dort landen deshalb nur Anfragen, die ntfy ablehnt (400/401/403/404),
  in `/var/log/nginx/snapcrack-ntfy-junk.log`.
* Ist fail2ban installiert, legt die Rolle die Jails `snapcrack-junk` und (mit ntfy) `snapcrack-ntfy-junk` an:
  20 solcher Anfragen in 60 s bedeuten 1 h Sperre. Einstellbar über `snapcrack_fail2ban_maxretry`, `_findtime`, `_bantime`,
  abschaltbar mit `snapcrack_fail2ban: false`.
* Loopback und private Netze werden nie gesperrt (`snapcrack_fail2ban_ignoreip`). Der Snapcrack-Container schickt seine
  Pushes aus dem Docker-Netz an deinen ntfy und darf sich nicht selbst aussperren.

Status ansehen:

```bash
sudo fail2ban-client status snapcrack-junk
```

```bash
sudo fail2ban-client status snapcrack-ntfy-junk
```

## Push-Benachrichtigungen (ntfy / UnifiedPush)

Die App weckt sich über [UnifiedPush](https://unifiedpush.org) auf. Dafür braucht jedes Handy eine „Verteiler“-App, am einfachsten **ntfy** (F-Droid oder Play Store).
Der Server schickt nur einen inhaltslosen Weckruf (`{"t":"inbox"}`). Die App holt und entschlüsselt dann selbst.

| | öffentlicher Server ntfy.sh | eigener ntfy-Server |
|---|---|---|
| Einrichtung | nichts zu tun | `snapcrack_ntfy_enabled: true` + eigene Subdomain |
| Was ntfy sieht | dass und wann ein Weckruf an ein zufälliges Topic geht, IP deines Servers und der Handys | dasselbe, aber nur du |
| Inhalte | keine | keine |
| Für Freunde | ntfy installieren, fertig | ntfy installieren und unter *Einstellungen → Standard-Server* deine Push-Domain eintragen, **bevor** sie Snapcrack verbinden |

Mit eigenem ntfy schickt der Server die Weckrufe direkt im Docker-Netz an den ntfy-Container, nicht über die öffentliche
Push-Domain. Die löst auf dem Server selbst oft zu einer lokalen Adresse wie `127.0.1.1` auf (Eintrag in `/etc/hosts`),
und solche Adressen blockt der Server bei Push-Zielen absichtlich.

Ohne ntfy funktioniert die App trotzdem. Neue Snaps kommen dann beim Öffnen der App und über eine Hintergrundabfrage etwa alle 15 bis 30 Minuten.

## Matrix-Homeserver für die Testversion „Snapcrack Matrix“

Optional läuft im selben Compose-Projekt ein eigener Matrix-Server (Synapse + Postgres) für die Matrix-Testversion
der App. Der klassische Snapcrack-Server bleibt unverändert daneben laufen.

```yaml
# group_vars/snapcrack.yml
snapcrack_matrix_enabled: true
snapcrack_matrix_domain: matrix.example.org
snapcrack_matrix_registration_token: "langer-zufaelliger-token"   # 8–64 Zeichen: A–Z a–z 0–9 . _ ~ -
```

Zertifikat wie gewohnt selbst holen, z. B.
`certbot certonly -d matrix.example.org --dns-cloudflare --dns-cloudflare-credentials <path>`, dann das Playbook laufen lassen.

**Was das Playbook einrichtet**

- Synapse ist **geschlossen**: keine Föderation (kein Federation-Listener, leere Whitelist), keine öffentlichen Räume,
  keine Gäste, kein Benutzerverzeichnis. Die Admin-API ist nur auf dem Server selbst erreichbar (`127.0.0.1:8089`), nginx
  reicht nur `/_matrix/…`, `/_synapse/client/…` und `/.well-known/matrix/client` durch.
- **Konten nur mit Registrierungs-Token.** Das Playbook legt einmalig ein Admin-Konto `snapcrack-admin` an (Passwort
  zufällig, liegt nur auf dem Server in `/opt/snapcrack/matrix/secrets.yml`) und sorgt damit dafür, dass genau der
  konfigurierte Token gültig ist. Ändern des Tokens in den Variablen widerruft den alten.
- **Löschen**: Jeder Raum ist Ende-zu-Ende-verschlüsselt. Die App löscht einen Snap nach dem Ansehen auf dem Server
  (Redaction; der Original-Datensatz ist nach 5 Minuten weg). Alles andere – Nachrichten und hochgeladene (verschlüsselte)
  Dateien – löscht Synapse nach `snapcrack_matrix_retention_days` (Standard 7 Tage).
- **Push** über dein eigenes ntfy: ntfy bringt ein Matrix-Push-Gateway mit (`/_matrix/push/v1/notify`). Synapse erreicht
  deine Push-Domain über nginx auf demselben Server (`host-gateway` in `docker-compose.yml`), nicht über die öffentliche
  Adresse. Pushes enthalten keine Inhalte (`include_content: false`), nur „es gibt etwas Neues“.
- Geheimnisse (Datenbank-Passwort, Schlüssel, Signaturschlüssel) erzeugt das Playbook beim ersten Lauf auf dem Server und
  lässt sie danach in Ruhe. Weitere Läufe ändern nichts.

**Freunde einladen:** Matrix-Server-Adresse und Registrierungs-Token weitergeben. In der App unter „Konto erstellen“
eintragen. Weitere Geräte meldet man mit Benutzername und Passwort an und bestätigt sie per Emoji-Vergleich auf einem
schon angemeldeten Gerät (oder mit dem Wiederherstellungsschlüssel).

**Backups:** Anders als beim klassischen Server hält Synapse Konten, Geräte und (verschlüsselte) Schlüssel-Backups.
Wer `/opt/snapcrack/matrix` verliert, verliert alle Konten. Für den Test egal, später sichern (`pg_dump` der Datenbank +
`matrix/data/signing.key`).

Prüfen, ob alles läuft (vom eigenen Rechner aus):

```bash
python3 deploy/tests/matrix_smoke.py --homeserver https://matrix.example.org --token <token> --ntfy-public https://push.example.org --ntfy-local https://push.example.org
```

Das legt zwei Test-Konten an, prüft Token-Pflicht, gesperrte Föderation, Verschlüsselung, Push über ntfy und Löschen.

## Einstellungen des Servers (`server.env`)

| Variable | Standard | Bedeutung |
|---|---|---|
| `SNAPCRACK_INVITE_CODE` | – (Pflicht) | Code für neue Konten, mindestens 8 Zeichen |
| `SNAPCRACK_RETENTION_HOURS` | `168` | Nicht abgeholte Nachrichten werden danach gelöscht |
| `SNAPCRACK_MAX_BLOB_MB` | `200` | Maximale Dateigröße (verschlüsselt) |
| `SNAPCRACK_PUSH_ALLOW_PRIVATE` | `0` | `1` erlaubt Push-Endpunkte im privaten Netz (nur für eigene Setups ohne öffentliche IP) |
| `SNAPCRACK_PUSH_INTERNAL` | – | `push.example.org=http://ntfy:80`: Pushes an diese Domain gehen direkt an den ntfy-Container im Docker-Netz. Setzt das Playbook automatisch, wenn ntfy aktiv ist. |

## Lokal ausprobieren

```bash
cd server
SNAPCRACK_DATA_DIR=./data SNAPCRACK_INVITE_CODE=test-invite SNAPCRACK_LISTEN=:8080 go run .
go test ./...
```

## Backups

Nicht nötig und auch nicht sinnvoll: Der Server hält nur Nachrichten, die noch unterwegs sind.
Wer das Volume `/opt/snapcrack/data` verliert, verliert nur nicht abgeholte Snaps. Konten müssen dann neu angelegt werden.
