# Plan: Agora-Issues #23, #12, #11, #13 in einer PR

Stand 2026-12-11, Basis `origin/main` (b0d1935), Branch `worktree-fix-agora-issues`.

Vorgehen: Für jedes Issue zuerst den Befund messen, dann einen eigenen Ansatz aus Code und Messung ableiten und erst
danach gegen den Vorschlag im Issue abwägen. Alle Messungen liefen gegen `postgres:17-alpine`. Für #13 lief Postgres
wie im Pantheon-Benchmark mit `fsync=off`, denn Testcontainers setzt das als Standard.

## Messbefunde (vor jeder Änderung)

| Issue | Messung | Ergebnis |
|---|---|---|
| #23 | 2× `CREATE INDEX CONCURRENTLY` gleichzeitig, 400k Zeilen, je 5 Läufe | **gleiche Tabelle: Deadlock 5/5**, verschiedene Tabellen: 0/5 |
| #12 | Zeitachse, 100k Einträge eines Spielers + 200k andere, `EXPLAIN ANALYZE` | frisch 292 ms, analysiert 1,4 ms (Details unten) |
| #11 | Top 10 nach `eco.c DESC`, 400k mit Zeile + 100k ohne, Index deklariert | heute 198 ms (Hash-Join + Top-N-Sort über alle) |
| #13 | `pg_stat_statements` je `apply` (inc, Spielerzeile existiert) | **5 Roundtrips**, Server-Ausführung zusammen ~104 µs |
| #13 | Latenzen Host→Container (Testcontainers) | 1 Roundtrip 66 µs, `apply` direkt 740–810 µs, über gRPC 970–1000 µs, gRPC-Health 130 µs |

Folgerung für #13: Der Weg Pantheon → gRPC kostet nur ~160–230 µs. Den Großteil kosten Roundtrips zur Datenbank. Die
Rechenzeit in Postgres ist klein.

---

## #23 Index-Deadlock

**Ursache (gemessen):** Zwei `CREATE INDEX CONCURRENTLY` (CIC) auf derselben Tabelle warten in ihrer Wartephase
aufeinander. Postgres bricht einen davon zuverlässig ab. Auf verschiedenen Tabellen passiert das nicht. Weil
`build()` vor dem Bau `DROP INDEX CONCURRENTLY` ausführt, trifft dasselbe auch Drop und Bau zweier Indizes.

**Eigener Ansatz:** Den Ablauf in zwei Schritte trennen.
1. Die Statusprüfung (`state()`: ist der Index `ready` und hat dieselbe Definition?) läuft wie heute parallel auf dem
   Pool mit 4 Threads und antwortet sofort.
2. Nur der echte Bau (Drop, CIC, Status setzen) läuft über **einen** Bau-Thread (`newSingleThreadExecutor`).
Die Deduplizierung gleicher Namen über `inFlight` bleibt.

**Issue-Vorschlag:** Den ganzen Pool durch `newSingleThreadExecutor` ersetzen.

**Abwägung:**
- Beide beheben den Deadlock. Der Vorschlag ist eine Zeile, meiner kostet etwa 15 Zeilen.
- Beim Vorschlag stehen auch die Statusprüfungen bereits fertiger Indizes in der Warteschlange hinter jedem laufenden
  Neubau. Pantheon ruft `DeclareIndex` mit der allgemeinen 5-s-Deadline auf (`AgoraBackend.unary`). Baut beim
  Serverstart ein Plugin einen großen Index neu (z. B. wegen geänderter Definition, R40), laufen die Deklarationen aller
  anderen Plugins in den Timeout. Sie melden dann „could not be declared“, obwohl ihre Indizes längst `ready` sind.
  Mein Ansatz vermeidet das.
- Eine Warteschlange pro Tabelle wäre laut Messung möglich (doc- und player-Bauten stören sich nicht). Der Gewinn ist
  gering, also nicht umgesetzt.
- Mehrere Agora-Instanzen (dann bräuchte es ein Advisory-Lock) sind kein Ziel: Holder-Registry und Publisher liegen im
  Prozess. Ein Advisory-Lock, auf das der Bau wartet, würde selbst einen Deadlock mit der Wartephase von CIC erzeugen.
- Nur bei `40P01` wiederholen reicht nicht: Der Deadlock ist deterministisch, die Wiederholung läuft wieder hinein.

**Entscheidung:** eigener Ansatz.

**Tests (zuerst rot gegen den alten Code):**
- `IndexServiceTest.concurrentDeclarationsOnOneTableBothReady`: Store mit genug Zeilen, zwei Deklarationen gleichzeitig,
  beide werden `ready`. Rot gegen den alten Code.
- `readyIndexAnswersWhileAnotherBuildWaits`: Eine offene Transaktion mit Snapshot hält einen CIC in seiner Wartephase
  fest. Eine Deklaration eines schon fertigen Index antwortet trotzdem sofort. Der Test grenzt meinen Ansatz vom
  Issue-Vorschlag ab: Mit dem Issue-Vorschlag wäre er rot.

## #12 Audit-Zeitachse

**Ursache (gemessen):** Die Vermutung im Issue stimmt (BitmapOr über beide Indizes, danach Sortierung). Die Messung
zeigt eine zweite, größere Ursache: Das `CROSS JOIN LATERAL jsonb_each(with_data)` läuft für **jede** Zeile im Zeitraum,
also 104 000-mal und vor dem Sortieren, statt nur für die 100 Treffer.

| Variante | frisch | analysiert |
|---|---:|---:|
| heute (OR, Lateral vor LIMIT) | 292 ms | 1,4 ms |
| OR, Lateral erst nach LIMIT | 44 ms | 1,6 ms |
| **UNION ALL zweier nach `id DESC` sortierter Zweige, Lateral nach LIMIT** | **0,44 ms** | **0,48 ms** |

Bei einem seltenen Spieler ist UNION ALL nicht langsamer (beide unter 2 ms).

**Eigener Ansatz:** `TimelineService.Query.sql()` baut
`(Zweig player = ? … ORDER BY id DESC LIMIT n) UNION ALL (Zweig target = ? AND player <> ? … ORDER BY id DESC LIMIT n)`,
darauf `ORDER BY id DESC LIMIT n` und erst danach das Lateral für die `with`-Spalten. `player <> ?` im zweiten Zweig
verhindert, dass ein Eintrag mit `player = target` doppelt erscheint. Zeitraum, Aktionen, Trace, Cursor und `exclude`
gelten in beiden Zweigen. Die Zeitraum-Literale bleiben inline, damit Postgres Partitionen schon beim Planen
ausschließt (R4). Postgres plant das als Merge Append über die Index-Scans in Reihenfolge.

**Issue-Vorschlag:** UNION ALL und/oder `ANALYZE` neuer Partitionen im `AuditPartitionJob`.

**Abwägung:** UNION ALL hängt laut Messung nicht von der Statistik ab. `ANALYZE` im Job ist deshalb überflüssig und
hilft ohnehin nicht zwischen zwei Läufen (der Job läuft alle 24 h, Inserts kommen laufend). Das Lateral nach dem LIMIT
fehlt im Issue, ist aber für den Großteil des Gewinns verantwortlich.

**Entscheidung:** UNION ALL + Lateral nach LIMIT, ohne `ANALYZE`-Job.

**Tests:**
- Plan-Test auf frisch befüllter Partition ohne `ANALYZE`: Plan enthält `Merge Append`, kein `BitmapOr`, keinen Sort
  über alle Zeilen. Rot gegen den alten Code.
- Semantik: Einträge als `player` und als `target` korrekt gemischt nach `id DESC`. Ein Eintrag mit sich selbst als
  `target` erscheint genau einmal. Cursor-Seiten über beide Zweige ohne Lücke und ohne Doppel. `with`-Werte
  unverändert. Die bestehenden `TimelineServiceTest`s bleiben grün.

## #11 Spieler-Ranglisten

**Ursache (bestätigt):** Über den `LEFT JOIN` von der `pantheon`-Zeile aus kann Postgres die Reihenfolge nicht aus dem
Index der Namespace-Zeile nehmen. Bei 500k Spielern dauert das 198 ms.

**Randbedingung E9:** Spieler **ohne** Zeile im Namespace stehen mit dem Default in der Rangliste. Contract-Tests in
Pantheon prüfen das (`queryUsesDefaultsForMissingFieldsAndRows`, `playerQueryNeedsPantheonRow`,
`sortNullsLastAndTieBreakById`).

**Eigener Ansatz: schneller Weg mit nachweisbarer Gültigkeit, sonst die unveränderte E9-Abfrage.**
Gilt nur, wenn genau ein Sortierschlüssel vorliegt, absteigend, und sein Namespace nicht `pantheon` ist. Alles andere
läuft wie heute.
1. Schnelle Abfrage mit k = limit + offset:
   ```sql
   SELECT p.player, (<expr p>) > <default> AS ahead      -- ohne Default: (<expr p>) IS NOT NULL
   FROM pantheon_player p JOIN pantheon_player p0 ON p0.player = p.player AND p0.namespace = 'pantheon'
   [LEFT JOIN weitere Namespaces der Bedingungen]
   WHERE p.namespace = '<ns>' AND <Bedingungen>
   ORDER BY <expr p> DESC NULLS LAST, p.player LIMIT k
   ```
   Das entspricht genau der Indexform. Gemessen: 0,15 ms statt 198 ms.
2. Das Ergebnis gilt, wenn k Zeilen kommen und die k-te **strikt** vor dem Default liegt. Jeder Spieler ohne Zeile hat
   den Wert Default (bzw. NULL) und sortiert dann hinter allen k Zeilen, auch beim Gleichstand, den sonst die UUID
   entscheidet. Dann liefert die Abfrage nach `OFFSET` das Ergebnis.
3. Sonst läuft die **unveränderte** heutige Abfrage. Das passiert nur, wenn weniger als k Spieler den Default
   übertreffen. Dann kostet es eine schnelle Abfrage mehr als heute.

Der Vergleich `>` läuft in SQL mit derselben Typ- und Collation-Semantik wie `ORDER BY` (`COLLATE "C"`, NaN), also ohne
Nachbau der Typvergleiche in Java.

**Issue-Vorschlag:** Abfrage von der Namespace-Zeile aus. Spieler ohne Zeile per `UNION ALL` ergänzen, wenn der Default
in die Top n fallen könnte, oder die Semantik ausdrücklich neu festlegen.

**Abwägung:**
- Die Semantik neu festzulegen (Spieler ohne Zeile fallen weg) bricht E9 und die Contract-Tests in Pantheon.
  Verworfen.
- `UNION ALL` mit Anti-Join („Spieler ohne Zeile, nach UUID“) in **einer** Abfrage: Haben fast alle Spieler eine Zeile,
  läuft der Anti-Join-Zweig über den ganzen Primärschlüssel, bevor er k Lücken findet. Das ist wieder O(N).
- Mein Ansatz ist die konkrete Form des Issue-Vorschlags: Ob der Default in die Top n fallen könnte, entscheidet das
  Ergebnis der schnellen Abfrage. Der Rückfall ist wörtlich die heutige SQL, die Semantik bleibt also nachweisbar
  gleich.

**Entscheidung:** eigener Ansatz.

**Tests:**
- `IndexServiceTest.playerDescQueryUsesIndex` wird scharf: Der Plan der schnellen Abfrage liefert die Reihenfolge aus
  dem Index (kein Sort-Knoten über alle Zeilen). Rot gegen den alten Code.
- **Differenztest** (neu, `ReadServiceTest`): zufällige Spieler mit und ohne Namespace-Zeile, mit Werten über, gleich
  und unter dem Default, Default 0 / NULL / String. Für viele Abfragen (limit, offset, Bedingungen auf anderem
  Namespace) muss das Ergebnis von `query()` exakt dem der alten SQL entsprechen. Diese bleibt als Referenz
  (`legacyPlayerQuerySql`) im Test.
- Gezielte Grenzfälle: k-ter Wert = Default (Rückfall), weniger als k Zeilen (Rückfall), alle Werte über dem Default
  (schneller Weg).

## #13 Schreib-Latenz

**Befund (gemessen):** 5 Roundtrips je `inc`: Claim-INSERT (BEGIN fährt mit), Insert-Versuch, UPDATE, Record-UPDATE,
COMMIT. Bei Schreibzugriffen mit Bedingung (`withdraw`) sind es 6, dazu kommt `holdsOnEmptyRow`. Die Ausführung in
Postgres ist klein (~104 µs), es dominiert das Warten auf die Roundtrips.

**Eigener Ansatz:**
1. **Claim ans Ende, zusammengelegt mit Record:** Zuerst läuft der Body, dann
   `INSERT INTO pantheon_idempotency (key, result) VALUES (?, <Ergebnis>) ON CONFLICT DO NOTHING`.
   - 1 Zeile eingefügt: COMMIT.
   - 0 Zeilen (Key existiert): ROLLBACK, gespeichertes Ergebnis lesen, Replay.
   - Endet der Body mit Rollback (Bedingung nicht erfüllt) oder einem Fehler, wird vor der Antwort einmal nach dem Key
     gesucht. Ist er schon gespeichert, kommt das Replay. Ein `withdraw`, das schon erfolgreich war, bleibt so auch
     dann erfolgreich, wenn das Guthaben inzwischen nicht mehr reicht. Gleiches gilt für einen `inc`, der bei der
     Wiederholung überlaufen würde. Diesen Extra-Roundtrip gibt es nur auf diesen seltenen Pfaden.
   - Nebenläufige Duplikate: Beide schreiben dieselben Zeilen, die Zeilensperre serialisiert sie. Das zweite sieht
     nach dem Commit des ersten den Key und rollt zurück. Ein Deadlock ist ausgeschlossen: Der Key wird immer zuletzt
     gesperrt, danach folgt nur noch COMMIT. Exactly-once bleibt erhalten.
2. **Upsert für Zeilen ohne Bedingungen:** `INSERT … ON CONFLICT (pk) DO UPDATE SET … RETURNING` statt Insert-Versuch
   plus UPDATE.
3. **`holdsOnEmptyRow` in den Insert falten:** `INSERT … SELECT … FROM (SELECT '{}'::jsonb AS data) t WHERE <Bedingungen>`
   spart bei Zeilen mit Bedingungen den eigenen SELECT.

Ergebnis: `inc` braucht 3 statt 5 Roundtrips, `withdraw` 4 statt 6. Das gilt für alle Schreib-RPCs (Create, Delete,
Expire, Transfer: je −1 durch Punkt 1).

pgbench, Loopback im Container (~25 µs je Roundtrip, also unterbewertet), 3 Runden:

| Variante | Latenz | heiße Zeile/s |
|---|---:|---|
| heute | 333–358 µs | 2 764–3 152 |
| nur Upsert | 263–280 µs | **2 214–2 243** (schlechter) |
| erst UPDATE, dann INSERT | 226–241 µs | **2 308–2 505** (schlechter) |
| **Claim ans Ende + Upsert** | **225–233 µs** | 2 867–3 230 |

**Issue-Vorschlag:** erst messen (erledigt, siehe oben). Dann Claim, `UPDATE … RETURNING` und Record als **ein**
Statement mit CTEs, das UPDATE so spät wie möglich, pgJDBC-Pipelining.

**Abwägung:**
- Ein CTE aus Claim, UPDATE und Record scheitert am Record: Das gespeicherte Ergebnis ist das per `JsonFormat`
  serialisierte Proto, das Java aus dem `RETURNING` baut. In SQL ginge das nur mit einem Nachbau von `JsonFormat` oder
  einem neuen Speicherformat. Ein neues Format bricht das Replay von Keys aus den letzten 24 h nach einem Deploy. Dazu
  passen Apply mit mehreren Zeilen und Transfer mit bedingtem Rollback nicht in ein Statement.
- Pipelining scheitert an den Datenabhängigkeiten: Jedes Statement braucht das Ergebnis des vorherigen.
- „UPDATE möglichst spät“: Die Sperre wird schon spät genommen. Nach ihr kommen nur noch Record und COMMIT. Kürzer
  ginge es nur, wenn Record und COMMIT in einem Paket gingen, und das ist ein pgJDBC-Hack. Verworfen.
- Mein Ansatz spart 2 Roundtrips ohne neues Format und ohne SQL-Akrobatik. Die Sperrdauer der heißen Zeile bleibt
  gleich (danach noch 2 Roundtrips).

**Erwartung und Erfolgskriterium:** Bei ~70 µs je Roundtrip im Benchmark spart das ~140 µs: `pantheonInc` etwa
1,0–1,2 ms → ~0,85–1,0 ms. Das Ziel aus dem Issue (p50 < 500 µs) ist mit gRPC (~130 µs), 3 Roundtrips (~210 µs) und
Ausführung (~100 µs) **nicht** erreichbar, solange Exactly-once in einer Transaktion bleibt. Vorschlag: #13 mit dieser
PR schließen, wenn `inc` messbar sinkt, die heiße Zeile nicht schlechter wird und `consistency.jsonl` 0 verlorene
Updates zeigt. Das Ziel von 500 µs wird im Issue als unrealistisch begründet.

**Tests (zuerst rot):**
- Roundtrip-Test: Ein `apply` (inc auf bestehender Zeile) erzeugt laut `pg_stat_statements` bzw. einem zählenden
  `DataSource`-Wrapper höchstens 3 Statements inkl. COMMIT. Rot gegen den alten Code (5).
- Idempotenz-Regressionen: Replay nach Erfolg, Replay eines `withdraw`, dessen Bedingung bei der Wiederholung nicht mehr
  gilt, Replay eines `inc`, der bei der Wiederholung überlaufen würde, Key für einen anderen Aufruf →
  `INVALID_ARGUMENT`, nebenläufige Duplikate (N Threads, gleicher Key, genau eine Ausführung), Bedingung nicht erfüllt
  → nicht gespeichert (Wiederholung führt neu aus). Bestehende `WriteServiceTest`s bleiben grün.

---

## Ablauf (eine PR)

Reihenfolge nach Risiko, leicht zu schwer: #23 → #12 → #11 → #13. Pro Issue:
1. Test schreiben und **gegen den alten Code rot sehen** (Ausgabe festhalten).
2. Minimale Umsetzung, Test grün, ganze `:agora-server:test`-Suite grün.
3. Commit pro Issue (`fix(index): …`, `perf(audit): …`, `perf(query): …`, `perf(write): …`).

Danach:
4. **Pantheon-Check:** `./gradlew publishToMavenLocal` (0.3.0-SNAPSHOT). In einem eigenen Pantheon-Worktree
   `agora = "0.3.0-SNAPSHOT"` setzen (nicht committen) und laufen lassen:
   - `./gradlew :core:test` (Agora-Contract-Tests, u. a. Defaults, Sortierung, Idempotenz, Audit).
   - Benchmarks vorher/nachher: `IndexBench`, `AuditTimeline`, `OpLatency|Concurrency`. Die Erfolgskriterien aus den
     Issues werden gegen diese Zahlen geprüft, `consistency.jsonl` muss 0 verlorene Updates zeigen.
5. **Review-Agent:** ein frischer Agent bekommt nur den Diff und die Issues, nicht meine Schlussfolgerungen. Befunde
   prüfen (`receiving-code-review`), echte beheben, erneut testen, Pantheon-Check bei Bedarf wiederholen.
6. PR gegen `main`: `Fixes #23, #12, #11`. Bei #13 je nach Entscheidung `Fixes #13` oder `Refs #13`. Messwerte
   vorher/nachher in die Beschreibung.

**Folgepunkte außerhalb dieser PR (Pantheon):** `docs/audit_log.md:505` zeigt die alte `OR`-Abfrage. `docs/agora.md:457`
beschreibt E9 (die Semantik bleibt, die Umsetzung hat jetzt einen schnellen Weg). Die Agora-Version in Pantheon wird
nach einem Release angehoben.
