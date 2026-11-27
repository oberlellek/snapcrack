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
| [`ansible/snapcrack.yml`](ansible/snapcrack.yml) | Idempotentes Deployment inklusive nginx-Site |
| [`ansible/templates/snapcrack.nginx.conf.j2`](ansible/templates/snapcrack.nginx.conf.j2) | nginx-Reverse-Proxy (TLS, Uploads, Live-Events) |

## Deployment mit Ansible

Voraussetzungen auf dem Server: Docker mit dem Compose-Plugin (`docker compose`), nginx und certbot.
Auf deinem Rechner: `ansible-core`.

```bash
cd deploy/ansible
cp inventory.example.ini inventory.ini
mkdir -p group_vars && cp vars.example.yml group_vars/snapcrack.yml
```

In `inventory.ini` den Server eintragen, in `group_vars/snapcrack.yml` Domain und Einladungscode. Beide Dateien sind git-ignoriert.
Den Einladungscode am besten verschlüsseln:

```bash
ansible-vault encrypt_string 'mein-langer-einladungscode' --name snapcrack_invite_code
```

Dann:

```bash
ansible-playbook -i inventory.ini snapcrack.yml
```

Beim ersten Lauf gibt es noch kein Zertifikat. nginx liefert dann nur die ACME-Challenge aus, sonst nichts.
Das Playbook sagt am Ende, welcher certbot-Befehl fehlt, z. B.:

```bash
sudo certbot certonly --webroot -w /var/www/certbot -d snap.example.org
```

Danach das Playbook nochmal laufen lassen, und HTTPS ist aktiv.
Wenn du nginx lieber selbst pflegst: `snapcrack_manage_nginx: false` setzen und die Vorlage als Vorlage nehmen.

### Was das Playbook tut

1. Legt `/opt/snapcrack` an und kopiert Server-Quellcode und `docker-compose.yml` hinein.
2. Schreibt `.env` und `server.env` (nur für root lesbar).
3. `docker compose up -d --build`: Das Image wird auf dem Server gebaut, keine Registry nötig.
4. Wartet, bis `http://127.0.0.1:8087/healthz` antwortet.
5. Schreibt die nginx-Site, testet sie mit `nginx -t` und lädt nginx neu.

Updates: Repo aktualisieren und das Playbook erneut ausführen.

## Push-Benachrichtigungen (ntfy / UnifiedPush)

Die App weckt sich über [UnifiedPush](https://unifiedpush.org) auf. Dafür braucht jedes Handy eine „Verteiler“-App, am einfachsten **ntfy** (F-Droid oder Play Store).
Der Server schickt nur einen inhaltslosen Weckruf (`{"t":"inbox"}`). Die App holt und entschlüsselt dann selbst.

| | öffentlicher Server ntfy.sh | eigener ntfy-Server |
|---|---|---|
| Einrichtung | nichts zu tun | `snapcrack_ntfy_enabled: true` + eigene Subdomain |
| Was ntfy sieht | dass und wann ein Weckruf an ein zufälliges Topic geht, IP deines Servers und der Handys | dasselbe, aber nur du |
| Inhalte | keine | keine |
| Für Freunde | ntfy installieren, fertig | ntfy installieren und unter *Einstellungen → Standard-Server* deine Push-Domain eintragen, **bevor** sie Snapcrack verbinden |

Ohne ntfy funktioniert die App trotzdem. Neue Snaps kommen dann beim Öffnen der App und über eine Hintergrundabfrage etwa alle 15 bis 30 Minuten.

## Einstellungen des Servers (`server.env`)

| Variable | Standard | Bedeutung |
|---|---|---|
| `SNAPCRACK_INVITE_CODE` | – (Pflicht) | Code für neue Konten, mindestens 8 Zeichen |
| `SNAPCRACK_RETENTION_HOURS` | `168` | Nicht abgeholte Nachrichten werden danach gelöscht |
| `SNAPCRACK_MAX_BLOB_MB` | `200` | Maximale Dateigröße (verschlüsselt) |
| `SNAPCRACK_PUSH_ALLOW_PRIVATE` | `0` | `1` erlaubt Push-Endpunkte im privaten Netz (nur für eigene Setups ohne öffentliche IP) |

## Lokal ausprobieren

```bash
cd server
SNAPCRACK_DATA_DIR=./data SNAPCRACK_INVITE_CODE=test-invite SNAPCRACK_LISTEN=:8080 go run .
go test ./...
```

## Backups

Nicht nötig und auch nicht sinnvoll: Der Server hält nur Nachrichten, die noch unterwegs sind.
Wer das Volume `/opt/snapcrack/data` verliert, verliert nur nicht abgeholte Snaps. Konten müssen dann neu angelegt werden.
