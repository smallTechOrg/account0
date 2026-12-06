package com.account0;

import com.account0.llm.LlmRequest;
import com.account0.llm.LlmResponse;
import com.account0.llm.LlmTransport;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.DynamicPropertyRegistry;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

public final class TestSupport {
    private TestSupport() {}

    public static java.util.Map<String, Object> map(Object... kv) {
        java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    /**
     * Fresh, isolated database state per Spring context: a new schema {@code t_<random>} in the local Postgres test
     * database (default {@code account0_test} on 127.0.0.1:5432 as the OS user; override with ACCOUNT0_TEST_DB_NAME and
     * ACCOUNT0_DB_HOST/PORT/USER/PASSWORD). The database is created when missing; Flyway migrates the new schema from
     * V1; the schema is dropped when the test JVM exits.
     */
    public static void freshDb(DynamicPropertyRegistry r) {
        try {
            Path dir = Files.createTempDirectory("account0-test");
            String schema = TestDb.newSchema();
            r.add("account0.data-dir", dir::toString);
            r.add("account0.inbox-dir", () -> dir.resolve("inbox").toString());
            r.add("spring.datasource.url", () -> TestDb.url(TestDb.NAME) + "&currentSchema=" + schema);
            r.add("spring.datasource.username", () -> TestDb.USER);
            r.add("spring.datasource.password", () -> TestDb.PASSWORD);
            // many cached contexts may be alive at once: keep each pool small and let idle ones drop to zero
            r.add("spring.datasource.hikari.maximum-pool-size", () -> "5");
            r.add("spring.datasource.hikari.minimum-idle", () -> "0");
            r.add("spring.datasource.hikari.idle-timeout", () -> "10000");
            r.add("spring.flyway.schemas", () -> schema);
            r.add("account0.llm.api-key", () -> "test-key");
            // Independent of the shell environment (.env sourced by the gate scripts): local single-tenant mode, /mcp off,
            // Collect month off, Google off. Tests that need these register their own values AFTER freshDb (later add wins).
            r.add("account0.public-url", () -> "http://127.0.0.1:3710");
            r.add("account0.zer0.issuer", () -> "");
            r.add("account0.zer0.client-id", () -> "account0");
            r.add("account0.zer0.client-secret", () -> "");
            r.add("account0.zer0.tenant", () -> "");
            r.add("account0.zer0.default-tenant", () -> "smalltech");
            r.add("account0.mcp.token", () -> "");
            r.add("account0.inbox0.mcp-url", () -> "");
            r.add("account0.inbox0.mcp-token", () -> "");
            r.add("account0.google.client-id", () -> "");
            r.add("account0.google.client-secret", () -> "");
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    /** Local Postgres test database: created on first use, one schema per Spring context, schemas dropped at JVM exit. */
    public static final class TestDb {
        static final String HOST = env("ACCOUNT0_DB_HOST", "127.0.0.1");
        static final String PORT = env("ACCOUNT0_DB_PORT", "5432");
        static final String NAME = env("ACCOUNT0_TEST_DB_NAME", "account0_test");
        static final String USER = env("ACCOUNT0_DB_USER", env("USER", "postgres"));
        static final String PASSWORD = env("ACCOUNT0_DB_PASSWORD", "");
        private static final List<String> SCHEMAS = new ArrayList<>();
        private static boolean ready;

        private static String env(String k, String def) { String v = System.getenv(k); return v == null || v.isBlank() ? def : v; }
        static String url(String db) { return "jdbc:postgresql://" + HOST + ":" + PORT + "/" + db + "?sslmode=disable"; }

        static synchronized String newSchema() throws java.sql.SQLException {
            if (!ready) {
                try (var c = java.sql.DriverManager.getConnection(url("postgres"), USER, PASSWORD);
                     var rs = c.createStatement().executeQuery("SELECT 1 FROM pg_database WHERE datname = '" + NAME + "'")) {
                    if (!rs.next()) {
                        try { c.createStatement().execute("CREATE DATABASE " + NAME); }
                        catch (java.sql.SQLException e) { if (!"42P04".equals(e.getSQLState())) throw e; }   // created concurrently
                    }
                }
                Runtime.getRuntime().addShutdownHook(new Thread(TestDb::dropAll));
                ready = true;
            }
            String schema = "t_" + java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 16);
            try (var c = java.sql.DriverManager.getConnection(url(NAME), USER, PASSWORD)) {
                c.createStatement().execute("CREATE SCHEMA " + schema);
            }
            SCHEMAS.add(schema);
            return schema;
        }

        private static synchronized void dropAll() {
            try (var c = java.sql.DriverManager.getConnection(url(NAME), USER, PASSWORD)) {
                c.createStatement().execute("SET lock_timeout = '5s'");
                for (String s : SCHEMAS) {
                    try { c.createStatement().execute("DROP SCHEMA IF EXISTS " + s + " CASCADE"); } catch (java.sql.SQLException ignored) { }
                }
            } catch (java.sql.SQLException ignored) { }
        }
    }

    /** Fake wire: tests set {@link #responder}; every request is captured. */
    public static class FakeTransport implements LlmTransport {
        public final List<LlmRequest> requests = new ArrayList<>();
        public Function<LlmRequest, LlmResponse> responder = r -> new LlmResponse("OK", 10, 2, "end_turn");
        @Override public synchronized LlmResponse send(LlmRequest req) { requests.add(req); return responder.apply(req); }
    }

    @TestConfiguration
    public static class FakeLlmConfig {
        @Bean @Primary public FakeTransport fakeTransport() { return new FakeTransport(); }
    }
}
