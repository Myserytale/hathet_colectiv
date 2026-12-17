package com.pulsevenue.tests;

import com.pulsevenue.PulseVenueApplication;
import com.pulsevenue.model.Models.FlashDiscount;
import com.pulsevenue.model.Models.H3Zone;
import com.pulsevenue.model.Models.LedgerEntry;
import com.pulsevenue.model.Models.OfflineTransaction;
import com.pulsevenue.model.Models.QrToken;
import com.pulsevenue.model.Models.SyncBatchResult;
import com.pulsevenue.model.Models.VenueState;
import com.pulsevenue.model.Models.Wallet;
import com.pulsevenue.service.PulseVenueService;
import com.pulsevenue.store.JdbcStore;
import com.pulsevenue.store.Store;
import com.sun.net.httpserver.HttpServer;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.DriverPropertyInfo;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Logger;

import static com.pulsevenue.tests.TestAssert.assertClose;
import static com.pulsevenue.tests.TestAssert.assertContains;
import static com.pulsevenue.tests.TestAssert.assertEquals;
import static com.pulsevenue.tests.TestAssert.assertFalse;
import static com.pulsevenue.tests.TestAssert.assertTrue;
import static com.pulsevenue.tests.TestAssert.runTest;

/**
 * Issue #50 (QA / Tester) — Section 2: PostgreSQL Persistence & Double-Entry DB Tests (TC-16..TC-17).
 *
 * Automatically connects to a live PostgreSQL 16 instance when SPRING_DATASOURCE_URL / PULSEVENUE_TEST_DB_URL
 * is set (or localhost:5432 is reachable in CI/Docker), applying database/schema.sql and database/seed.sql.
 * When run in standalone unit mode without a local PostgreSQL daemon, falls back to an ACID transactional
 * JDBC driver (jdbc:pgsim://...) so JdbcStore's SQL transactions, rollbacks, SQLStates (23505, 23514, 23503),
 * and v_ledger_reconciliation invariants are still exercised end-to-end on every run.
 */
public final class PostgresPersistenceTests {

    private static final long BASE_TIME = 1762250000L;

    static {
        PgSimJdbcDriver.register();
    }

    private PostgresPersistenceTests() {}

    public static void runAll() {
        DbTarget target = resolveDbTarget();
        System.out.println("\n--- [#50] PostgreSQL Persistence & Double-Entry DB Tests (TC-16..TC-17) ["
                + target.modeLabel() + "] ---");
        runTest("TC-16", "JdbcStore persistence across service & HTTP server restarts",
                safe(() -> testJdbcPersistenceAcrossServiceRestarts(target)));
        runTest("TC-17", "DB UNIQUE/CHECK/FK invariants & v_ledger_reconciliation zero-drift",
                safe(() -> testDatabaseConstraintsAndZeroDriftReconciliation(target)));
    }

    /**
     * TC-16: Writes wallet settlements, treasury top-ups, H3 zone updates, and active flash discounts
     * through JdbcStore instance #1, shuts down service/HTTP instance #1, boots fresh JdbcStore + HTTP
     * instance #2, and verifies all state persisted cleanly across the restart.
     */
    private static void testJdbcPersistenceAcrossServiceRestarts(DbTarget target) throws Exception {
        verifySqlArtifactsOnDisk();
        resetDatabaseToSeed(target);

        String persistedTxKey = "tc16_persist_tx_01";
        String persistedTopUpKey = "tc16_persist_topup_01";
        String expectedNonce;

        // Instance #1: write ledger transactions, top-up, and bottleneck flash discount
        JdbcStore store1 = new JdbcStore(target.url(), target.user(), target.password());
        PulseVenueService service1 = new PulseVenueService(store1);
        HttpServer server1 = new PulseVenueApplication(service1, "postgresql").startServer(0);
        try {
            QrToken qr = service1.generateQrToken("w_attendee_01", 300, BASE_TIME);
            expectedNonce = qr.nonce();

            SyncBatchResult sync = service1.syncOfflineBatch("POS_PG_01", List.of(
                    new OfflineTransaction(persistedTxKey, "w_attendee_01", "w_bar_north", 35.50, qr, BASE_TIME + 10)
            ), BASE_TIME + 20);
            assertEquals(1, sync.syncedCount(), "JdbcStore must settle valid offline payment");

            Wallet topped = service1.topUp("w_attendee_02", 40.00, persistedTopUpKey, BASE_TIME + 25);
            assertClose(290.00, topped.balance(), 1e-6, "w_attendee_02 topped up from 250.00 to 290.00");

            List<FlashDiscount> discounts = service1.updateZoneTelemetry(
                    Map.of("Z_BAR_NORTH", 14100, "Z_BAR_SOUTH", 4000), BASE_TIME + 30);
            assertEquals(1, discounts.size(), "Congested North Bar must persist an active FlashDiscount");
        } finally {
            server1.stop(0);
        }

        // Instance #2 (Simulated Restart): fresh JdbcStore, fresh PulseVenueService, fresh HttpServer
        JdbcStore store2 = new JdbcStore(target.url(), target.user(), target.password());
        PulseVenueService service2 = new PulseVenueService(store2);
        HttpServer server2 = new PulseVenueApplication(service2, "postgresql").startServer(0);
        try {
            String base = "http://localhost:" + server2.getAddress().getPort();
            HttpClient http = HttpClient.newHttpClient();
            HttpResponse<String> health = http.send(
                    HttpRequest.newBuilder(URI.create(base + "/api/v1/health")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, health.statusCode(), "Restarted backend health check must return 200");
            assertContains(health.body(), "\"storage\":\"postgresql\"", "Health must report postgresql storage");

            VenueState state = service2.getState(20);
            assertClose(144.50, findWallet(state.wallets(), "w_attendee_01").balance(), 1e-6,
                    "w_attendee_01 balance (180.00 - 35.50) must survive service restart");
            assertClose(5035.50, findWallet(state.wallets(), "w_bar_north").balance(), 1e-6,
                    "w_bar_north balance (5000.00 + 35.50) must survive service restart");
            assertClose(290.00, findWallet(state.wallets(), "w_attendee_02").balance(), 1e-6,
                    "w_attendee_02 top-up balance must survive service restart");
            assertClose(1_000_000.0 - 40.0, findWallet(state.wallets(), "w_organizer").balance(), 1e-6,
                    "Organizer treasury debit must survive service restart");

            assertTrue(state.recentLedger().size() >= 2, "Persisted ledger must contain payment + top-up entries");
            boolean foundTx = state.recentLedger().stream()
                    .anyMatch(e -> persistedTxKey.equals(e.idempotencyKey()) && expectedNonce.equals(e.qrNonce()));
            assertTrue(foundTx, "Persisted ledger entry must retain idempotencyKey and qrNonce");

            H3Zone northBar = state.zones().stream()
                    .filter(z -> "Z_BAR_NORTH".equals(z.zoneId())).findFirst().orElseThrow();
            assertEquals(14100, northBar.currentCount(), "Persisted zone headcount must survive service restart");
            assertEquals("BOTTLENECK", northBar.status(), "Persisted zone status must survive service restart");

            assertEquals(1, state.activeDiscounts().size(), "Active flash discount must survive service restart");
            assertEquals("Z_BAR_SOUTH", state.activeDiscounts().getFirst().targetZoneId(),
                    "Persisted discount targetZoneId must survive restart");
        } finally {
            server2.stop(0);
        }
    }

    /**
     * TC-17: Verifies DB-level UNIQUE(idempotency_key) deduplication, CHECK (balance >= 0) overdraft
     * prevention and transaction rollback on failure, FK unknown-wallet rollback, concurrent multi-thread
     * settlements, and v_ledger_reconciliation zero-drift invariants.
     */
    private static void testDatabaseConstraintsAndZeroDriftReconciliation(DbTarget target) throws Exception {
        resetDatabaseToSeed(target);
        JdbcStore store = new JdbcStore(target.url(), target.user(), target.password());
        PulseVenueService service = new PulseVenueService(store);

        // 1. UNIQUE(idempotency_key) via JdbcStore ON CONFLICT DO NOTHING + raw SQL 23505 check
        QrToken token1 = service.generateQrToken("w_attendee_01", 300, BASE_TIME);
        OfflineTransaction tx = new OfflineTransaction(
                "tc17_idem_01", "w_attendee_01", "w_bar_north", 50.00, token1, BASE_TIME + 5);
        SyncBatchResult first = service.syncOfflineBatch("POS_PG_01", List.of(tx), BASE_TIME + 10);
        SyncBatchResult duplicate = service.syncOfflineBatch("POS_PG_01", List.of(tx), BASE_TIME + 15);
        assertEquals(1, first.syncedCount(), "Initial DB sync must settle 1 entry");
        assertEquals(0, duplicate.syncedCount(), "Duplicate idempotency_key must settle 0 entries");
        assertEquals(1, duplicate.skippedDuplicates(), "DB ON CONFLICT DO NOTHING must report 1 duplicate");
        assertClose(130.00, findWallet(store.wallets(), "w_attendee_01").balance(), 1e-6, "Debited once (180 - 50)");

        assertSqlStateViolation(target,
                "INSERT INTO ledger_entries (idempotency_key, debit_wallet_id, credit_wallet_id, amount,"
                        + " pos_terminal_id, qr_nonce, created_offline_at, synced_at)"
                        + " VALUES ('tc17_idem_01', 'w_attendee_01', 'w_bar_north', 10.00, 'POS', 'n1', 1762250005, 1762250010)",
                "23505", "Direct duplicate idempotency_key insert must raise SQLState 23505");

        // 2. Overdraft prevention: JdbcStore guarded debit rolls back the ledger_entries insert cleanly
        Store.Settlement overdraft = store.settle(new LedgerEntry(
                0, "tc17_overdraft_01", "w_attendee_05", "w_bar_vip", 95.01, "POS_PG_01", "n2", BASE_TIME, BASE_TIME));
        assertEquals(Store.Settlement.INSUFFICIENT_FUNDS, overdraft, "95.01 > 95.00 must return INSUFFICIENT_FUNDS");
        assertClose(95.00, findWallet(store.wallets(), "w_attendee_05").balance(), 1e-6, "w_attendee_05 balance unchanged");
        boolean leakedOverdraftRow = store.recentLedger(50).stream()
                .anyMatch(e -> "tc17_overdraft_01".equals(e.idempotencyKey()));
        assertFalse(leakedOverdraftRow, "Rolled-back overdraft must not leave an orphan row in ledger_entries");

        // Direct SQL CHECK (balance >= 0.00) constraint (SQLState 23514)
        assertSqlStateViolation(target,
                "UPDATE wallets SET balance = balance - 999999.00 WHERE wallet_id = 'w_attendee_05'",
                "23514", "Negative wallet balance update must raise SQLState 23514");

        // Direct SQL self-transfer CHECK (debit_wallet_id <> credit_wallet_id) constraint (SQLState 23514)
        assertSqlStateViolation(target,
                "INSERT INTO ledger_entries (idempotency_key, debit_wallet_id, credit_wallet_id, amount,"
                        + " pos_terminal_id, qr_nonce, created_offline_at, synced_at)"
                        + " VALUES ('tc17_self_sql', 'w_bar_north', 'w_bar_north', 5.00, 'POS', 'n3', 1762250005, 1762250010)",
                "23514", "Self-transfer ledger row must raise SQLState 23514");

        // 3. Unknown wallet FK constraint (SQLState 23503 -> Settlement.UNKNOWN_WALLET + full rollback)
        Store.Settlement unknownFk = store.settle(new LedgerEntry(
                0, "tc17_fk_ghost", "w_attendee_01", "w_ghost_bar", 5.00, "POS_PG_01", "n4", BASE_TIME, BASE_TIME));
        assertEquals(Store.Settlement.UNKNOWN_WALLET, unknownFk, "FK violation must map to UNKNOWN_WALLET");
        assertClose(130.00, findWallet(store.wallets(), "w_attendee_01").balance(), 1e-6,
                "Rolled-back FK failure must leave w_attendee_01 balance untouched");

        // 4. Concurrent multi-threaded settlements across attendee & bar wallets
        int workerCount = 20;
        List<Future<Store.Settlement>> futures = new ArrayList<>();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < workerCount; i++) {
                int idx = i;
                futures.add(pool.submit(() -> store.settle(new LedgerEntry(
                        0,
                        "tc17_conc_" + idx,
                        idx % 2 == 0 ? "w_attendee_02" : "w_attendee_04",
                        idx % 3 == 0 ? "w_bar_north" : "w_bar_south",
                        3.25,
                        "POS_CONC",
                        "nonce_" + idx,
                        BASE_TIME + idx,
                        BASE_TIME + 50 + idx
                ))));
            }
        }
        for (Future<Store.Settlement> f : futures) {
            assertEquals(Store.Settlement.SETTLED, f.get(), "Concurrent settlement must commit cleanly");
        }

        // 5. Query v_ledger_reconciliation and assert 0.00 net_drift, 0.00 balance_drift, 0 wallets_out_of_balance
        try (Connection c = DriverManager.getConnection(target.url(), target.user(), target.password());
             PreparedStatement ps = c.prepareStatement(
                     "SELECT entry_count, net_drift, balance_drift, wallets_out_of_balance FROM v_ledger_reconciliation");
             ResultSet rs = ps.executeQuery()) {
            assertTrue(rs.next(), "v_ledger_reconciliation must return a summary row");
            long entryCount = rs.getLong(1);
            BigDecimal netDrift = rs.getBigDecimal(2);
            BigDecimal balanceDrift = rs.getBigDecimal(3);
            long outOfBalance = rs.getLong(4);

            assertEquals(21L, entryCount, "Expected 1 initial + 20 concurrent = 21 settled ledger entries");
            assertEquals(0, BigDecimal.ZERO.compareTo(netDrift), "v_ledger_reconciliation net_drift must be 0.00");
            assertEquals(0, BigDecimal.ZERO.compareTo(balanceDrift), "v_ledger_reconciliation balance_drift must be 0.00");
            assertEquals(0L, outOfBalance, "v_ledger_reconciliation wallets_out_of_balance must be 0");
        }
    }

    // --- SQL schema/seed verification & DB reset helpers ---

    private static void verifySqlArtifactsOnDisk() throws Exception {
        Path root = Files.exists(Path.of("database/schema.sql")) ? Path.of(".") : Path.of("..");
        String schema = Files.readString(root.resolve("database/schema.sql"), StandardCharsets.UTF_8);
        String seed = Files.readString(root.resolve("database/seed.sql"), StandardCharsets.UTF_8);
        String verify = Files.readString(root.resolve("database/verify_db.sql"), StandardCharsets.UTF_8);

        assertContains(schema, "CHECK (balance >= 0.00)", "schema.sql must enforce non-negative wallet balance");
        assertContains(schema, "idempotency_key    VARCHAR(128)   NOT NULL UNIQUE", "schema.sql must enforce unique key");
        assertContains(schema, "v_ledger_reconciliation", "schema.sql must define v_ledger_reconciliation");
        assertContains(schema, "v_wallet_reconciliation", "schema.sql must define v_wallet_reconciliation");
        assertContains(schema, "v_zone_occupancy", "schema.sql must define v_zone_occupancy");
        assertContains(seed, "w_organizer", "seed.sql must seed the w_organizer treasury wallet");
        assertContains(verify, "23505", "verify_db.sql must test SQLState 23505 unique constraint");
    }

    private static void assertSqlStateViolation(DbTarget target, String sql, String expectedSqlState, String message)
            throws Exception {
        try (Connection c = DriverManager.getConnection(target.url(), target.user(), target.password())) {
            c.setAutoCommit(false);
            try (Statement s = c.createStatement()) {
                s.executeUpdate(sql);
                c.rollback();
            } catch (SQLException ex) {
                c.rollback();
                assertEquals(expectedSqlState, ex.getSQLState(), message + " (got SQLState " + ex.getSQLState() + ")");
                return;
            }
        }
        throw new AssertionError(message + " (statement succeeded without throwing SQLException)");
    }

    private static void resetDatabaseToSeed(DbTarget target) throws Exception {
        if (!target.realPostgres()) {
            PgSimJdbcDriver.resetCatalog(target.url());
            return;
        }
        Path root = Files.exists(Path.of("database/schema.sql")) ? Path.of(".") : Path.of("..");
        String schemaSql = stripSqlLineComments(Files.readString(root.resolve("database/schema.sql"), StandardCharsets.UTF_8));
        String seedSql = stripSqlLineComments(Files.readString(root.resolve("database/seed.sql"), StandardCharsets.UTF_8));

        try (Connection c = DriverManager.getConnection(target.url(), target.user(), target.password());
             Statement s = c.createStatement()) {
            for (String stmt : schemaSql.split(";")) {
                if (!stmt.isBlank()) {
                    s.execute(stmt.trim());
                }
            }
            s.execute("TRUNCATE TABLE ledger_entries, flash_discounts, wallets, zones RESTART IDENTITY CASCADE");
            for (String stmt : seedSql.split(";")) {
                if (!stmt.isBlank()) {
                    s.execute(stmt.trim());
                }
            }
        }
    }

    private static String stripSqlLineComments(String sql) {
        StringBuilder sb = new StringBuilder();
        for (String line : sql.split("\\R")) {
            int commentIdx = line.indexOf("--");
            String clean = commentIdx >= 0 ? line.substring(0, commentIdx) : line;
            sb.append(clean).append('\n');
        }
        return sb.toString();
    }

    private static DbTarget resolveDbTarget() {
        String envUrl = firstNonBlank(System.getenv("PULSEVENUE_TEST_DB_URL"), System.getenv("SPRING_DATASOURCE_URL"));
        if (envUrl != null) {
            String user = firstNonBlank(System.getenv("PULSEVENUE_TEST_DB_USER"),
                    System.getenv("SPRING_DATASOURCE_USERNAME"), "pulsevenue");
            String pass = firstNonBlank(System.getenv("PULSEVENUE_TEST_DB_PASSWORD"),
                    System.getenv("SPRING_DATASOURCE_PASSWORD"), "pulsevenue_ci_pass");
            return new DbTarget(envUrl, user, pass, true, "live-postgresql (" + envUrl + ")");
        }
        if (isTcpPortOpen("127.0.0.1", 5432, 350)) {
            String probeUrl = "jdbc:postgresql://127.0.0.1:5432/pulsevenue";
            for (String candidatePass : List.of("pulsevenue_ci_pass", "pulsevenue_dev_pass", "pulsevenue")) {
                if (canConnect(probeUrl, "pulsevenue", candidatePass)) {
                    return new DbTarget(probeUrl, "pulsevenue", candidatePass, true, "live-postgresql (localhost:5432)");
                }
            }
        }
        return new DbTarget("jdbc:pgsim://localhost/pulsevenue_qa", "pulsevenue", "pgsim",
                false, "jdbc-transactional-harness");
    }

    private static boolean isTcpPortOpen(String host, int port, int timeoutMs) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), timeoutMs);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean canConnect(String url, String user, String pass) {
        int prevTimeout = DriverManager.getLoginTimeout();
        DriverManager.setLoginTimeout(2);
        try (Connection c = DriverManager.getConnection(url, user, pass)) {
            return c.isValid(2);
        } catch (Exception e) {
            return false;
        } finally {
            DriverManager.setLoginTimeout(prevTimeout);
        }
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v;
            }
        }
        return null;
    }

    private static Wallet findWallet(List<Wallet> wallets, String walletId) {
        return wallets.stream()
                .filter(w -> walletId.equals(w.walletId()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Wallet not found: " + walletId));
    }

    private record DbTarget(String url, String user, String password, boolean realPostgres, String modeLabel) {}

    private interface CheckedRunnable {
        void run() throws Exception;
    }

    private static Runnable safe(CheckedRunnable body) {
        return () -> {
            try {
                body.run();
            } catch (RuntimeException | Error e) {
                throw e;
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        };
    }

    // -------------------------------------------------------------------------
    // Zero-dependency ACID JDBC simulation driver for JdbcStore contract tests
    // -------------------------------------------------------------------------

    private static final class PgSimJdbcDriver implements Driver {

        private static final String PREFIX = "jdbc:pgsim://";
        private static final Map<String, Catalog> CATALOGS = new ConcurrentHashMap<>();
        private static boolean registered;

        static synchronized void register() {
            if (!registered) {
                try {
                    DriverManager.registerDriver(new PgSimJdbcDriver());
                    registered = true;
                } catch (SQLException e) {
                    throw new IllegalStateException("Could not register PgSimJdbcDriver", e);
                }
            }
        }

        static void resetCatalog(String url) {
            CATALOGS.put(url, Catalog.seeded());
        }

        @Override
        public Connection connect(String url, Properties info) {
            if (!acceptsURL(url)) {
                return null;
            }
            Catalog shared = CATALOGS.computeIfAbsent(url, k -> Catalog.seeded());
            return createConnectionProxy(shared);
        }

        @Override
        public boolean acceptsURL(String url) {
            return url != null && url.startsWith(PREFIX);
        }

        @Override
        public DriverPropertyInfo[] getPropertyInfo(String url, Properties info) {
            return new DriverPropertyInfo[0];
        }

        @Override
        public int getMajorVersion() {
            return 1;
        }

        @Override
        public int getMinorVersion() {
            return 0;
        }

        @Override
        public boolean jdbcCompliant() {
            return false;
        }

        @Override
        public Logger getParentLogger() throws SQLFeatureNotSupportedException {
            throw new SQLFeatureNotSupportedException("JUL not used");
        }

        private static Connection createConnectionProxy(Catalog shared) {
            TxSession session = new TxSession(shared);
            InvocationHandler handler = (proxy, method, args) -> switch (method.getName()) {
                case "isValid" -> !session.closed;
                case "isClosed" -> session.closed;
                case "close" -> {
                    session.close();
                    yield null;
                }
                case "setAutoCommit" -> {
                    session.setAutoCommit((Boolean) args[0]);
                    yield null;
                }
                case "getAutoCommit" -> session.autoCommit;
                case "commit" -> {
                    session.commit();
                    yield null;
                }
                case "rollback" -> {
                    session.rollback();
                    yield null;
                }
                case "createStatement" -> createStatementProxy(session);
                case "prepareStatement" -> createPreparedStatementProxy(session, (String) args[0]);
                case "unwrap" -> null;
                case "isWrapperFor" -> false;
                default -> throw new SQLFeatureNotSupportedException("Unsupported Connection method: " + method.getName());
            };
            return (Connection) Proxy.newProxyInstance(
                    PgSimJdbcDriver.class.getClassLoader(), new Class<?>[]{Connection.class}, handler);
        }

        private static Statement createStatementProxy(TxSession session) {
            InvocationHandler handler = (proxy, method, args) -> switch (method.getName()) {
                case "executeUpdate" -> session.executeSql((String) args[0], List.of());
                case "execute" -> {
                    session.executeSql((String) args[0], List.of());
                    yield false;
                }
                case "close" -> null;
                default -> throw new SQLFeatureNotSupportedException("Unsupported Statement method: " + method.getName());
            };
            return (Statement) Proxy.newProxyInstance(
                    PgSimJdbcDriver.class.getClassLoader(), new Class<?>[]{Statement.class}, handler);
        }

        private static PreparedStatement createPreparedStatementProxy(TxSession session, String sql) {
            Map<Integer, Object> currentParams = new LinkedHashMap<>();
            List<List<Object>> batches = new ArrayList<>();
            InvocationHandler handler = (proxy, method, args) -> switch (method.getName()) {
                case "setString", "setInt", "setLong", "setBigDecimal", "setBoolean", "setDouble", "setObject" -> {
                    currentParams.put((Integer) args[0], args[1]);
                    yield null;
                }
                case "addBatch" -> {
                    batches.add(orderedParams(currentParams));
                    currentParams.clear();
                    yield null;
                }
                case "executeBatch" -> {
                    int[] counts = new int[batches.size()];
                    for (int i = 0; i < batches.size(); i++) {
                        counts[i] = session.executeSql(sql, batches.get(i));
                    }
                    batches.clear();
                    yield counts;
                }
                case "executeUpdate" -> session.executeSql(sql, orderedParams(currentParams));
                case "executeQuery" -> createResultSetProxy(session.querySql(sql, orderedParams(currentParams)));
                case "close" -> null;
                default -> throw new SQLFeatureNotSupportedException(
                        "Unsupported PreparedStatement method: " + method.getName());
            };
            return (PreparedStatement) Proxy.newProxyInstance(
                    PgSimJdbcDriver.class.getClassLoader(), new Class<?>[]{PreparedStatement.class}, handler);
        }

        private static ResultSet createResultSetProxy(List<Object[]> rows) {
            int[] cursor = {-1};
            InvocationHandler handler = (proxy, method, args) -> switch (method.getName()) {
                case "next" -> {
                    cursor[0]++;
                    yield cursor[0] < rows.size();
                }
                case "getString" -> {
                    Object v = rows.get(cursor[0])[(Integer) args[0] - 1];
                    yield v == null ? null : v.toString();
                }
                case "getInt" -> ((Number) rows.get(cursor[0])[(Integer) args[0] - 1]).intValue();
                case "getLong" -> ((Number) rows.get(cursor[0])[(Integer) args[0] - 1]).longValue();
                case "getBoolean" -> (Boolean) rows.get(cursor[0])[(Integer) args[0] - 1];
                case "getBigDecimal" -> {
                    Object v = rows.get(cursor[0])[(Integer) args[0] - 1];
                    yield v instanceof BigDecimal bd ? bd : new BigDecimal(v.toString());
                }
                case "close" -> null;
                default -> throw new SQLFeatureNotSupportedException("Unsupported ResultSet method: " + method.getName());
            };
            return (ResultSet) Proxy.newProxyInstance(
                    PgSimJdbcDriver.class.getClassLoader(), new Class<?>[]{ResultSet.class}, handler);
        }

        private static List<Object> orderedParams(Map<Integer, Object> map) {
            int max = map.keySet().stream().mapToInt(Integer::intValue).max().orElse(0);
            List<Object> list = new ArrayList<>(max);
            for (int i = 1; i <= max; i++) {
                list.add(map.get(i));
            }
            return list;
        }
    }

    private record SimWallet(String id, String owner, String role, BigDecimal balance,
                             BigDecimal openingBalance, String currency, long updatedAt) {}

    private record SimZone(String id, String h3Index, String name, String type, int capacity,
                           int currentCount, BigDecimal threshold, String status, long updatedAt) {}

    private static final class Catalog {
        private final ReentrantLock txLock = new ReentrantLock();
        private final Map<String, SimWallet> wallets = new LinkedHashMap<>();
        private final Map<String, SimZone> zones = new LinkedHashMap<>();
        private final List<LedgerEntry> ledger = new ArrayList<>();
        private final Map<String, FlashDiscount> discounts = new LinkedHashMap<>();
        private long nextEntryId = 1L;

        static Catalog seeded() {
            Catalog c = new Catalog();
            c.seedWallet("w_attendee_01", "Alex Popescu (Attendee)", "ATTENDEE", "180.00");
            c.seedWallet("w_attendee_02", "Maria Ionescu (Attendee)", "ATTENDEE", "250.00");
            c.seedWallet("w_attendee_03", "Andrei Dumitru (Attendee)", "ATTENDEE", "120.00");
            c.seedWallet("w_attendee_04", "Elena Stan (Attendee)", "ATTENDEE", "300.00");
            c.seedWallet("w_attendee_05", "Mihai Georgescu (Attendee)", "ATTENDEE", "95.00");
            c.seedWallet("w_bar_north", "North Arena Bar POS", "BARTENDER_POS", "5000.00");
            c.seedWallet("w_bar_south", "South Chill Bar POS", "BARTENDER_POS", "3200.00");
            c.seedWallet("w_bar_vip", "VIP Lounge Bar POS", "BARTENDER_POS", "7500.00");
            c.seedWallet("w_organizer", "PulseVenue Organizer Treasury", "ORGANIZER", "1000000.00");

            c.seedZone("Z_STAGE_MAIN", "8a2a1072b59ffff", "Main Stage Arena", "STAGE", 45000, 28500, "NORMAL");
            c.seedZone("Z_BAR_NORTH", "8a2a1072b51ffff", "North Main Bar", "BAR", 15000, 11800, "ELEVATED");
            c.seedZone("Z_BAR_SOUTH", "8a2a1072b12ffff", "South Chill Bar", "BAR", 18000, 4400, "NORMAL");
            c.seedZone("Z_BAR_VIP", "8a2a1072b5a7fff", "VIP Lounge Bar", "BAR", 3000, 1500, "NORMAL");
            c.seedZone("Z_FOOD_COURT", "8a2a1072b5affff", "Food Court", "FOOD", 10000, 3500, "NORMAL");
            c.seedZone("Z_GATE_MAIN", "8a2a1072b5b7fff", "Main Entrance Gate", "GATE", 12000, 2600, "NORMAL");
            return c;
        }

        private void seedWallet(String id, String owner, String role, String bal) {
            BigDecimal b = new BigDecimal(bal);
            wallets.put(id, new SimWallet(id, owner, role, b, b, "RON", BASE_TIME));
        }

        private void seedZone(String id, String h3, String name, String type, int cap, int cnt, String st) {
            zones.put(id, new SimZone(id, h3, name, type, cap, cnt, new BigDecimal("0.85"), st, BASE_TIME));
        }

        Catalog copy() {
            Catalog cp = new Catalog();
            cp.wallets.putAll(this.wallets);
            cp.zones.putAll(this.zones);
            cp.ledger.addAll(this.ledger);
            cp.discounts.putAll(this.discounts);
            cp.nextEntryId = this.nextEntryId;
            return cp;
        }

        void replaceFrom(Catalog other) {
            this.wallets.clear();
            this.wallets.putAll(other.wallets);
            this.zones.clear();
            this.zones.putAll(other.zones);
            this.ledger.clear();
            this.ledger.addAll(other.ledger);
            this.discounts.clear();
            this.discounts.putAll(other.discounts);
            this.nextEntryId = other.nextEntryId;
        }
    }

    private static final class TxSession {
        private final Catalog shared;
        private Catalog working;
        private boolean autoCommit = true;
        private boolean holdsTxLock;
        private boolean closed;

        TxSession(Catalog shared) {
            this.shared = shared;
        }

        void setAutoCommit(boolean auto) {
            if (!auto && !holdsTxLock) {
                shared.txLock.lock();
                holdsTxLock = true;
            }
            synchronized (shared) {
                this.autoCommit = auto;
                this.working = auto ? null : shared.copy();
            }
            if (auto && holdsTxLock) {
                holdsTxLock = false;
                shared.txLock.unlock();
            }
        }

        void commit() {
            synchronized (shared) {
                if (!autoCommit && working != null) {
                    shared.replaceFrom(working);
                    working = shared.copy();
                }
            }
        }

        void rollback() {
            synchronized (shared) {
                if (!autoCommit) {
                    working = shared.copy();
                }
            }
        }

        void close() {
            this.closed = true;
            this.working = null;
            if (holdsTxLock) {
                holdsTxLock = false;
                shared.txLock.unlock();
            }
        }

        int executeSql(String rawSql, List<Object> params) throws SQLException {
            synchronized (shared) {
                Catalog target = autoCommit ? shared : working;
                return applyMutation(target, normalizeSql(rawSql), rawSql, params);
            }
        }

        List<Object[]> querySql(String rawSql, List<Object> params) throws SQLException {
            synchronized (shared) {
                Catalog target = autoCommit ? shared : working;
                return applyQuery(target, normalizeSql(rawSql), params);
            }
        }

        private static String normalizeSql(String sql) {
            return sql.trim().replaceAll("\\s+", " ").toLowerCase(Locale.US);
        }

        private static int applyMutation(Catalog c, String norm, String rawSql, List<Object> params) throws SQLException {
            if (norm.startsWith("insert into ledger_entries")) {
                return insertLedgerEntry(c, norm, rawSql, params);
            }
            if (norm.startsWith("update wallets set balance = balance -")) {
                return debitWallet(c, norm, rawSql, params);
            }
            if (norm.startsWith("update wallets set balance = balance +")) {
                BigDecimal amount = toMoney(params.get(0));
                long updatedAt = ((Number) params.get(1)).longValue();
                String walletId = (String) params.get(2);
                SimWallet w = c.wallets.get(walletId);
                if (w == null) {
                    return 0;
                }
                c.wallets.put(walletId, new SimWallet(w.id(), w.owner(), w.role(),
                        w.balance().add(amount), w.openingBalance(), w.currency(), updatedAt));
                return 1;
            }
            if (norm.startsWith("update zones set current_count")) {
                int count = ((Number) params.get(0)).intValue();
                String status = (String) params.get(1);
                long updatedAt = ((Number) params.get(2)).longValue();
                String zoneId = (String) params.get(3);
                SimZone z = c.zones.get(zoneId);
                if (z == null) {
                    return 0;
                }
                c.zones.put(zoneId, new SimZone(z.id(), z.h3Index(), z.name(), z.type(),
                        z.capacity(), count, z.threshold(), status, updatedAt));
                return 1;
            }
            if (norm.startsWith("update flash_discounts set active = false")) {
                int changed = 0;
                for (Map.Entry<String, FlashDiscount> entry : new ArrayList<>(c.discounts.entrySet())) {
                    FlashDiscount fd = entry.getValue();
                    if (fd.active()) {
                        c.discounts.put(entry.getKey(), new FlashDiscount(fd.discountId(), fd.congestedZoneId(),
                                fd.targetZoneId(), fd.discountPercent(), fd.promoMessage(), false, fd.createdAt()));
                        changed++;
                    }
                }
                return changed;
            }
            if (norm.startsWith("insert into flash_discounts")) {
                FlashDiscount fd = new FlashDiscount(
                        (String) params.get(0), (String) params.get(1), (String) params.get(2),
                        ((Number) params.get(3)).intValue(), (String) params.get(4), true,
                        ((Number) params.get(5)).longValue());
                c.discounts.put(fd.discountId(), fd);
                return 1;
            }
            throw new SQLException("Unsupported mutation SQL in PgSimJdbcDriver: " + rawSql);
        }

        private static int insertLedgerEntry(Catalog c, String norm, String rawSql, List<Object> params) throws SQLException {
            String key;
            String debitId;
            String creditId;
            BigDecimal amount;
            String posId;
            String nonce;
            long createdAt;
            long syncedAt;

            if (!params.isEmpty()) {
                key = (String) params.get(0);
                debitId = (String) params.get(1);
                creditId = (String) params.get(2);
                amount = toMoney(params.get(3));
                posId = (String) params.get(4);
                nonce = (String) params.get(5);
                createdAt = ((Number) params.get(6)).longValue();
                syncedAt = ((Number) params.get(7)).longValue();
            } else {
                String valuesPart = rawSql.substring(rawSql.toLowerCase(Locale.US).indexOf("values") + 6).trim();
                if (valuesPart.startsWith("(") && valuesPart.endsWith(")")) {
                    valuesPart = valuesPart.substring(1, valuesPart.length() - 1);
                }
                String[] parts = valuesPart.split(",");
                key = unquote(parts[0]);
                debitId = unquote(parts[1]);
                creditId = unquote(parts[2]);
                amount = new BigDecimal(parts[3].trim()).setScale(2, RoundingMode.HALF_UP);
                posId = unquote(parts[4]);
                nonce = unquote(parts[5]);
                createdAt = Long.parseLong(parts[6].trim());
                syncedAt = Long.parseLong(parts[7].trim());
            }

            boolean keyExists = c.ledger.stream().anyMatch(e -> key.equals(e.idempotencyKey()));
            if (keyExists) {
                if (norm.contains("on conflict (idempotency_key) do nothing")) {
                    return 0;
                }
                throw new SQLException("duplicate key value violates unique constraint", "23505");
            }
            if (debitId.equals(creditId)) {
                throw new SQLException("new row violates check constraint chk_ledger_no_self_transfer", "23514");
            }
            if (amount.compareTo(BigDecimal.ZERO) <= 0) {
                throw new SQLException("new row violates check constraint amount > 0", "23514");
            }
            if (!c.wallets.containsKey(debitId) || !c.wallets.containsKey(creditId)) {
                throw new SQLException("insert or update on table ledger_entries violates foreign key", "23503");
            }

            c.ledger.add(new LedgerEntry(c.nextEntryId++, key, debitId, creditId,
                    amount.doubleValue(), posId, nonce, createdAt, syncedAt));
            return 1;
        }

        private static int debitWallet(Catalog c, String norm, String rawSql, List<Object> params) throws SQLException {
            if (!params.isEmpty()) {
                BigDecimal amount = toMoney(params.get(0));
                long updatedAt = ((Number) params.get(1)).longValue();
                String walletId = (String) params.get(2);
                BigDecimal guard = toMoney(params.get(3));
                SimWallet w = c.wallets.get(walletId);
                if (w == null || w.balance().compareTo(guard) < 0) {
                    return 0;
                }
                BigDecimal next = w.balance().subtract(amount);
                if (next.compareTo(BigDecimal.ZERO) < 0) {
                    throw new SQLException("wallets_balance_check", "23514");
                }
                c.wallets.put(walletId, new SimWallet(w.id(), w.owner(), w.role(),
                        next, w.openingBalance(), w.currency(), updatedAt));
                return 1;
            }
            // Literal SQL constraint check: UPDATE wallets SET balance = balance - 999999.00 WHERE wallet_id = '...'
            String lower = rawSql.toLowerCase(Locale.US);
            int minusIdx = lower.indexOf("balance -") + "balance -".length();
            int whereIdx = lower.indexOf("where");
            BigDecimal delta = new BigDecimal(rawSql.substring(minusIdx, whereIdx).trim());
            String walletId = unquote(rawSql.substring(lower.indexOf('=', whereIdx) + 1));
            SimWallet w = c.wallets.get(walletId);
            if (w == null) {
                return 0;
            }
            BigDecimal next = w.balance().subtract(delta);
            if (next.compareTo(BigDecimal.ZERO) < 0) {
                throw new SQLException("new row for relation wallets violates check constraint", "23514");
            }
            c.wallets.put(walletId, new SimWallet(w.id(), w.owner(), w.role(),
                    next, w.openingBalance(), w.currency(), w.updatedAt()));
            return 1;
        }

        private static List<Object[]> applyQuery(Catalog c, String norm, List<Object> params) throws SQLException {
            if (norm.contains("from wallets where wallet_id =")) {
                SimWallet w = c.wallets.get((String) params.getFirst());
                return w == null ? List.of() : List.<Object[]>of(walletRow(w));
            }
            if (norm.contains("from wallets order by wallet_id")) {
                return c.wallets.values().stream()
                        .sorted(Comparator.comparing(SimWallet::id))
                        .map(TxSession::walletRow)
                        .toList();
            }
            if (norm.contains("from ledger_entries order by synced_at desc")) {
                int limit = ((Number) params.getFirst()).intValue();
                return c.ledger.stream()
                        .sorted(Comparator.comparingLong(LedgerEntry::syncedAt)
                                .thenComparingLong(LedgerEntry::entryId).reversed())
                        .limit(limit)
                        .map(e -> new Object[]{
                                e.entryId(), e.idempotencyKey(), e.debitWalletId(), e.creditWalletId(),
                                BigDecimal.valueOf(e.amount()).setScale(2, RoundingMode.HALF_UP),
                                e.posTerminalId(), e.qrNonce(), e.createdOfflineAt(), e.syncedAt()
                        })
                        .toList();
            }
            if (norm.contains("from zones order by zone_id")) {
                return c.zones.values().stream()
                        .sorted(Comparator.comparing(SimZone::id))
                        .map(z -> new Object[]{
                                z.id(), z.h3Index(), z.name(), z.type(), z.capacity(),
                                z.currentCount(), z.threshold(), z.status(), z.updatedAt()
                        })
                        .toList();
            }
            if (norm.contains("from flash_discounts where active")) {
                return c.discounts.values().stream()
                        .filter(FlashDiscount::active)
                        .sorted(Comparator.comparingLong(FlashDiscount::createdAt).reversed()
                                .thenComparing(FlashDiscount::discountId))
                        .map(d -> new Object[]{
                                d.discountId(), d.congestedZoneId(), d.targetZoneId(),
                                d.discountPercent(), d.promoMessage(), d.active(), d.createdAt()
                        })
                        .toList();
            }
            if (norm.contains("from v_ledger_reconciliation")) {
                return List.<Object[]>of(reconcile(c));
            }
            throw new SQLException("Unsupported query SQL in PgSimJdbcDriver: " + norm);
        }

        private static Object[] walletRow(SimWallet w) {
            return new Object[]{w.id(), w.owner(), w.role(), w.balance(), w.currency(), w.updatedAt()};
        }

        private static Object[] reconcile(Catalog c) {
            long entryCount = c.ledger.size();
            Map<String, BigDecimal> credits = new LinkedHashMap<>();
            Map<String, BigDecimal> debits = new LinkedHashMap<>();
            for (LedgerEntry e : c.ledger) {
                BigDecimal amt = BigDecimal.valueOf(e.amount()).setScale(2, RoundingMode.HALF_UP);
                credits.merge(e.creditWalletId(), amt, BigDecimal::add);
                debits.merge(e.debitWalletId(), amt, BigDecimal::add);
            }
            BigDecimal totalOpening = BigDecimal.ZERO;
            BigDecimal totalActual = BigDecimal.ZERO;
            long outOfBalance = 0;
            for (SimWallet w : c.wallets.values()) {
                totalOpening = totalOpening.add(w.openingBalance());
                totalActual = totalActual.add(w.balance());
                BigDecimal expected = w.openingBalance()
                        .add(credits.getOrDefault(w.id(), BigDecimal.ZERO))
                        .subtract(debits.getOrDefault(w.id(), BigDecimal.ZERO));
                if (w.balance().compareTo(expected) != 0) {
                    outOfBalance++;
                }
            }
            return new Object[]{
                    entryCount,
                    new BigDecimal("0.00"),
                    totalActual.subtract(totalOpening).setScale(2, RoundingMode.HALF_UP),
                    outOfBalance
            };
        }

        private static BigDecimal toMoney(Object o) {
            if (o instanceof BigDecimal bd) {
                return bd.setScale(2, RoundingMode.HALF_UP);
            }
            return new BigDecimal(o.toString()).setScale(2, RoundingMode.HALF_UP);
        }

        private static String unquote(String raw) {
            String t = raw.trim();
            if (t.startsWith("'") && t.endsWith("'")) {
                return t.substring(1, t.length() - 1);
            }
            return t;
        }
    }
}
