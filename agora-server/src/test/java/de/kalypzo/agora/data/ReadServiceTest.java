package de.kalypzo.agora.data;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import de.kalypzo.agora.auth.NodeIdentity;
import de.kalypzo.agora.db.Migrations;
import de.kalypzo.agora.grpc.DataEndpoints;
import de.kalypzo.agora.proto.v1.*;
import de.kalypzo.agora.service.AgoraService;
import de.kalypzo.agora.sql.SqlFragment;
import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.postgresql.PostgreSQLContainer;

class ReadServiceTest {

    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");
    static HikariDataSource ds;

    static final FieldSpec LEVEL = FieldSpec.newBuilder().setNamespace("lobby").setName("level")
            .setType(ScalarType.LONG).setDefaultValue(lv(1)).build();
    static final FieldSpec NAME = FieldSpec.newBuilder().setNamespace("pantheon").setName("name")
            .setType(ScalarType.STRING).build();
    static final FieldSpec COINS = FieldSpec.newBuilder().setNamespace("economy").setName("coins")
            .setType(ScalarType.LONG).setDefaultValue(lv(0)).build();
    static final FieldSpec SCORE = FieldSpec.newBuilder().setNamespace("lobby").setName("score")
            .setType(ScalarType.LONG).setDefaultValue(lv(0)).build();


    final List<String> holderCalls = new ArrayList<>();
    Consumer<UUID> beforeRead = p -> {};
    Server server;
    ManagedChannel channel;
    AgoraGrpc.AgoraBlockingStub stub;

    static Value lv(long v) {
        return Value.newBuilder().setLongValue(v).build();
    }

    static Value sv(String v) {
        return Value.newBuilder().setStringValue(v).build();
    }

    @BeforeAll
    static void start() {
        postgres.start();
        HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl(postgres.getJdbcUrl());
        cfg.setUsername(postgres.getUsername());
        cfg.setPassword(postgres.getPassword());
        cfg.setMaximumPoolSize(4);
        ds = new HikariDataSource(cfg);
        Migrations.migrate(ds);
    }

    @AfterAll
    static void stop() {
        ds.close();
        postgres.stop();
    }

    @BeforeEach
    void setUp() throws Exception {
        exec("TRUNCATE pantheon_player, pantheon_doc");
        holderCalls.clear();
        beforeRead = p -> {};
        AgoraService service = new AgoraService();
        HolderSink sink = (node, player) -> {
            holderCalls.add(node + ":" + player);
            beforeRead.accept(player);
        };
        DataEndpoints.register(service, new ReadService(ds, sink));
        ServerInterceptor identity = new ServerInterceptor() {
            @Override
            public <Q, R> ServerCall.Listener<Q> interceptCall(
                    ServerCall<Q, R> call, Metadata headers, ServerCallHandler<Q, R> next) {
                Context ctx = Context.current().withValue(NodeIdentity.CONTEXT_KEY, new NodeIdentity("paper-1"));
                return Contexts.interceptCall(ctx, call, headers, next);
            }
        };
        String name = "read-" + System.nanoTime();
        server = InProcessServerBuilder.forName(name).addService(service).intercept(identity).build().start();
        channel = InProcessChannelBuilder.forName(name).build();
        stub = AgoraGrpc.newBlockingStub(channel).withDeadlineAfter(5, TimeUnit.SECONDS);
    }

    @AfterEach
    void tearDown() {
        channel.shutdownNow();
        server.shutdownNow();
    }

    static void exec(String sql) throws SQLException {
        try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    static void player(UUID p, String ns, String json) throws SQLException {
        exec("INSERT INTO pantheon_player (player, namespace, data) VALUES ('" + p + "', '" + ns + "', '" + json
                + "'::jsonb)");
    }

    static void doc(String store, String id, String json, String expires) throws SQLException {
        exec("INSERT INTO pantheon_doc (store, id, data, expires_at) VALUES ('" + store + "', '" + id + "', '" + json
                + "'::jsonb, " + (expires == null ? "NULL" : "now() + interval '" + expires + "'") + ")");
    }

    static QueryTarget players() {
        return QueryTarget.newBuilder().setPlayers(true).build();
    }

    static QueryTarget store(String s) {
        return QueryTarget.newBuilder().setStore(s).build();
    }

    static Condition gte(FieldSpec f, long v) {
        return Condition.newBuilder().setField(f)
                .setPredicate(Predicate.newBuilder().setGte(lv(v))).build();
    }

    static Sort desc(FieldSpec f) {
        return Sort.newBuilder().setField(f).setDescending(true).build();
    }

    static Sort asc(FieldSpec f) {
        return Sort.newBuilder().setField(f).build();
    }

    QueryResponse query(QueryTarget t, QuerySpec spec) {
        return stub.query(QueryRequest.newBuilder().setTarget(t).setSpec(spec).build());
    }

    static String playerOf(DocSnapshot d) {
        return d.getDoc().getPlayer();
    }

    // ---------- LoadPlayer / Load ----------

    @Test
    void loadPlayerRegistersHolderBeforeReading() throws Exception {
        UUID p = UUID.randomUUID();
        player(p, "pantheon", "{\"name\":\"Alex\"}");
        beforeRead = id -> {
            try {
                player(id, "race", "{\"laps\":3}");
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        };
        LoadPlayerResponse r = stub.loadPlayer(LoadPlayerRequest.newBuilder().setPlayer(p.toString()).build());
        assertThat(holderCalls).containsExactly("paper-1:" + p);
        assertThat(r.getRowsList()).extracting(row -> row.getRef().getPlayerRow().getNamespace())
                .containsExactly("pantheon", "race");
        Row race = r.getRows(1);
        assertThat(race.getDataMap().get("laps").getLongValue()).isEqualTo(3);
        assertThat(race.getVersion()).isPositive();
    }

    @Test
    void loadUnknownPlayerReturnsNoRows() {
        LoadPlayerResponse r = stub.loadPlayer(
                LoadPlayerRequest.newBuilder().setPlayer(UUID.randomUUID().toString()).build());
        assertThat(r.getRowsList()).isEmpty();
        LoadResponse l = stub.load(LoadRequest.newBuilder()
                .setDoc(DocRef.newBuilder().setPlayer(UUID.randomUUID().toString())).build());
        assertThat(l.getRowsList()).isEmpty();
    }

    @Test
    void loadDoesNotRegisterHolder() throws Exception {
        UUID p = UUID.randomUUID();
        player(p, "pantheon", "{\"name\":\"Alex\"}");
        LoadResponse l = stub.load(LoadRequest.newBuilder()
                .setDoc(DocRef.newBuilder().setPlayer(p.toString())).build());
        assertThat(l.getRowsCount()).isEqualTo(1);
        assertThat(holderCalls).isEmpty();
    }

    @Test
    void expiredStoreDocIsHidden() throws Exception {
        doc("lobby:clans", "live", "{\"score\":5}", "1 hour");
        doc("lobby:clans", "forever", "{\"score\":6}", null);
        doc("lobby:clans", "dead", "{\"score\":7}", "-1 hour");

        DocRef dead = DocRef.newBuilder().setStoreDoc(StoreDoc.newBuilder().setStore("lobby:clans").setId("dead")).build();
        DocRef live = DocRef.newBuilder().setStoreDoc(StoreDoc.newBuilder().setStore("lobby:clans").setId("live")).build();
        assertThat(stub.load(LoadRequest.newBuilder().setDoc(dead).build()).getRowsList()).isEmpty();
        LoadResponse l = stub.load(LoadRequest.newBuilder().setDoc(live).build());
        assertThat(l.getRowsCount()).isEqualTo(1);
        assertThat(l.getRows(0).getRef().getStoreDoc().getId()).isEqualTo("live");

        QueryResponse q = query(store("lobby:clans"), QuerySpec.getDefaultInstance());
        assertThat(q.getDocsList()).extracting(d -> d.getDoc().getStoreDoc().getId())
                .containsExactly("forever", "live");
        assertThat(stub.count(CountRequest.newBuilder().setTarget(store("lobby:clans")).build()).getCount())
                .isEqualTo(2);
    }

    // ---------- Query / Count ----------

    @Test
    void playerQueryUsesDefaultForMissingNamespaceRow() throws Exception {
        UUID a = UUID.randomUUID(), b = UUID.randomUUID();
        player(a, "pantheon", "{\"name\":\"A\"}");
        player(b, "pantheon", "{\"name\":\"B\"}");
        player(b, "lobby", "{\"level\":0}");
        QueryResponse q = query(players(), QuerySpec.newBuilder().addWhere(gte(LEVEL, 1)).build());
        assertThat(q.getDocsList()).extracting(ReadServiceTest::playerOf).containsExactly(a.toString());
        assertThat(stub.count(CountRequest.newBuilder().setTarget(players()).addWhere(gte(LEVEL, 1)).build())
                .getCount()).isEqualTo(1);
    }

    @Test
    void playerQueryReturnsAllNamespacesIncludingName() throws Exception {
        UUID a = UUID.randomUUID();
        player(a, "pantheon", "{\"name\":\"A\"}");
        player(a, "lobby", "{\"level\":4}");
        player(a, "economy", "{\"coins\":9}");
        QueryResponse q = query(players(), QuerySpec.newBuilder().addWhere(gte(LEVEL, 1)).build());
        assertThat(q.getDocsCount()).isEqualTo(1);
        DocSnapshot d = q.getDocs(0);
        assertThat(d.getRowsList()).extracting(r -> r.getRef().getPlayerRow().getNamespace())
                .containsExactlyInAnyOrder("pantheon", "lobby", "economy");
        Row pan = d.getRowsList().stream()
                .filter(r -> r.getRef().getPlayerRow().getNamespace().equals("pantheon")).findFirst().orElseThrow();
        assertThat(pan.getDataMap().get("name").getStringValue()).isEqualTo("A");
    }

    @Test
    void sortIsDeterministicOnTies() throws Exception {
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            UUID p = UUID.randomUUID();
            ids.add(p);
            player(p, "pantheon", "{\"name\":\"n" + i + "\"}");
            player(p, "economy", "{\"coins\":10}");
        }
        QuerySpec spec = QuerySpec.newBuilder().addSort(desc(COINS)).build();
        List<String> first = query(players(), spec).getDocsList().stream().map(ReadServiceTest::playerOf).toList();
        List<String> second = query(players(), spec).getDocsList().stream().map(ReadServiceTest::playerOf).toList();
        assertThat(first).isEqualTo(second).hasSize(6);
        assertThat(first).isEqualTo(ids.stream().map(UUID::toString).sorted().toList());

        for (int i = 0; i < 4; i++) doc("lobby:clans", "d" + i, "{\"score\":1}", null);
        QueryResponse sd = query(store("lobby:clans"), QuerySpec.newBuilder().addSort(desc(SCORE)).build());
        assertThat(sd.getDocsList()).extracting(d -> d.getDoc().getStoreDoc().getId())
                .containsExactly("d0", "d1", "d2", "d3");
    }

    @Test
    void storeTieBreakIsBinary() throws Exception {
        for (String id : List.of("B", "a", "_c", "A")) doc("lobby:clans", id, "{\"score\":1}", null);
        QueryResponse q = query(store("lobby:clans"), QuerySpec.newBuilder().addSort(desc(SCORE)).build());
        assertThat(q.getDocsList()).extracting(d -> d.getDoc().getStoreDoc().getId())
                .containsExactly("A", "B", "_c", "a");
    }

    @Test
    void storeFieldFromOtherNamespaceRejected() {
        Condition foreign = Condition.newBuilder().setField(COINS)
                .setPredicate(Predicate.newBuilder().setExists(true)).build();
        List<Runnable> calls = List.of(
                () -> query(store("lobby:clans"), QuerySpec.newBuilder().addWhere(foreign).build()),
                () -> query(store("lobby:clans"), QuerySpec.newBuilder().addSort(desc(COINS)).build()),
                () -> stub.count(CountRequest.newBuilder().setTarget(store("lobby:clans")).addWhere(foreign).build()));
        for (Runnable call : calls) {
            assertThatThrownBy(call::run).isInstanceOfSatisfying(StatusRuntimeException.class,
                    e -> assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT));
        }
        // the store's own namespace is fine
        assertThat(query(store("lobby:clans"), QuerySpec.newBuilder().addSort(desc(SCORE)).build()).getDocsCount())
                .isZero();
    }

    @Test
    void limitAbove1000IsRejected() {
        assertThatThrownBy(() -> query(players(), QuerySpec.newBuilder().setLimit(1001).build()))
                .isInstanceOfSatisfying(StatusRuntimeException.class,
                        e -> assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT));
        assertThatThrownBy(() -> query(players(), QuerySpec.newBuilder().setLimit(-1).build()))
                .isInstanceOfSatisfying(StatusRuntimeException.class,
                        e -> assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT));
        assertThatThrownBy(() -> query(players(), QuerySpec.newBuilder().setOffset(-1).build()))
                .isInstanceOfSatisfying(StatusRuntimeException.class,
                        e -> assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT));
        assertThat(query(players(), QuerySpec.newBuilder().setLimit(1000).build()).getDocsCount()).isZero();
    }

    @Test
    void defaultLimitIs100() throws Exception {
        for (int i = 0; i < 105; i++) doc("lobby:clans", "d" + i, "{}", null);
        assertThat(query(store("lobby:clans"), QuerySpec.getDefaultInstance()).getDocsCount()).isEqualTo(100);
    }

    @Test
    void offsetPagesWithoutGapsOrDuplicates() throws Exception {
        for (int i = 0; i < 7; i++) {
            UUID p = UUID.randomUUID();
            player(p, "pantheon", "{\"name\":\"n" + i + "\"}");
            player(p, "economy", "{\"coins\":" + (i % 3) + "}");
        }
        List<String> all = query(players(), QuerySpec.newBuilder().addSort(desc(COINS)).build())
                .getDocsList().stream().map(ReadServiceTest::playerOf).toList();
        List<String> paged = new ArrayList<>();
        for (int off = 0; off < 7; off += 3) {
            paged.addAll(query(players(), QuerySpec.newBuilder().addSort(desc(COINS)).setLimit(3).setOffset(off).build())
                    .getDocsList().stream().map(ReadServiceTest::playerOf).toList());
        }
        assertThat(all).hasSize(7).doesNotHaveDuplicates();
        assertThat(paged).isEqualTo(all);
    }

    static List<String> playersOf(String sql, List<?> params) throws SQLException {
        List<String> out = new ArrayList<>();
        try (Connection c = ds.getConnection(); var ps = c.prepareStatement(sql)) {
            for (int i = 0; i < params.size(); i++) ps.setObject(i + 1, params.get(i));
            try (var rs = ps.executeQuery()) {
                while (rs.next()) out.add(rs.getString(1));
            }
        }
        return out;
    }

    /** Whether the index path proves its page: {@code limit} rows, the last one strictly ahead of the default. */
    static boolean provable(SqlFragment sql, int limit) throws SQLException {
        int rows = 0;
        boolean lastAhead = false;
        try (Connection c = ds.getConnection(); var ps = c.prepareStatement(sql.sql())) {
            for (int i = 0; i < sql.params().size(); i++) ps.setObject(i + 1, sql.params().get(i));
            try (var rs = ps.executeQuery()) {
                while (rs.next()) {
                    rows++;
                    lastAhead = rs.getBoolean(2);
                }
            }
        }
        return rows == limit && lastAhead;
    }

    /**
     * #11: a ranking by one field DESC is read from the field's namespace rows in index order; players without such a
     * row (E9: they rank with the default) only come in when the page reaches the default. Every result must equal
     * that of the E9 query ({@link ReadService#playerQuerySql}), which stays the fallback. Covers LONG with and
     * without default, STRING ({@code COLLATE "C"}), DOUBLE (incl. -0.0), BOOLEAN, explicit JSON nulls, conditions on
     * another namespace, on the sort field and on the pantheon row.
     */
    @Test
    void rankingEqualsE9QueryForEveryShape() throws Exception {
        FieldSpec gems = FieldSpec.newBuilder().setNamespace("economy").setName("gems").setType(ScalarType.LONG).build();
        FieldSpec title = FieldSpec.newBuilder().setNamespace("economy").setName("title").setType(ScalarType.STRING)
                .setDefaultValue(sv("m")).build();
        FieldSpec rate = FieldSpec.newBuilder().setNamespace("economy").setName("rate").setType(ScalarType.DOUBLE)
                .setDefaultValue(Value.newBuilder().setDoubleValue(0.5)).build();
        FieldSpec vip = FieldSpec.newBuilder().setNamespace("economy").setName("vip").setType(ScalarType.BOOLEAN)
                .setDefaultValue(Value.newBuilder().setBoolValue(false)).build();
        Condition named = Condition.newBuilder().setField(NAME).setPredicate(Predicate.newBuilder().setExists(true))
                .build();
        java.util.Random random = new java.util.Random(11);
        String[] rates = {"0.25", "0.5", "1.5", "-0.0", "null"};
        String[] titles = {"a", "M", "m", "z", "mm"};
        for (int i = 0; i < 80; i++) {
            UUID p = UUID.randomUUID();
            // a few without pantheon row, a few without name
            if (i % 9 != 0) player(p, "pantheon", i % 7 == 0 ? "{}" : "{\"name\":\"n" + i + "\"}");
            if (i % 4 != 0) {
                StringBuilder json = new StringBuilder("{");
                // above, at and below the default 0; sometimes absent
                if (random.nextInt(5) > 0) json.append("\"coins\":").append(random.nextInt(5) - 1).append(',');
                if (random.nextBoolean()) {
                    // an explicit JSON null counts as absent
                    int g = random.nextInt(5);
                    json.append("\"gems\":").append(g == 4 ? "null" : String.valueOf(g)).append(',');
                }
                if (random.nextBoolean()) json.append("\"rate\":").append(rates[random.nextInt(rates.length)]).append(',');
                if (random.nextBoolean()) json.append("\"vip\":").append(random.nextBoolean()).append(',');
                if (random.nextBoolean()) json.append("\"title\":\"").append(titles[random.nextInt(titles.length)])
                        .append("\",");
                if (json.length() > 1) json.setLength(json.length() - 1);
                player(p, "economy", json.append('}').toString());
            }
            if (random.nextBoolean()) player(p, "lobby", "{\"level\":" + random.nextInt(4) + "}");
        }

        int fastPathTaken = 0;
        int checked = 0;
        for (FieldSpec sortBy : List.of(COINS, gems, title, rate, vip)) {
            for (List<Condition> where : List.of(
                    List.<Condition>of(), List.of(gte(LEVEL, 2)), List.of(gte(COINS, 1)), List.of(named))) {
                for (int limit : new int[] {1, 3, 10, 70}) {
                    for (int offset : new int[] {0, 2, 25}) {
                        QuerySpec spec = QuerySpec.newBuilder().addAllWhere(where).addSort(desc(sortBy))
                                .setLimit(limit).setOffset(offset).build();
                        SqlFragment e9 = ReadService.playerQuerySql(spec, limit);
                        List<String> expected = playersOf(e9.sql(), e9.params());
                        assertThat(query(players(), spec).getDocsList()).extracting(ReadServiceTest::playerOf)
                                .as("%s where=%s limit=%d offset=%d", sortBy.getName(), where.size(), limit, offset)
                                .isEqualTo(expected);
                        checked++;
                        SqlFragment ranked = ReadService.rankedPlayerQuerySql(spec, limit);
                        if (provable(ranked, limit)) fastPathTaken++;
                    }
                }
            }
        }
        assertThat(checked).isEqualTo(240);
        // the data must exercise the index path too, not only the fallback
        assertThat(fastPathTaken).isGreaterThan(10);
    }

    @Test
    void rankingIsOnlyForOneDescendingFieldOutsidePantheon() {
        assertThat(ReadService.rankedPlayerQuerySql(QuerySpec.newBuilder().addSort(asc(COINS)).build(), 10)).isNull();
        assertThat(ReadService.rankedPlayerQuerySql(QuerySpec.newBuilder().addSort(desc(NAME)).build(), 10)).isNull();
        assertThat(ReadService.rankedPlayerQuerySql(
                QuerySpec.newBuilder().addSort(desc(COINS)).addSort(desc(LEVEL)).build(), 10)).isNull();
        assertThat(ReadService.rankedPlayerQuerySql(QuerySpec.newBuilder().build(), 10)).isNull();
        assertThat(ReadService.rankedPlayerQuerySql(QuerySpec.newBuilder().addSort(desc(COINS)).build(), 10))
                .isNotNull();
    }

    // ---------- Versions ----------

    @Test
    void versionsReportZeroForMissingRow() throws Exception {
        UUID p = UUID.randomUUID();
        player(p, "economy", "{\"coins\":1}");
        doc("lobby:clans", "a", "{}", null);
        RowRef present = RowRef.newBuilder().setPlayerRow(
                PlayerRow.newBuilder().setPlayer(p.toString()).setNamespace("economy")).build();
        RowRef missing = RowRef.newBuilder().setPlayerRow(
                PlayerRow.newBuilder().setPlayer(p.toString()).setNamespace("race")).build();
        RowRef docPresent = RowRef.newBuilder().setStoreDoc(StoreDoc.newBuilder().setStore("lobby:clans").setId("a")).build();
        RowRef docMissing = RowRef.newBuilder().setStoreDoc(StoreDoc.newBuilder().setStore("lobby:clans").setId("zz")).build();
        VersionsResponse r = stub.versions(VersionsRequest.newBuilder()
                .addRows(present).addRows(missing).addRows(docPresent).addRows(docMissing).build());
        assertThat(r.getVersionsList()).extracting(RowVersion::getRef)
                .containsExactly(present, missing, docPresent, docMissing);
        assertThat(r.getVersions(0).getVersion()).isPositive();
        assertThat(r.getVersions(1).getVersion()).isZero();
        assertThat(r.getVersions(2).getVersion()).isPositive();
        assertThat(r.getVersions(3).getVersion()).isZero();
    }

    @Test
    void versionsForPlayersReturnAllRows() throws Exception {
        UUID p = UUID.randomUUID(), other = UUID.randomUUID();
        player(p, "pantheon", "{\"name\":\"P\"}");
        player(p, "economy", "{\"coins\":1}");
        player(other, "pantheon", "{\"name\":\"O\"}");
        VersionsResponse r = stub.versions(VersionsRequest.newBuilder().addPlayers(p.toString()).build());
        assertThat(r.getVersionsList()).extracting(v -> v.getRef().getPlayerRow().getNamespace())
                .containsExactlyInAnyOrder("pantheon", "economy");
        assertThat(r.getVersionsList()).allSatisfy(v -> {
            assertThat(v.getRef().getPlayerRow().getPlayer()).isEqualTo(p.toString());
            assertThat(v.getVersion()).isPositive();
        });
    }
}
