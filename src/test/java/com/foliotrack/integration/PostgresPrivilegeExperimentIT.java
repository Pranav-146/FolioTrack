package com.foliotrack.integration;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.core.io.ClassPathResource;
import org.testcontainers.containers.Container.ExecResult;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.images.builder.Transferable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

// The experiment behind the role design, kept as a test so the findings are re-checked on every build (and on
// every Postgres upgrade) rather than remembered. Runs the REAL V1..V3 with psql, as logins with less than
// superuser power, on PostgreSQL 16, and asserts what actually happens, including the warnings.
//
// Findings (also in the README):
//  - CREATEROLE alone is enough for V3's CREATE ROLE / ALTER ROLE ... SET / GRANT on the views, when the login
//    created the role itself (PG16 gives the creator ADMIN OPTION) or holds ADMIN OPTION on a pre-created one.
//  - Without CREATEROLE, or without ADMIN OPTION, V3 fails: "permission denied to alter role".
//  - REVOKE EXECUTE ON pg_catalog.set_config FROM PUBLIC by a non-superuser does NOT fail: Postgres prints
//    "WARNING: no privileges could be revoked" and the statement succeeds, so Flyway would record V3 as applied
//    while PUBLIC can still call set_config. Only a superuser (or the function's owner) can revoke it.
//  - That REVOKE is per database (pg_proc is a per-database catalog).
//  - A login that doesn't own the database can't run V1 at all on PG15+: "permission denied for schema public".
// Each scenario prints psql's own output, so a failing run shows exactly what Postgres said.
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class PostgresPrivilegeExperimentIT {

    private static final String LOGIN_PASSWORD = "experiment-login-pw";
    private static final String NO_REVOKE_WARNING = "WARNING:  no privileges could be revoked for \"set_config\"";
    private static final String SET_CONFIG = "'pg_catalog.set_config(text,text,boolean)'";

    private static PostgreSQLContainer<?> pg;

    @BeforeAll
    static void startPostgres() throws IOException {
        pg = new PostgreSQLContainer<>(FolioTrackDatabase.IMAGE);
        pg.start();
        for (String migration : new String[]{"V1__init_schema", "V2__seed_data", "V3__ask_views_and_readonly_role"}) {
            String sql = new ClassPathResource("db/migration/" + migration + ".sql").getContentAsString(StandardCharsets.UTF_8)
                    .replace("${readonly_password}", "experiment-readonly-pw");
            pg.copyFileToContainer(Transferable.of(sql), "/experiment/" + migration + ".sql");
        }
    }

    @AfterAll
    static void stop() {
        pg.stop();
    }

    @Test
    @Order(1)
    void createRoleOnlyLoginRunsV3ButTheSetConfigRevokeIsASilentNoOp() throws Exception {
        superuser("CREATE ROLE mig_a LOGIN CREATEROLE PASSWORD '" + LOGIN_PASSWORD + "'");
        superuser("CREATE DATABASE exp_a OWNER mig_a");

        String output = runV1ToV3As("mig_a", "exp_a");

        assertThat(output).doesNotContain("ERROR").contains(NO_REVOKE_WARNING);
        assertThat(query("exp_a", "SELECT has_function_privilege('foliotrack_readonly', " + SET_CONFIG + ", 'EXECUTE')"))
                .as("set_config still executable after V3 ran as a non-superuser").isEqualTo("t");
        assertThat(query("exp_a", "SELECT has_table_privilege('foliotrack_readonly', 'v_my_holdings', 'SELECT')"))
                .isEqualTo("t");
        assertThat(query("exp_a", "SELECT array_to_string(setconfig, ',') FROM pg_db_role_setting s "
                + "JOIN pg_roles r ON r.oid = s.setrole WHERE r.rolname = 'foliotrack_readonly'"))
                .isEqualTo("default_transaction_read_only=on,statement_timeout=5s");
        dropReadOnlyRole("exp_a");
    }

    @Test
    @Order(2)
    void addingCreateDbChangesNothing() throws Exception {
        superuser("CREATE ROLE mig_b LOGIN CREATEROLE CREATEDB PASSWORD '" + LOGIN_PASSWORD + "'");
        assertThat(psqlAs("mig_b", "postgres", "-c", "CREATE DATABASE exp_b")).contains("CREATE DATABASE");

        String output = runV1ToV3As("mig_b", "exp_b");

        assertThat(output).doesNotContain("ERROR").contains(NO_REVOKE_WARNING);
        assertThat(query("exp_b", "SELECT has_function_privilege('foliotrack_readonly', " + SET_CONFIG + ", 'EXECUTE')"))
                .isEqualTo("t");
        dropReadOnlyRole("exp_b");
    }

    @Test
    @Order(3)
    void loginThatDoesNotOwnTheDatabaseCannotCreateTables() throws Exception {
        superuser("CREATE ROLE mig_c LOGIN CREATEROLE PASSWORD '" + LOGIN_PASSWORD + "'");
        superuser("CREATE DATABASE exp_c");

        assertThat(runV1ToV3As("mig_c", "exp_c")).contains("ERROR:  permission denied for schema public");
        dropReadOnlyRole("exp_c");
    }

    // The production design: the read-only role is pre-created by the superuser bootstrap
    @Test
    @Order(4)
    void preCreatedReadOnlyRoleNeedsCreateRoleAndAdminOption() throws Exception {
        superuser("CREATE ROLE foliotrack_readonly LOGIN PASSWORD 'pre-created'");

        superuser("CREATE ROLE mig_d LOGIN PASSWORD '" + LOGIN_PASSWORD + "'");
        superuser("CREATE DATABASE exp_d OWNER mig_d");
        superuser("GRANT foliotrack_readonly TO mig_d WITH ADMIN TRUE, INHERIT FALSE, SET FALSE");
        assertThat(runV1ToV3As("mig_d", "exp_d")).as("ADMIN OPTION without CREATEROLE")
                .contains("ERROR:  permission denied to alter role");

        superuser("CREATE ROLE mig_f LOGIN CREATEROLE PASSWORD '" + LOGIN_PASSWORD + "'");
        superuser("CREATE DATABASE exp_f OWNER mig_f");
        assertThat(runV1ToV3As("mig_f", "exp_f")).as("CREATEROLE without ADMIN OPTION")
                .contains("ERROR:  permission denied to alter role");

        superuser("CREATE ROLE mig_e LOGIN CREATEROLE PASSWORD '" + LOGIN_PASSWORD + "'");
        superuser("CREATE DATABASE exp_e OWNER mig_e");
        superuser("GRANT foliotrack_readonly TO mig_e WITH ADMIN TRUE, INHERIT FALSE, SET FALSE");
        String output = runV1ToV3As("mig_e", "exp_e");
        assertThat(output).as("CREATEROLE + ADMIN OPTION").doesNotContain("ERROR").contains(NO_REVOKE_WARNING);
        // ...and V3 really changed the pre-created role (it can now log in with V3's password)
        assertThat(psqlAsRole("foliotrack_readonly", "experiment-readonly-pw", "exp_e", "SELECT 1")).contains("1");
    }

    @Test
    @Order(5)
    void onlyASuperuserCanRevokeSetConfigAndOnlyInOneDatabase() throws Exception {
        String output = run("psql", "-U", pg.getUsername(), "-d", "exp_e", "-X", "-c",
                "REVOKE EXECUTE ON FUNCTION pg_catalog.set_config(text, text, boolean) FROM PUBLIC");
        assertThat(output).contains("REVOKE").doesNotContain("WARNING");

        assertThat(query("exp_e", "SELECT has_function_privilege('foliotrack_readonly', " + SET_CONFIG + ", 'EXECUTE')"))
                .isEqualTo("f");
        assertThat(query("exp_f", "SELECT has_function_privilege('foliotrack_readonly', " + SET_CONFIG + ", 'EXECUTE')"))
                .as("the revoke in exp_e does not reach exp_f").isEqualTo("t");
    }

    // ---------- helpers ----------

    private static String runV1ToV3As(String login, String database) throws Exception {
        StringBuilder all = new StringBuilder();
        for (String migration : new String[]{"V1__init_schema", "V2__seed_data", "V3__ask_views_and_readonly_role"}) {
            String output = psqlAs(login, database, "-f", "/experiment/" + migration + ".sql");
            System.out.printf("----- %s as %s on %s -----%n%s%n", migration, login, database, output);
            all.append(output);
        }
        return all.toString();
    }

    // As a login with a password, over TCP inside the container (local socket connections are trusted)
    private static String psqlAs(String login, String database, String... args) throws Exception {
        String[] command = new String[args.length + 8];
        command[0] = "env";
        command[1] = "PGPASSWORD=" + LOGIN_PASSWORD;
        command[2] = "psql";
        command[3] = "-h";
        command[4] = "127.0.0.1";
        command[5] = "-U" + login;
        command[6] = "-d" + database;
        command[7] = "-X";
        System.arraycopy(args, 0, command, 8, args.length);
        return run(command);
    }

    private static String psqlAsRole(String role, String password, String database, String sql) throws Exception {
        return run("env", "PGPASSWORD=" + password, "psql", "-h", "127.0.0.1", "-U" + role, "-d" + database, "-X",
                "-tAc", sql);
    }

    private static void superuser(String sql) throws Exception {
        String output = run("psql", "-U", pg.getUsername(), "-d", "postgres", "-X", "-v", "ON_ERROR_STOP=1", "-c", sql);
        assertThat(output).as(sql).doesNotContain("ERROR");
    }

    private static String query(String database, String sql) throws Exception {
        return run("psql", "-U", pg.getUsername(), "-d", database, "-X", "-tAc", sql).strip();
    }

    private static void dropReadOnlyRole(String database) throws Exception {
        run("psql", "-U", pg.getUsername(), "-d", database, "-X", "-c", "DROP OWNED BY foliotrack_readonly");
        superuser("DROP ROLE IF EXISTS foliotrack_readonly");
    }

    // psql writes notices and errors to stderr; keep both, in order of the streams
    private static String run(String... command) throws Exception {
        ExecResult result = pg.execInContainer(command);
        return result.getStdout() + result.getStderr();
    }
}
