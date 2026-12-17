# Minecrafter

Kleiner Minecraft-Java-Bot, der sich mit einem Microsoft-Konto auf einem Server anmeldet und dort wartet. Der Bot spricht das Protokoll der aktuellen Minecraft-Version und läuft als Hintergrundprozess auf einem Server.

Voraussetzungen:

- Java 25 (das aktuelle Minecraft benötigt diese Version)
- Maven für den einmaligen Build
- Internetzugang für Login und Serververbindung
- Ein Microsoft-Konto mit gekaufter Minecraft Java Edition

## Schnellstart

```bash
cp config.example.yaml config.yaml
nano config.yaml
./minecrafter.sh start
```

Beim ersten Start baut das Script den Bot automatisch und legt den Microsoft-Login an. Ohne gültige Anmeldung erscheint ein Gerätecode. `start` und `status` zeigen den passenden Link an, sobald eine Bestätigung offen ist:

```bash
./minecrafter.sh status
```

Alternativ steht der Code im Log:

```bash
tail -f logs/bot.log
```

Diesen Link öffnet man im Browser, meldet sich mit dem Microsoft-Konto an und bestätigt den Zugriff. Die Tokens landen in `auth.json` und werden danach automatisch erneuert.

## Befehle

| Befehl | Bedeutung |
| --- | --- |
| `./minecrafter.sh start` | Startet Java im Hintergrund, meldet den Bot an und hält die Verbindung. |
| `./minecrafter.sh status` | Zeigt, ob der Prozess läuft und in welchem Zustand der Bot ist. |
| `./minecrafter.sh stop` | Trennt die Verbindung, beendet Java und räumt die PID-Datei auf. |

Der Status stammt aus `run/status.json` und kennt `STARTING`, `CONNECTING`, `ONLINE`, `RECONNECTING` und `STOPPED`.

## Live beobachten

Der Bot bringt eine kleine Weboberfläche mit: Zustand, Position, zurückgelegter Weg auf einer Karte und der Chat-Verlauf. Sie lauscht standardmäßig nur auf `127.0.0.1:8095`. Vom eigenen Rechner erreicht man sie über einen SSH-Tunnel:

```bash
ssh -N -L 8095:127.0.0.1:8095 root@<server>
```

Danach `http://localhost:8095` im Browser öffnen. `./minecrafter.sh status` zeigt die konfigurierte Adresse an.

Soll die Oberfläche ohne Tunnel erreichbar sein, setzt man `web.host: 0.0.0.0` und zwingend Zugangsdaten in `web.username` und `web.password`; der Browser fragt sie per Basic Auth ab.

Ein echtes Spielbild per VNC würde einen zweiten Minecraft-Client mit eigenem Account auf dem Server erfordern, weil sich ein Account nicht zweimal gleichzeitig anmelden kann. Die Weboberfläche zeigt stattdessen die Daten, die der Bot selbst empfängt.

## Chat und Teleport

Der Chat im Dashboard ist live: Der Bot zeigt alle eingehenden Nachrichten und sendet eigene Nachrichten über `POST /api/chat` mit `{"message": "hallo"}`. Das Eingabefeld unter dem Chat nutzt diesen Endpunkt.

Neben dem Kontostand steht der konfigurierte Teleport-Zielspieler mit seinem Live-Status aus der Spielerliste (`target_online`). Der Knopf „Hin teleportieren“ schickt die konfigurierte Teleport-Anfrage erneut über `POST /api/teleport`; das passiert auch automatisch drei Sekunden nach jedem Beitritt. Ist der Zielspieler offline, antwortet der Server mit „Dieser Spieler ist nicht online.“

## Updates an den Spieler

Der Bot schickt dem Spieler aus `bot.teleport_to` Direktnachrichten über `bot.dm_command` (Standard `msg`). Nach jedem Kauf und Verkauf geht eine kurze Meldung raus, zusätzlich alle `notify.interval_minutes` Minuten eine Statuszeile mit Kontostand, heute verdientem Geld und offenen Angeboten.

Ist der Spieler offline, bleiben die Handelsmeldungen in einer Warteschlange (höchstens zehn) und gehen raus, sobald er wieder online ist. Statuszeilen werden nicht auf Vorrat gesammelt, sondern immer frisch gebaut.

Die Liste „Angebote im Verkauf“ zeigt jedes eigene Angebot mit Stückzahl, Preis, Einstellzeit, Ablaufzeit und Restzeit. Sie ist nach Ablauf sortiert, die Restzeit wird rot, sobald weniger als zwei Stunden bleiben. Die Auktionen laufen 24 Stunden nach dem Einstellen ab.

## Abgelaufene Angebote

Auktionen laufen 24 Stunden nach dem Einstellen ab. Der Autotrader prüft jede Minute, ob ein Angebot abgelaufen ist, ob die Ware im Rucksack liegt und stellt sie knapp unter dem billigsten fremden Angebot erneut ein (ohne fremdes Angebot knapp über der Kauforder). Fehlt die Ware noch, weil das Inventar gerade erst gelesen wird, versucht er es weiter; nach 26 Stunden gibt er das Angebot auf. Jeder neue Einstellvorgang erzeugt eine Direktnachricht.

## Voller Rucksack

Der Autotrader kauft nur nach, solange mindestens zwei Plätze im Rucksack frei sind; sonst wartet er. Die Kachel „Mein Rucksack“ zeigt die freien Plätze mit an.

Abgelaufene Auktionen holt der Bot alle zwei Minuten zurück, solange ein Platz frei ist. Er öffnet dafür „Deine Auktionen“, wechselt auf den Reiter „Abgelaufene Auktionen“ und klickt den Eintrag an; ein zweites Fenster gibt es nicht. Das Auktionshaus verlangt, dass zuvor alle abgelaufenen Angebote abgeholt sind; ohne freien Platz bleibt die Ware liegen und der nächste Lauf versucht es erneut.

## Verkauf an Orders

Fällt der freie Platz unter fünf oder liegt ein Stapel länger als `trader.order_fallback_hours` im Rucksack, verkauft der Bot ihn an die beste Kauforder. Bedingung ist, dass die Order mindestens 70 % des Auktionspreises pro Stück zahlt. Er beginnt mit dem Stapel, der das beste Verhältnis bringt, und liest den Preis im Order-Menü nach, weil der Markt-Feed bis zu einer halben Stunde alt sein kann; passt der Preis dort nicht, nimmt er den nächsten Stapel.

Geliefert wird über „Ganzes Inventar liefern“ und „Bestätigen“, das Geld ist sofort auf dem Konto. Danach holt der Bot die nächste abgelaufene Auktion und stellt die Ware wieder ein. Liegt keine Order über der Grenze, bleibt die Ware im Rucksack.

Der Server-Shop (`/shop`) verkauft nur gegen feste Preise und nimmt nichts ab. Seine Preise gelten deshalb als Obergrenze beim Einkauf: Was im Auktionshaus teurer ist als im Shop, wird nicht gekauft.

## Geld-Verlauf

Der Bot schreibt alle fünf Minuten einen Punkt nach `run/history.json`: Kontostand, gebundenes Geld, Buchgewinn und realisierter Gewinn. „Mein Geld“ ist der Kontostand plus der Einkaufswert aller offenen Angebote – also der Betrag, der bei ausbleibendem Verkauf durch die zurückkommende Ware gedeckt ist. Der Buchgewinn aus erwarteten Verkäufen zählt nicht mit; er steht als eigener Wert im Panel „Echtes Geld“. Das Diagramm „Geld-Verlauf“ zeichnet Kontostand und „Mein Geld“ über die Zeit, ohne externe Bibliothek. Die Werte werden auf 5000 Punkte begrenzt.

## Verkäufe und Transaktionen

Der Bot liest das Transaktionsprotokoll des Servers (`/money log`) und legt es in `run/moneylog.json` ab. Beim ersten Start holt er einmal alle Seiten nach, danach fragt er alle zwei Minuten die neuesten Seiten ab. Gespeichert wird jede Buchung mit Zeitpunkt, Art (Verkauf, Kauf, Gebühr, Direktzahlung) und Betrag.

Daraus zeichnet das Dashboard das Panel „Verkäufe nach Zeit“: Anzahl der Verkäufe je Wochentag, aufgeteilt in Nacht (0–6), Morgen (6–12), Mittag (12–18) und Abend (18–24). Weil das Protokoll die tatsächlichen Gutschriften enthält, zählt diese Auswertung genauer als die Schätzung über Kontostandssprünge.

Die Kachel „Spieler online“ zeigt die Spielerzahl aus der Statusabfrage des Servers (`hugosmp.net:25565`), also alle Welten des Netzwerks zusammen. Die Spielerliste im Spiel taugt dafür nicht, weil der Proxy sie mit Layout-Platzhaltern füllt. Der Bot fragt den Status jede Minute ab.

## Einstellungen im Dashboard

Das Panel „Einstellungen“ zeigt alle Werte aus `config.yaml` und schreibt Änderungen direkt zurück in die Datei. Passwörter werden nie angezeigt; ein leeres Feld lässt den gespeicherten Wert stehen. Änderungen an Autotrader, Updates und Bot-Befehlen wirken sofort, Server, Zugang, Dashboard und Markt brauchen einen Neustart.

Beim Speichern werden die Kommentare aus `config.yaml` entfernt, weil die Datei neu geschrieben wird. Die kommentierte Vorlage bleibt `config.example.yaml`.

## Handel im Dashboard

Die Live-Ansicht ist im Minecraft-Stil gehalten: Kontostand, Herzen, Hunger, Level, Spielerzahl, Rucksack, Marktpreise, gute Geschäfte, Karte und Chat. Sie aktualisiert sich alle zwei Sekunden, ohne die Seite neu zu laden.

Nach dem Beitritt sendet der Bot `bot.balance_command` (standardmäßig `/bal`) und merkt sich die Antwort. Das Inventar liest er aus den Fensterdaten, die der Server schickt. Beides landet in `run/capital.json`:

```json
{
  "balance": 1000,
  "currency": "$",
  "balance_raw": ["[HugoSMP] Dein Kontostand: $1.000"],
  "inventory": [{"item": "item_1007", "id": 1007, "amount": 16}],
  "updated_at": "2026-12-14T08:20:00"
}
```

Item-Namen lernt der Bot in den Order-Menüs und merkt sie sich in `run/item-names.json`. Unbekannte IDs zeigt das Dashboard als „Geheimnis #1007“.

### Kaufen und Verkaufen

Jeder Rucksack-Slot öffnet einen Verkaufsdialog: Preis eingeben, bestätigen, und der Bot legt den Stapel als Auktion an (`ah` → Auktion erstellen → Stapel ablegen → Preis festlegen → Bestätigen → Angebot erstellen). Die Einstellgebühr von 1 % wird nicht erstattet. Die Preistabelle und die Geschäfte haben einen Kaufen-Knopf; der Bot öffnet das Auktionshaus, nimmt das günstigste Angebot und bestätigt. Der angezeigte Auktionspreis ist der Gesamtpreis des Stapels, der Bot rechnet ihn auf den Stückpreis um.

Jede Aktion zeigt danach eine Meldung. Die Endpunkte sind `POST /api/trade/buy` mit `{"term": "papier", "item_id": 1145}` und `POST /api/trade/sell` mit `{"item_id": 1007, "amount": 16, "price": 1600}`. `item_id` grenzt die Suche auf ein Item ein, `{"dry": true}` prüft einen Kauf bis zum Bestätigungsfenster, ohne zu kaufen. Reicht der Kontostand nicht, bricht der Bot vor dem Klick ab.

### Autotrader

Der Autotrader steht als grüner Balken unter dem Kopfbereich und lässt sich mit einem Klick ein- und ausschalten. Sein Zustand liegt in `run/autotrader.json` und übersteht Neustarts.

Er liest vor jeder Entscheidung den Kontostand frisch über `bot.balance_command` und arbeitet nur mit Geld, das wirklich da ist. Von jedem Item im Feed nimmt er den günstigsten Stapel und vergleicht ihn mit dem nächsten Preisniveau im Auktionshaus (`ah_next_price`). Liegt der nächste Preis deutlich höher, kauft er den Stapel und stellt ihn knapp darunter wieder ein. Order-Gebote und der 7-Tage-Median dienen als Rückfall, wenn es kein nächstes Angebot gibt.

Begrenzt wird er durch `trader.reserve` (bleibt immer auf dem Konto), `trader.max_cost_share` (Anteil des Kontostands pro Kauf), `trader.max_trade` (harte Obergrenze für einen einzelnen Kauf), `trader.min_margin` (Marge nach Gebühren) und 30 Minuten Pause pro Item. Angebote, deren günstigster Verkäufer der Bot selbst ist, überspringt er. Passt kein Geschäft ins Budget, kauft er nichts und nennt das günstigste verpasste Angebot mit Preis und Kontostand.

Einen Verkauf erkennt der Autotrader am Kontostand: Steigt das Guthaben um genau den Erlös eines offenen Angebots (abzüglich Gebühr), gilt es als verkauft. Diese Verkäufe erscheinen im Dashboard unter „Echtes Geld“ getrennt von den noch offenen Angeboten. Buchgewinn und echtes Geld bleiben damit auseinander.

Die Karten unter „Gute Geschäfte“ zeigen zwei Arten: Direkt-Flips kaufen im Auktionshaus und liefern in eine Order, Wholesale-Ideen kaufen über eine Order und verkaufen im Auktionshaus. Für Wholesale steht deshalb „Order nötig“ statt eines Kaufknopfs; eine Order erstellt der Bot noch nicht automatisch.

Der Schalter nutzt `POST /api/trader` mit `{"enabled": true}`. `trader.interval_seconds` bestimmt den Abstand zwischen zwei Entscheidungen.

### Markt lesen

Für jeden Begriff öffnet der Bot das Auktionshaus mit `/ah <Begriff>` und die Orders mit `/order <Begriff>` und schließt beide Menüs wieder. Beim Auktionshaus stellt er den Filter einmal auf „Niedrigster Preis“; die Einstellung bleibt pro Account gespeichert, damit die erste Seite wirklich die billigsten Angebote zeigt.

Gelesen wird immer `market.watchlist`. Zusätzlich rotiert jeder Lauf `market.scan_batch` weitere Begriffe aus der mitgelieferten Item-Liste herein, der Fortschritt steht in `run/watchlist-cursor.txt`. Mit 60 Begriffen pro Lauf und zehn Minuten Pause sind die rund 460 Marktitems in etwa anderthalb Stunden einmal durch.

Der Feed wird dabei nicht mehr pro Lauf überschrieben, sondern zusammengeführt: Jeder Lauf ergänzt die neu gelesenen Items und behält die Preise der früheren Läufe für sechs Stunden. So wächst die Liste von anfangs wenigen Einträgen auf alle rund 460 Items. Der Autotrader verwendet nur Preise, die jünger als eine Stunde sind.

Aus dem Auktionshaus nimmt er den günstigsten Stückpreis und zählt die Verkäufer, aus den Orders den höchsten Stückpreis und die Käufer. Beide Seiten werden über die Item-ID verbunden, der Name stammt aus der Order. Jede Messung landet in `run/market-history.json`; der Median der letzten sieben Tage fließt in den Ausreißerfilter.

Zwei Grenzen: Pro Begriff wird nur die erste Seite gelesen, bei mehr als 45 Einträgen kann der günstigste Stückpreis auf einer späteren Seite liegen. Und der 7-Tage-Median füllt sich erst mit den Tagen.

Der Bot schreibt die gelesenen Daten nach `market.snapshot`. Wer stattdessen einen Endpunkt im selben Format hat, trägt ihn in `market.url` ein:

```json
{
  "items": [
    {
      "item": "id:1454",
      "name": "Totem der Unsterblichkeit",
      "term": "totem",
      "ah_price": 500,
      "ah_amount": 1,
      "ah_next_price": 620,
      "order_price": 400,
      "ah_sellers": 10,
      "order_buyers": 34,
      "median_7d": 500,
      "updated_at": "2026-12-14T09:13:02Z"
    }
  ]
}
```

## Konfiguration

```yaml
server:
  address: play.example.com
  port: 25565

auth:
  mode: microsoft
  email: your.name@example.com
  password: ""
  cache: auth.json

bot:
  name: Minecrafter
  reconnect_delay_seconds: 15
  teleport_to: ""
  teleport_command: tp
  balance_command: bal

web:
  enabled: true
  host: 127.0.0.1
  port: 8095
  username: admin
  password: ""

market:
  enabled: true
  url: ""
  snapshot: run/market.json
  refresh_seconds: 120
  scan_minutes: 10
  watchlist:
    - totem
    - komposter
    - schneeball
    - sand
    - glas
    - papier
    - eisenblock
```

- `server.address` und `server.port`: Zielserver. Der Bot verbindet sich automatisch und wartet dort.
- `auth.mode`: `microsoft` nutzt das Microsoft-Konto, `offline` verbindet ohne Anmeldung (nur für Offline-Server).
- `auth.email`: Microsoft-Konto. Der Gerätecode-Login funktioniert auch mit Zwei-Faktor-Authentifizierung und ist der empfohlene Weg.
- `auth.password`: optional. Bleibt das Feld leer, startet der Gerätecode-Login. Microsoft blockiert Passwort-Logins häufig, sobald 2FA aktiv ist; der Bot wechselt dann automatisch auf den Gerätecode-Login.
- `auth.cache`: Ablage der Tokens. Die Datei ist ein vollwertiger Zugang und sollte nicht weitergegeben werden.
- `bot.name`: Spielername im Offline-Modus.
- `bot.reconnect_delay_seconds`: Pause zwischen Verbindungsversuchen. Der Bot verbindet sich nach einem Abbruch selbstständig neu.
- `bot.teleport_to`: Spielername, zu dem sich der Bot nach dem Join teleportiert. Ein führendes `@` wird ignoriert, ein leerer Wert schaltet den Teleport ab.
- `bot.teleport_command`: Befehl für den Teleport, standardmäßig `tp`. Server ohne `/tp` nutzen häufig `tpa`, dann muss der Zielspieler die Anfrage annehmen.
- `bot.balance_command`: Befehl für den Kontostand, standardmäßig `bal`. Ein leerer Wert schaltet die Abfrage ab.
- `web.enabled`: schaltet die Live-Ansicht ein oder aus.
- `web.host` und `web.port`: Adresse der Live-Ansicht. `127.0.0.1` nur mit SSH-Tunnel, `0.0.0.0` für direkten Zugriff.
- `web.username` und `web.password`: Zugangsdaten der Oberfläche. Ein leeres Passwort schaltet die Anmeldung ab und ist nur bei lokalem Host sinnvoll.
- `market.enabled`: schaltet den Scanner ein oder aus.
- `market.url`: Endpunkt im oben beschriebenen Format. Leer bedeutet: nur Snapshot lesen.
- `market.snapshot`: Datei, in die der Bot die gelesenen Marktdaten schreibt.
- `market.refresh_seconds`: Abstand zwischen zwei Scanner-Läufen, mindestens 10.
- `market.scan_minutes`: Abstand zwischen zwei Lesevorgängen im Spiel, mindestens 1.
- `market.scan_batch`: zusätzliche Begriffe aus der mitgelieferten Item-Liste pro Lauf. `0` liest nur die Watchlist.
- `market.watchlist`: Suchbegriffe, die in jedem Lauf im Auktionshaus und in den Orders gelesen werden. Jeder Begriff kostet zwei Menüaufrufe.
- `trader.enabled`: Startzustand, solange `run/autotrader.json` noch nicht existiert.
- `trader.interval_seconds`: Abstand zwischen zwei Entscheidungen, mindestens 30.
- `trader.reserve`: Betrag, der immer auf dem Konto bleibt.
- `trader.max_cost_share`: höchster Anteil des Kontostands für einen einzelnen Kauf.
- `trader.max_trade`: harte Obergrenze in Dollar für einen einzelnen Kauf.
- `trader.min_margin`: Mindestmarge nach Gebühren.
- `trader.order_fallback_hours`: Stunden, nach denen ein Stapel auch ohne Platznot an die beste Order geht.

## Aufbau

```
config.yaml          eigene Konfiguration (nicht versioniert)
config.example.yaml  Vorlage
minecrafter.sh       Start, Status und Stopp
src/main/java/       Bot, Login, Konfiguration
run/                 PID, Status, Kontostand, Marktdaten und Opportunities
logs/bot.log         Ausgabe des Bots
auth.json            gespeicherte Microsoft-Tokens
```

## Version

Das Protokoll steckt in der Abhängigkeit `org.geysermc.mcprotocollib:protocol`. Eingebunden ist `26.3-4` für Minecraft 26.3, weil `hugosmp.net` Clients von 1.21.4 bis 26.3 annimmt und 26.4 als veraltet ablehnt. Erscheint eine neue Minecraft-Version oder unterstützt der Server sie, hebt man in `pom.xml` auf die passende MCProtocolLib-Version an und baut neu:

```bash
rm -f target/minecrafter.jar
./minecrafter.sh start
```

Passt die Protokollversion nicht zum Server, beendet der Server die Verbindung mit einer Meldung im Log.

Der Server verteilt Spieler über Proxys. Der Bot folgt der Weiterleitung und beantwortet die dabei abgefragten Cookies, damit die Anmeldung auf dem Zielserver gelingt.
