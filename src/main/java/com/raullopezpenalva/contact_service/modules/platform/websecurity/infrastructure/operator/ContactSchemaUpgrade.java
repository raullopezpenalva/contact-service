package com.raullopezpenalva.contact_service.modules.platform.websecurity.infrastructure.operator;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.util.*;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.callback.Callback;
import org.flywaydb.core.api.callback.Context;
import org.flywaydb.core.api.callback.Event;

/** One offline transition. Never initialize Spring or bootstrap a database here. */
final class ContactSchemaUpgrade {
    private ContactSchemaUpgrade() {}

    private static final List<String> SCRIPTS = List.of(
        "V1__legacy_contact_schema.sql", "V2__managed_admin_accounts.sql",
        "V3__bind_admin_sessions_to_tokens.sql", "V4__version_contact_messages.sql");
    private static final Set<String> BASELINES = Set.of("Verified legacy contact schema", "<< Flyway Baseline >>");
    private static final List<Integer> CHECKSUMS = List.of(1072331459, -1125834420, 152762706, 1573996548);

    static boolean migrate(DataSource source) throws SQLException {
        // Session-scoped, shared with the legacy baseline. The operator owns this unpooled connection.
        try (var connection = source.getConnection(); var guard = connection.createStatement()) {
            try (var r = guard.executeQuery("""
                SELECT current_setting('server_version_num')::integer / 10000 = 15
                   AND current_schema() = 'public' AND current_user = session_user
                   AND NOT pg_is_in_recovery() AND pg_try_advisory_lock(440042)
                   AND current_user <> 'contact_app' AND NOT r.rolsuper
                   AND r.oid = (SELECT nspowner FROM pg_namespace WHERE nspname = 'public')
                   AND NOT EXISTS (SELECT 1 FROM pg_class WHERE relnamespace = 'public'::regnamespace
                                   AND relkind = 'r' AND relowner <> r.oid)
                FROM pg_roles r WHERE r.rolname = current_user
                """)) {
                require(r.next() && r.getBoolean(1));
            }
            int from = verify(connection);
            Flyway flyway = Flyway.configure().dataSource(source).defaultSchema("public")
                .locations("classpath:db/migration").target("4").createSchemas(false)
                .baselineOnMigrate(false).cleanDisabled(true).validateOnMigrate(true)
                .outOfOrder(false).ignoreMigrationPatterns("*:pending")
                .skipDefaultCallbacks(true).callbacks(new OnlyV4()).load();
            // The one pending migration is pinned below. Never ignore failed or future entries.
            flyway.validate();
            var pending = flyway.info().pending();
            require(pending.length == 4 - from);
            if (from == 4) return false;
            require(SCRIPTS.getLast().equals(pending[0].getScript())
                && CHECKSUMS.getLast().equals(pending[0].getChecksum()));
            require(flyway.migrate().migrationsExecuted == 1);
            flyway.validate();
            require(verify(connection) == 4);
            return true;
        }
    }

    private static void require(boolean valid) {
        if (!valid) throw new IllegalStateException("Unverified Contact migration state");
    }

    private static int verify(Connection db) throws SQLException {
        // Check the physical table and its constraints before reading any history entries.
        var actual = catalog(db);
        int schemaVersion = actual.contains(REVISION_COLUMN) ? 4 : 3;
        var expected = expected(schemaVersion);
        require(actual.size() == expected.size());
        for (int i = 0; i < actual.size(); i++) {
            String wanted = expected.get(i);
            require(wanted.equals(actual.get(i)) || restoredCheck(wanted).equals(actual.get(i)));
        }
        int version = 0;
        try (var s = db.createStatement(); var r = s.executeQuery("""
            SELECT installed_rank, version, type, description, script, checksum, success
            FROM public.flyway_schema_history ORDER BY installed_rank
            """)) {
            while (r.next()) {
                version++;
                require(version <= 4 && r.getInt(1) == version && Integer.toString(version).equals(r.getString(2))
                    && r.getBoolean(7));
                String script = r.getString(5);
                if (version == 1 && "BASELINE".equals(r.getString(3))) {
                    require(BASELINES.contains(script) && script.equals(r.getString(4)) && r.getObject(6) == null);
                } else {
                    require("SQL".equals(r.getString(3)) && SCRIPTS.get(version - 1).equals(script)
                        && CHECKSUMS.get(version - 1).equals(r.getObject(6)));
                }
            }
        }
        require(version == schemaVersion);
        return version;
    }

    // pg_restore moves the varchar-array cast to the individual enum literals.
    // Generate the one alternate spelling from the approved definitions only.
    private static String restoredCheck(String wanted) {
        if (!wanted.startsWith("constraint|") || !wanted.contains(" = ANY ((ARRAY[")) return wanted;
        return wanted.replace(" = ANY ((ARRAY[", " = ANY (ARRAY[")
            .replaceAll("('[A-Z_]+'::character varying)", "($1)::text")
            .replace("])::text[]", "]");
    }

    private static final String REVISION_COLUMN = "column|contact_messages|revision|bigint|t|0|||";

    private static List<String> expected(int version) {
        try (var stream = ContactSchemaUpgrade.class.getResourceAsStream("/db/operator/postgres15-v3.txt");
             var input = new BufferedReader(new InputStreamReader(Objects.requireNonNull(stream), StandardCharsets.UTF_8))) {
            var rows = new ArrayList<>(input.lines().toList());
            if (version == 4) {
                rows.add(REVISION_COLUMN);
                rows.add("constraint|contact_messages|contact_messages_revision_nonnegative|CHECK ((revision >= 0))");
            }
            Collections.sort(rows);
            return rows;
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    // Repeat admission inside Flyway's transaction after taking the DDL lock.
    private static final class OnlyV4 implements Callback {
        public boolean supports(Event event, Context context) { return event == Event.BEFORE_EACH_MIGRATE; }
        public boolean canHandleInTransaction(Event event, Context context) { return true; }
        public String getCallbackName() { return "verify-contact-v3"; }
        public void handle(Event event, Context context) {
            require(SCRIPTS.getLast().equals(context.getMigrationInfo().getScript())
                && CHECKSUMS.getLast().equals(context.getMigrationInfo().getChecksum()));
            var db = context.getConnection();
            try (var statement = db.createStatement()) {
                statement.execute("LOCK TABLE public.contact_messages IN ACCESS EXCLUSIVE MODE NOWAIT");
                require(verify(db) == 3);
            } catch (SQLException ex) {
                throw new IllegalStateException("Contact migration precondition failed");
            }
        }
    }

    // PostgreSQL 15 metadata only. The migration role cannot create schemas or temporary tables.
    private static List<String> catalog(Connection db) throws SQLException {
        var rows = new ArrayList<String>();
        try (var s = db.createStatement(); var r = s.executeQuery("""
            WITH objects AS (SELECT * FROM pg_catalog.pg_class WHERE relnamespace = 'public'::regnamespace)
            SELECT concat_ws('|','table',relname,relkind,relpersistence,relrowsecurity,relforcerowsecurity,relispartition)
              FROM objects WHERE relkind <> 'i'
            UNION ALL
            SELECT concat_ws('|','column',t.relname,a.attname,format_type(a.atttypid,a.atttypmod),
                   a.attnotnull,coalesce(pg_get_expr(d.adbin,d.adrelid),''),a.attidentity,a.attgenerated,
                   coalesce(c.collname,'')) FROM objects t JOIN pg_attribute a ON a.attrelid=t.oid
              LEFT JOIN pg_attrdef d ON d.adrelid=t.oid AND d.adnum=a.attnum
              LEFT JOIN pg_collation c ON c.oid=a.attcollation
             WHERE t.relkind='r' AND a.attnum>0 AND NOT a.attisdropped
            UNION ALL
            SELECT concat_ws('|','constraint',t.relname,c.conname,pg_get_constraintdef(c.oid))
              FROM objects t JOIN pg_constraint c ON c.conrelid=t.oid
            UNION ALL
            SELECT concat_ws('|','index',t.relname,i.indisvalid,i.indisready,pg_get_indexdef(i.indexrelid))
              FROM objects t JOIN pg_index i ON i.indrelid=t.oid
            UNION ALL SELECT 'trigger' FROM objects t JOIN pg_trigger g ON g.tgrelid=t.oid WHERE NOT g.tgisinternal
            UNION ALL SELECT 'rule' FROM objects t JOIN pg_rewrite w ON w.ev_class=t.oid
            UNION ALL SELECT 'policy' FROM objects t JOIN pg_policy p ON p.polrelid=t.oid
            UNION ALL SELECT 'routine' FROM pg_proc WHERE pronamespace='public'::regnamespace
            UNION ALL SELECT 'inheritance' FROM objects t JOIN pg_inherits i ON t.oid IN (i.inhparent,i.inhrelid)
            UNION ALL SELECT 'event trigger' FROM pg_event_trigger WHERE evtenabled <> 'D'
            """)) {
            while (r.next()) rows.add(r.getString(1));
        }
        Collections.sort(rows);
        return rows;
    }
}
