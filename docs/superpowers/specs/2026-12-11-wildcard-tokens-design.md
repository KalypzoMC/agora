# Wildcard-Tokens für dynamische Nodes

Stand 2026-12-11, freigegeben.

## Warum

Server entstehen dynamisch über SimpleCloud bzw. Pterodactyl (1 bis 200 Stück). Heute braucht jeder Node eine eigene
Zeile `node_id=token` in `AGORA_TOKENS_FILE`, und die Datei wird nur beim Start gelesen. Neue Server ließen sich
also nur mit Datei-Eintrag und Agora-Neustart anbinden.

## Ziel

Eine Zeile `proxy-*=token` authentifiziert jeden Node, dessen ID mit `proxy-` beginnt.

**Nicht-Ziele:** Beschränkung eines Musters auf `PAPER`/`VELOCITY`, Neu-Laden der Datei zur Laufzeit, echte
Glob-Syntax (`?`, `*` in der Mitte), abgeleitete Tokens (HMAC), Plattform-Identität (K8s-ServiceAccount, mTLS).

## Ansätze

1. **Präfix-Muster in der Token-Datei** — gewählt. Kleinste Änderung, alle Server eines Musters gelten als gleich
   vertrauenswürdig.
2. Abgeleitete Tokens `HMAC(geheimnis, node_id)` — jeder Server kennt nur seinen Token; braucht einen Hook im
   Orchestrator. Verworfen: der Schutz gegeneinander wird nicht gebraucht.
3. Plattform-Identität (K8s-Tokens, mTLS) — verworfen: viel Aufwand, passt nicht zu SimpleCloud/Pterodactyl.

## Entscheidungen

- **Format:** Endet der Node-Teil einer Zeile auf `*`, ist er ein Präfix-Muster (`proxy-*`). Ein `*` an anderer
  Stelle ist eine ungültige Zeile (Startfehler, Meldung ohne Token wie heute).
- **Vorrang:** Hat eine ID einen exakten Eintrag, gilt nur dessen Token; der Wildcard-Token wird für diese ID
  abgelehnt.
- **Überlappung:** Passen mehrere Muster, gilt nur das längste. Ein doppeltes Muster ist ein Startfehler, wie eine
  doppelte ID.
- **`*` allein** passt auf jede ID; erlaubt, die Doku nennt das Risiko.
- **Unverändert:** Vergleich in konstanter Zeit, Header `x-agora-node`/`authorization`, `NodeIdentity` trägt die
  gesendete ID, gleiche ID ersetzt den älteren Stream (`ABORTED replaced`).

## Bekanntes Risiko

Wer einen Wildcard-Token kennt, kann jede passende ID annehmen und den echten Node damit verdrängen. Bewusst
akzeptiert.

## Umfang

- `NodeTokens`: Muster laden und prüfen.
- Tests: Muster passt, Vorrang exakt vor Muster, längstes Muster, ungültiges `*`, doppeltes Muster.
- Doku: Abschnitt „Tokens-Datei“ in der Agora-README; Pantheon `docs/agora.md` (Token-Datei) und
  `docs/pantheon.md` (Hinweis für Cloud-Setups).

## Dem Umsetzer überlassen

Datenstruktur für die Muster (Liste nach Länge sortiert reicht bei wenigen Einträgen), genaue Fehlermeldungen.
