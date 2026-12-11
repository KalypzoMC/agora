# Wildcard-Tokens Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Eine Zeile `proxy-*=token` in `AGORA_TOKENS_FILE` authentifiziert jeden Node, dessen ID mit `proxy-` beginnt.

**Architecture:** Nur `NodeTokens` ändert sich: neben der Map exakter IDs eine Map Präfix → Token. `authenticate`
prüft zuerst den exakten Eintrag, sonst das längste passende Präfix. `AuthInterceptor` bleibt unverändert.

**Tech Stack:** Java 25, JUnit 5, AssertJ, Gradle.

**Spec:** `docs/superpowers/specs/2026-12-11-wildcard-tokens-design.md`

## Global Constraints

- Token-Vergleich bleibt konstant in der Zeit (`MessageDigest.isEqual`, auch gegen `DUMMY`, wenn nichts passt).
- Fehlermeldungen und `toString()` enthalten nie einen Token.
- Ungültige oder doppelte Zeilen sind ein Startfehler (`IllegalArgumentException`), wie heute.
- Vergleich der IDs bleibt case-sensitive.

## Review Focus

- Leere Node-ID (`x-agora-node: ""`) mit `*=token` → abgelehnt, nicht authentifiziert.
- `proxy-**` oder `*-lobby` → ungültige Zeile, kein stilles Ignorieren.
- ID gleich dem Präfix ohne Rest (`proxy-` bei `proxy-*`) → passt (Präfix-Semantik), nicht `proxy`.
- Exakter Eintrag + passendes Muster: Wildcard-Token für diese ID abgelehnt.
- Muster-Token im Log/`toString` → darf nicht erscheinen.

---

### Task 1: Präfix-Muster in `NodeTokens` (Agora)

**Files:**
- Modify: `agora-server/src/main/java/de/kalypzo/agora/auth/NodeTokens.java`
- Create: `agora-server/src/test/java/de/kalypzo/agora/auth/NodeTokensTest.java`
- Modify: `README.md` (Abschnitt „Tokens-Datei“)

**Interfaces:**
- Unverändert: `static NodeTokens load(Path)`, `Optional<String> authenticate(String nodeId, String token)` liefert
  bei Erfolg die gesendete `nodeId`.

- [ ] **Step 1: Failing tests schreiben** — `NodeTokensTest` mit `@TempDir`, Helper `tokens(String content)` schreibt
  die Datei und ruft `load`.

```java
@Test void patternMatchesPrefix() {
    var t = tokens("proxy-*=W\n");
    assertThat(t.authenticate("proxy-17", "W")).contains("proxy-17");
    assertThat(t.authenticate("proxy-", "W")).contains("proxy-");
    assertThat(t.authenticate("proxy", "W")).isEmpty();
    assertThat(t.authenticate("lobby-1", "W")).isEmpty();
    assertThat(t.authenticate("Proxy-1", "W")).isEmpty();
    assertThat(t.authenticate("proxy-1", "X")).isEmpty();
}
@Test void exactEntryWinsOverPattern() {
    var t = tokens("proxy-main=E\nproxy-*=W\n");
    assertThat(t.authenticate("proxy-main", "W")).isEmpty();
    assertThat(t.authenticate("proxy-main", "E")).contains("proxy-main");
    assertThat(t.authenticate("proxy-2", "W")).contains("proxy-2");
}
@Test void longestPatternWins() {
    var t = tokens("proxy-*=A\nproxy-eu-*=B\n");
    assertThat(t.authenticate("proxy-eu-1", "A")).isEmpty();
    assertThat(t.authenticate("proxy-eu-1", "B")).contains("proxy-eu-1");
    assertThat(t.authenticate("proxy-us-1", "A")).contains("proxy-us-1");
}
@Test void bareStarMatchesAnyNonEmptyId() {
    var t = tokens("*=S\n");
    assertThat(t.authenticate("anything", "S")).contains("anything");
    assertThat(t.authenticate("", "S")).isEmpty();
}
@Test void starNotAtEndIsInvalid() {
    for (String node : List.of("pro*xy", "*-lobby", "proxy-**")) {
        assertThatThrownBy(() -> tokens(node + "=SECRET\n"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("line 1").hasMessageNotContaining("SECRET");
    }
}
@Test void duplicatePatternIsInvalid() {
    assertThatThrownBy(() -> tokens("proxy-*=A\nproxy-*=B\n"))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Duplicate");
}
@Test void toStringHidesPatternTokens() {
    assertThat(tokens("proxy-*=SECRET\n").toString()).contains("proxy-*").doesNotContain("SECRET");
}
```

- [ ] **Step 2: Tests laufen lassen, Fehlschlag sehen**

Run: `./gradlew :agora-server:test --tests 'de.kalypzo.agora.auth.NodeTokensTest'`
Expected: FAIL (Muster werden als exakte ID `proxy-*` gespeichert; `starNotAtEndIsInvalid` wirft nicht).

- [ ] **Step 3: `NodeTokens` erweitern**

`load`: Endet `node` auf `*`, ist `node` ohne das letzte Zeichen das Präfix; enthält das Präfix noch ein `*`, oder
enthält ein nicht auf `*` endender `node` ein `*`, wirf die bestehende „Invalid line“-Meldung. Präfixe in eigener
`Map<String, byte[]> patterns`, doppelte mit „Duplicate pattern …“ abweisen.
`authenticate`: leere `nodeId` → `Optional.empty()`. `expected = tokens.get(nodeId)`; ist es `null`, nimm das längste
Präfix aus `patterns`, mit dem `nodeId` beginnt. Danach unverändert vergleichen. `toString`: Muster als `prefix*`
mit aufnehmen, ohne Tokens. Klassen-Javadoc um das Muster ergänzen.

- [ ] **Step 4: Tests laufen lassen**

Run: `./gradlew :agora-server:test --tests 'de.kalypzo.agora.auth.*'`
Expected: PASS (inkl. unverändertem `AuthInterceptorTest`).

- [ ] **Step 5: README „Tokens-Datei“ ergänzen** — Absatz: `prefix*=token` gilt für jede ID mit diesem Anfang
  (Beispiel `proxy-*`, `lobby-*` für SimpleCloud/Pterodactyl); exakter Eintrag hat Vorrang, längstes Muster gewinnt;
  `*` nur am Ende; `*=token` gilt für alle Nodes. Risiko in einem Satz: Wer den Token kennt, kann jede passende ID
  annehmen und den echten Node verdrängen (`ABORTED replaced`).

- [ ] **Step 6: Gesamte Test-Suite**

Run: `./gradlew :agora-server:test`
Expected: BUILD SUCCESSFUL.

- [ ] **Step 7: Commit**

```bash
git add agora-server/src/main/java/de/kalypzo/agora/auth/NodeTokens.java \
        agora-server/src/test/java/de/kalypzo/agora/auth/NodeTokensTest.java README.md
git commit -m "feat(auth): prefix wildcard entries in the tokens file"
```

### Task 2: Pantheon-Doku (Repo `pantheon`, eigener Branch `docs/wildcard-tokens`)

**Files:**
- Modify: `docs/agora.md` (Punkt „Authentifizierung“, ca. Zeile 845)
- Modify: `docs/pantheon.md` (Tabelle Agora-Verbindung, Zeile `PANTHEON_AGORA_TOKEN`)

- [ ] **Step 1: `docs/agora.md`** — nach „eine Zeile `node_id=token`“: „oder `prefix*=token` für alle IDs mit
  diesem Anfang (z. B. `proxy-*` für dynamisch erzeugte Server); ein exakter Eintrag hat Vorrang. Ab Agora 0.3.0.“
- [ ] **Step 2: `docs/pantheon.md`** — in der Zeile `PANTHEON_AGORA_TOKEN`: „Bei dynamisch erzeugten Servern
  (SimpleCloud, Pterodactyl) teilen sich alle Server eines Musters einen Token; `PANTHEON_NODE_ID` ist dann der
  Servicename.“
- [ ] **Step 3: Commit**

```bash
git add docs/agora.md docs/pantheon.md
git commit -m "docs: wildcard agora tokens for dynamic servers"
```
