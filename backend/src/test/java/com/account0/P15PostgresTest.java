package com.account0;

import com.account0.common.Sql;
import com.account0.common.Timestamps;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.*;

/** P15: the app runs on PostgreSQL; the translated migration set and the swept SQLite-isms behave as before. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestSupport.FakeLlmConfig.class)
class P15PostgresTest {
    @DynamicPropertySource static void props(DynamicPropertyRegistry r) { TestSupport.freshDb(r); }
    @Autowired TestRestTemplate rest;
    @Autowired JdbcTemplate jdbc;

    @Test void healthReportsPostgresAndAllMigrationsV1toV17() {
        Map<?, ?> h = rest.getForObject("/health", Map.class);
        assertThat(h.get("status")).isEqualTo("ok");
        assertThat(h.get("version")).isEqualTo("dev");
        assertThat(h.get("db")).isEqualTo("postgres");
        assertThat(h.get("schemaVersion")).isEqualTo("17");
        List<String> versions = jdbc.queryForList("SELECT version FROM flyway_schema_history WHERE success AND version IS NOT NULL ORDER BY installed_rank", String.class);
        assertThat(versions).containsExactlyElementsOf(IntStream.rangeClosed(1, 17).mapToObj(String::valueOf).toList());
    }

    @Test void columnDefaultsKeepTheTextTimestampFormatAndIdsAreIdentities() {
        jdbc.update("INSERT INTO audit_log(tenant_id, actor, entity, entity_id, action) VALUES (1,'test','x','1','probe')");
        String at = jdbc.queryForObject("SELECT at FROM audit_log WHERE actor='test' ORDER BY id DESC LIMIT 1", String.class);
        assertThat(at).matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}Z");
        assertThat(Timestamps.now()).matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}Z");
        // tenant 1 is seeded with an explicit id: the identity sequence must continue after it
        Long id = jdbc.queryForObject("INSERT INTO tenant(name) VALUES ('second') RETURNING id", Long.class);
        assertThat(id).isGreaterThan(1L);
        jdbc.update("DELETE FROM tenant WHERE id=?", id);
    }

    @Test void datePlusDaysMatchesSqliteDateModifier() {
        assertThat(jdbc.queryForObject("SELECT " + Sql.datePlusDays("'2026-10-15'", 61), String.class)).isEqualTo("2026-12-15");
        assertThat(jdbc.queryForObject("SELECT " + Sql.datePlusDays("'2026-12-31'", 1), String.class)).isEqualTo("2027-01-01");
        // edge/error: NULL and malformed dates give NULL (SQLite date() did), never an exception
        assertThat(jdbc.queryForObject("SELECT " + Sql.datePlusDays("CAST(NULL AS TEXT)", 61), String.class)).isNull();
        assertThat(jdbc.queryForObject("SELECT " + Sql.datePlusDays("'15/10/2026'", 61), String.class)).isNull();
    }

    @Test void stringParametersAreCoercedLikeSqliteAffinity() {
        // a numeric string into an INTEGER column and a numeric string compared with a BIGINT column
        jdbc.update("UPDATE company_profile SET fy_start_month=? WHERE tenant_id=?", "4", "1");
        assertThat(jdbc.queryForObject("SELECT fy_start_month FROM company_profile WHERE tenant_id=?", Integer.class, "1")).isEqualTo(4);
    }

    @Test void insertOrIgnoreBecameOnConflictDoNothing() {
        String sql = "INSERT INTO external_seen(tenant_id, source, external_id, filename) VALUES (1,'GMAIL','m1:a1','x.pdf') ON CONFLICT (tenant_id, source, external_id) DO NOTHING";
        assertThat(jdbc.update(sql)).isEqualTo(1);
        assertThat(jdbc.update(sql)).isEqualTo(0);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM external_seen WHERE external_id='m1:a1'", Integer.class)).isEqualTo(1);
    }
}
