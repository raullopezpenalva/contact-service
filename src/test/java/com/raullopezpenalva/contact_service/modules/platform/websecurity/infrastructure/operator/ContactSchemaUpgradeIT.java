package com.raullopezpenalva.contact_service.modules.platform.websecurity.infrastructure.operator;

import java.sql.*;
import java.util.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.junit.jupiter.api.Assertions.*;

@Testcontainers
@Tag("postgres")
class ContactSchemaUpgradeIT {
    @Container static final PostgreSQLContainer<?> pg = new PostgreSQLContainer<>("postgres:15-alpine");
    private static final String ROLE = "contact_migrator";
    private static final String PASSWORD = "synthetic-migration-only";
    private DriverManagerDataSource source;
    private JdbcTemplate db;

    @BeforeAll static void role() throws SQLException {
        try (var c = DriverManager.getConnection(pg.getJdbcUrl(),pg.getUsername(),pg.getPassword());
             var s = c.createStatement()) {
            s.execute("CREATE ROLE contact_migrator LOGIN PASSWORD '" + PASSWORD + "'");
            s.execute("CREATE ROLE contact_app LOGIN PASSWORD '" + PASSWORD + "'");
        }
    }

    @BeforeEach void separateDatabase() throws SQLException {
        String name = "migration_" + UUID.randomUUID().toString().replace("-", "");
        try (var c = DriverManager.getConnection(pg.getJdbcUrl(),pg.getUsername(),pg.getPassword());
             var s = c.createStatement()) {
            s.execute("CREATE DATABASE " + name);
            s.execute("REVOKE ALL ON DATABASE " + name + " FROM PUBLIC");
            s.execute("GRANT CONNECT ON DATABASE " + name + " TO contact_migrator, contact_app");
        }
        String url = "jdbc:postgresql://" + pg.getHost() + ":" + pg.getMappedPort(5432) + "/" + name;
        try (var c = DriverManager.getConnection(url,pg.getUsername(),pg.getPassword()); var s = c.createStatement()) {
            s.execute("REVOKE ALL ON SCHEMA public FROM PUBLIC");
            s.execute("ALTER SCHEMA public OWNER TO contact_migrator");
            s.execute("GRANT USAGE ON SCHEMA public TO contact_app");
        }
        source = new DriverManagerDataSource(url, ROLE, PASSWORD);
        db = new JdbcTemplate(source);
        assertFalse(db.queryForObject("SELECT has_database_privilege(current_database(),'CREATE,TEMP')",Boolean.class));
    }
    private static final String[] COMMAND = {"--admin-operator","migrate-only","--target","4","--confirm-offline"};

    private void run(int expected, String result, String... args) throws Exception {
        var command = new ArrayList<>(List.of(System.getProperty("java.home") + "/bin/java",
            "-jar", "target/contact-service-0.0.1-SNAPSHOT.jar"));
        command.addAll(List.of(args));
        var process = new ProcessBuilder(command).redirectErrorStream(true);
        var env = process.environment();
        env.clear();
        env.put("SPRING_DATASOURCE_URL",source.getUrl());
        env.put("SPRING_DATASOURCE_USERNAME",ROLE);
        env.put("SPRING_DATASOURCE_PASSWORD",PASSWORD);
        var child = process.start();
        try {
            assertTrue(child.waitFor(25, java.util.concurrent.TimeUnit.SECONDS), "Operator did not exit");
            String output = new String(child.getInputStream().readAllBytes(),java.nio.charset.StandardCharsets.UTF_8);
            assertFalse(output.contains(PASSWORD) || output.contains(source.getUrl()) || output.contains("Tomcat")
                || output.contains("Spring Boot") || output.contains("accountId="));
            assertEquals(expected, child.exitValue());
            assertTrue(output.contains(result));
        } finally {
            child.destroyForcibly();
        }
    }

    private void migrateTo(String version) {
        Flyway.configure().dataSource(source).target(version).load().migrate();
    }

    @Test void jarUpgradesOnlyTheContactSchemaAndRerunsWithoutChanges() throws Exception {
        migrateTo("3");
        db.execute("""
            INSERT INTO contact_messages(id, content, created_at, email, notification_attempts, status, subject, updated_at, admin_note)
            VALUES (gen_random_uuid(),'Synthetic contact','2026-01-02','test@example.test',0,'READ','Test','2026-01-03','Preserve')
            """);
        run(0, "migrated from V3 to V4", COMMAND);
        run(0, "already at V4", COMMAND);
        assertEquals(4, db.queryForObject("SELECT count(*) FROM flyway_schema_history WHERE success", Integer.class));
        assertEquals(1, db.queryForObject("""
            SELECT count(*) FROM contact_messages WHERE revision=0 AND status='READ' AND admin_note='Preserve'
                AND created_at='2026-01-02' AND updated_at='2026-01-03'
            """,Integer.class));
        for (String table : List.of("admin_accounts", "admin_sessions", "notification_deliveries"))
            assertEquals(0, db.queryForObject("SELECT count(*) FROM " + table,Integer.class));
    }

    @Test void existingAccountsSessionsAndContactRevisionsSurvive() throws Exception {
        migrateTo("3");
        db.execute("""
            INSERT INTO admin_accounts(id,login,password_hash,enabled,authentication_version,row_version,created_at,updated_at)
            VALUES (gen_random_uuid(),'fixture','$argon2id$synthetic',true,7,9,now(),now())
            """);
        db.execute("""
            INSERT INTO admin_sessions(id,account_id,authentication_version,created_at,expires_at,signing_key_id,token_id)
            SELECT gen_random_uuid(),id,7,now(),now()+interval '10 minutes','test',gen_random_uuid() FROM admin_accounts
            """);
        assertTrue(ContactSchemaUpgrade.migrate(source));
        db.execute("""
            INSERT INTO contact_messages(id,content,created_at,email,notification_attempts,status,subject,updated_at,revision)
            VALUES (gen_random_uuid(),'Synthetic contact',now(),'test@example.test',0,'NEW','Test',now(),8)
            """);
        assertFalse(ContactSchemaUpgrade.migrate(source));
        assertEquals(8L, db.queryForObject("SELECT revision FROM contact_messages",Long.class));
        assertEquals(1, db.queryForObject("""
            SELECT count(*) FROM admin_accounts a JOIN admin_sessions s ON a.id=s.account_id
             WHERE a.enabled AND a.authentication_version=7 AND a.row_version=9 AND s.revoked_at IS NULL
            """,Integer.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Verified legacy contact schema", "<< Flyway Baseline >>"})
    void acceptsOnlyRecognizedV1BaselineMarkers(String marker) throws Exception {
        legacy(marker);
        assertTrue(ContactSchemaUpgrade.migrate(source));
        assertFalse(ContactSchemaUpgrade.migrate(source));
    }

    private void legacy(String marker) throws SQLException {
        try (var c = source.getConnection()) {
            org.springframework.jdbc.datasource.init.ScriptUtils.executeSqlScript(c,
                new org.springframework.core.io.ClassPathResource("db/legacy-v1_3_0.sql"));
        }
        Flyway.configure().dataSource(source).baselineVersion("1").baselineDescription(marker).load().baseline();
        migrateTo("3");
    }

    @Test void refusesUnrecognizedBaselineEvenWhenFlywayValidationPasses() throws Exception {
        legacy("unknown");
        assertThrows(IllegalStateException.class, () -> ContactSchemaUpgrade.migrate(source));
        assertNoV4();
    }

    @Test void acceptsRestoredV3WithAnExistingBaseline() throws Exception {
        legacy("Verified legacy contact schema");
        String original = source.getUrl().substring(source.getUrl().lastIndexOf('/') + 1);
        assertEquals(0, pg.execInContainer("pg_dump","-U",pg.getUsername(),"-d",original,"-Fc","-f","/tmp/v3.dump").getExitCode());
        separateDatabase();
        String restored = source.getUrl().substring(source.getUrl().lastIndexOf('/') + 1);
        assertEquals(0, pg.execInContainer("pg_restore","-U",pg.getUsername(),"-d",restored,"--exit-on-error",
            "--no-owner","--no-acl","--role=" + ROLE,"/tmp/v3.dump").getExitCode());
        assertTrue(ContactSchemaUpgrade.migrate(source));
    }

    @Test void emptyDatabaseAndAmbiguousArgumentsNeverBootstrapFlyway() throws Exception {
        run(2,"refused",COMMAND);
        run(2,"refused","--admin-operator","migrate-only","--target","4");
        run(2,"Invalid operator invocation","migrate-only","--target","4","--confirm-offline");
        assertFalse(db.queryForObject("SELECT to_regclass('public.flyway_schema_history') IS NOT NULL",Boolean.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"1","2"})
    void refusesOlderVersionsWithoutRunningInterveningMigrations(String old) {
        migrateTo(old);
        assertThrows(IllegalStateException.class, () -> ContactSchemaUpgrade.migrate(source));
        assertEquals(Integer.valueOf(old),db.queryForObject("SELECT count(*) FROM flyway_schema_history",Integer.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "UPDATE flyway_schema_history SET checksum=checksum+1 WHERE version='2'",
        "UPDATE flyway_schema_history SET checksum=NULL WHERE version='1'",
        "UPDATE flyway_schema_history SET success=false WHERE version='3'",
        "UPDATE flyway_schema_history SET script='not_the_reviewed_script.sql' WHERE version='2'",
        "UPDATE flyway_schema_history SET description='modified' WHERE version='3'",
        "UPDATE flyway_schema_history SET version='5' WHERE version='3'",
        "DELETE FROM flyway_schema_history WHERE version='2'",
        "ALTER TABLE contact_messages ALTER COLUMN status DROP NOT NULL",
        "ALTER TABLE contact_messages ADD COLUMN unexpected text",
        "ALTER TABLE admin_sessions DROP CONSTRAINT admin_session_expiry",
        "DROP INDEX admin_sessions_signing_key_idx"
    })
    void refusesUnexpectedHistoryAndStructuralDrift(String change) {
        migrateTo("3");
        db.execute(change);
        assertThrows(RuntimeException.class, () -> ContactSchemaUpgrade.migrate(source));
        assertNoV4();
    }

    private void assertNoV4() {
        assertEquals(0,db.queryForObject("SELECT count(*) FROM flyway_schema_history WHERE version='4'",Integer.class));
        assertEquals(0,db.queryForObject("""
            SELECT count(*) FROM information_schema.columns WHERE table_schema='public'
            AND table_name='contact_messages' AND column_name='revision'
            """,Integer.class));
    }

    @Test void rejectsDriftOnIdempotentPath() {
        migrateTo("4");
        db.execute("UPDATE flyway_schema_history SET checksum=checksum+1 WHERE version='4'");
        assertThrows(IllegalStateException.class, () -> ContactSchemaUpgrade.migrate(source));
        db.execute("UPDATE flyway_schema_history SET checksum=1573996548 WHERE version='4'");
        db.execute("ALTER TABLE contact_messages ALTER COLUMN revision SET DEFAULT 1");
        assertThrows(IllegalStateException.class, () -> ContactSchemaUpgrade.migrate(source));
    }

    @Test void superuserApplicationRoleAndConcurrentMaintenanceAreRefused() throws Exception {
        migrateTo("3");
        var elevated = new DriverManagerDataSource(source.getUrl(), pg.getUsername(), pg.getPassword());
        assertThrows(IllegalStateException.class, () -> ContactSchemaUpgrade.migrate(elevated));
        var application = new DriverManagerDataSource(source.getUrl(),"contact_app",PASSWORD);
        assertThrows(IllegalStateException.class, () -> ContactSchemaUpgrade.migrate(application));
        try (var c = source.getConnection(); var s = c.createStatement()) {
            s.execute("SELECT pg_advisory_lock(440042)");
            assertThrows(IllegalStateException.class, () -> ContactSchemaUpgrade.migrate(source));
        }
        assertNoV4();
    }

    @Test void lockedTableRefusesTheMigrationWithoutChangingHistory() throws Exception {
        migrateTo("3");
        try (var c = source.getConnection(); var s = c.createStatement()) {
            c.setAutoCommit(false);
            s.execute("LOCK TABLE contact_messages IN ACCESS SHARE MODE");
            assertThrows(RuntimeException.class, () -> ContactSchemaUpgrade.migrate(source));
            c.rollback();
        }
        assertNoV4();
    }
}
