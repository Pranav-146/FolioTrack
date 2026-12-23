#!/bin/sh
# FolioTrack database roles: the one step that needs a superuser. Idempotent and non-destructive.
#
#   Fresh volume:    runs automatically. The postgres image executes /docker-entrypoint-initdb.d/* once, when it
#                    initialises an empty data directory, as POSTGRES_USER (the bootstrap superuser).
#   Existing volume: run it yourself, as many times as you like (README, "Upgrading an existing database"):
#                    docker compose exec -T db sh /docker-entrypoint-initdb.d/10-foliotrack-roles.sh
#
# Three roles, three jobs:
#   DB_MIGRATION_USER  owns the schema and runs Flyway only. CREATEROLE because migration V3 creates/alters the
#                      read-only role; on PG16 that lets it manage only roles it holds ADMIN OPTION on.
#   DB_APP_USER        the application's runtime login: SELECT/INSERT/UPDATE/DELETE on tables, USAGE on sequences.
#                      No DDL, no ownership, no role attributes.
#   DB_READONLY_USER   the "ask" feature's login (created by V3): SELECT on the v_my_* views only. Unchanged.
#
# Changes nothing in the data and nothing in flyway_schema_history. It only creates roles, transfers ownership of
# existing objects to the migration role, and grants privileges.
# The body runs in a subshell: the postgres image SOURCES init scripts that aren't executable, and `set -eu` must
# not leak into its entrypoint. A failure makes the subshell, and so the container, exit. MEASURED (U8): the restart
# policy then starts it again on the half-initialised data directory, where the image skips every init script. The
# logins are then missing, so the app stops at startup (password authentication failed); re-run this script by hand.
bootstrap_roles() (
set -eu

: "${POSTGRES_USER:?}" "${POSTGRES_DB:?}"
: "${DB_MIGRATION_USER:?set DB_MIGRATION_USER}" "${DB_MIGRATION_PASSWORD:?set DB_MIGRATION_PASSWORD}"
: "${DB_APP_USER:?set DB_APP_USER}" "${DB_APP_PASSWORD:?set DB_APP_PASSWORD}"
: "${DB_READONLY_USER:?set DB_READONLY_USER}" "${DB_READONLY_PASSWORD:?set DB_READONLY_PASSWORD}"

# Values go in as psql variables (:'name' quotes them as SQL literals), then into session settings that the DO block
# reads back, so no password is ever spliced into SQL text by the shell. Nothing here echoes a password.
psql -v ON_ERROR_STOP=1 -X -q --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" \
     -v migration_user="$DB_MIGRATION_USER" -v migration_password="$DB_MIGRATION_PASSWORD" \
     -v app_user="$DB_APP_USER" -v app_password="$DB_APP_PASSWORD" \
     -v readonly_user="$DB_READONLY_USER" -v readonly_password="$DB_READONLY_PASSWORD" <<'SQL'
SELECT set_config('foliotrack.migration_user', :'migration_user', false),
       set_config('foliotrack.migration_password', :'migration_password', false),
       set_config('foliotrack.app_user', :'app_user', false),
       set_config('foliotrack.app_password', :'app_password', false),
       set_config('foliotrack.readonly_user', :'readonly_user', false),
       set_config('foliotrack.readonly_password', :'readonly_password', false) \g /dev/null

DO $bootstrap$
DECLARE
    mig      text := current_setting('foliotrack.migration_user');
    app      text := current_setting('foliotrack.app_user');
    ro       text := current_setting('foliotrack.readonly_user');
    obj      record;
BEGIN
    -- Guard rails: this script strips attributes from these roles, so it must never touch the superuser running it
    IF current_user IN (mig, app, ro) THEN
        RAISE EXCEPTION 'DB_MIGRATION_USER, DB_APP_USER and DB_READONLY_USER must differ from POSTGRES_USER (%)', current_user;
    END IF;
    IF mig = app OR mig = ro OR app = ro THEN
        RAISE EXCEPTION 'DB_MIGRATION_USER, DB_APP_USER and DB_READONLY_USER must be three different roles';
    END IF;
    -- Migration V3 hard-codes this name; a different one would leave the ask feature without its grants
    IF ro <> 'foliotrack_readonly' THEN
        RAISE EXCEPTION 'DB_READONLY_USER must be foliotrack_readonly (the name migration V3 uses), not %', ro;
    END IF;

    -- 1. Roles: create if missing, then (re)state every attribute, so re-running also repairs drift
    IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = mig) THEN EXECUTE format('CREATE ROLE %I', mig); END IF;
    IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = app) THEN EXECUTE format('CREATE ROLE %I', app); END IF;
    IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = ro)  THEN EXECUTE format('CREATE ROLE %I', ro);  END IF;

    EXECUTE format('ALTER ROLE %I LOGIN NOSUPERUSER CREATEROLE NOCREATEDB NOREPLICATION NOBYPASSRLS PASSWORD %L',
                   mig, current_setting('foliotrack.migration_password'));
    EXECUTE format('ALTER ROLE %I LOGIN NOSUPERUSER NOCREATEROLE NOCREATEDB NOREPLICATION NOBYPASSRLS PASSWORD %L',
                   app, current_setting('foliotrack.app_password'));
    EXECUTE format('ALTER ROLE %I LOGIN NOSUPERUSER NOCREATEROLE NOCREATEDB NOREPLICATION NOBYPASSRLS PASSWORD %L',
                   ro, current_setting('foliotrack.readonly_password'));
    -- Same settings V3 applies; restated so the read-only role behaves the same on every path
    EXECUTE format('ALTER ROLE %I SET default_transaction_read_only = on', ro);
    EXECUTE format('ALTER ROLE %I SET statement_timeout = %L', ro, '5s');

    -- V3 runs ALTER ROLE on the read-only role. On PG16 a CREATEROLE role may do that only with ADMIN OPTION on it.
    -- INHERIT FALSE and SET FALSE: administering the role must not give the migration role its privileges.
    IF NOT EXISTS (SELECT FROM pg_auth_members m
                   WHERE m.roleid = ro::regrole AND m.member = mig::regrole AND m.admin_option) THEN
        EXECUTE format('GRANT %I TO %I WITH ADMIN TRUE, INHERIT FALSE, SET FALSE', ro, mig);
    END IF;

    -- 2. Database and schema access. Only the migration role may create objects.
    EXECUTE format('GRANT CONNECT ON DATABASE %I TO %I, %I, %I', current_database(), mig, app, ro);
    REVOKE CREATE ON SCHEMA public FROM PUBLIC;
    EXECUTE format('GRANT USAGE, CREATE ON SCHEMA public TO %I', mig);
    EXECUTE format('GRANT USAGE ON SCHEMA public TO %I, %I', app, ro);

    -- 3. Existing volume: everything was created by the superuser. Hand tables and views (with their indexes and
    --    identity sequences) to the migration role. ALTER ... OWNER keeps rows, grants and Flyway history intact.
    FOR obj IN
        SELECT c.oid::regclass AS name, c.relkind
        FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
        WHERE n.nspname = 'public' AND c.relkind IN ('r', 'p', 'v', 'm') AND c.relowner <> mig::regrole
    LOOP
        EXECUTE format('ALTER %s %s OWNER TO %I',
                       CASE obj.relkind WHEN 'v' THEN 'VIEW' WHEN 'm' THEN 'MATERIALIZED VIEW' ELSE 'TABLE' END,
                       obj.name, mig);
    END LOOP;
    -- Stand-alone sequences only; identity sequences moved with their tables above
    FOR obj IN
        SELECT c.oid::regclass AS name
        FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
        WHERE n.nspname = 'public' AND c.relkind = 'S' AND c.relowner <> mig::regrole
          AND NOT EXISTS (SELECT FROM pg_depend d WHERE d.objid = c.oid AND d.deptype IN ('a', 'i'))
    LOOP
        EXECUTE format('ALTER SEQUENCE %s OWNER TO %I', obj.name, mig);
    END LOOP;

    -- 4. Runtime privileges: on what exists now, and by default on whatever the migration role creates later,
    --    so a new table from a future migration is usable by the app without another manual GRANT.
    EXECUTE format('GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA public TO %I', app);
    EXECUTE format('GRANT USAGE ON ALL SEQUENCES IN SCHEMA public TO %I', app);
    EXECUTE format('ALTER DEFAULT PRIVILEGES FOR ROLE %I IN SCHEMA public GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO %I', mig, app);
    EXECUTE format('ALTER DEFAULT PRIVILEGES FOR ROLE %I IN SCHEMA public GRANT USAGE ON SEQUENCES TO %I', mig, app);
    -- The app has no business writing migration history (Flyway's afterMigrate callback repeats this on a fresh DB)
    IF to_regclass('public.flyway_schema_history') IS NOT NULL THEN
        EXECUTE format('REVOKE ALL ON TABLE public.flyway_schema_history FROM %I', app);
    END IF;

    -- 5. The privileged half of V3. A REVOKE on a pg_catalog function by anyone but a superuser is a silent no-op
    --    (PG16 only prints "WARNING: no privileges could be revoked"), so it must happen here. It is per database.
    --    Flyway itself calls set_config('search_path', ...) when it connects, so the migration role (trusted, never
    --    runs generated SQL) gets it back explicitly. The runtime and read-only roles do not.
    REVOKE EXECUTE ON FUNCTION pg_catalog.set_config(text, text, boolean) FROM PUBLIC;
    EXECUTE format('GRANT EXECUTE ON FUNCTION pg_catalog.set_config(text, text, boolean) TO %I', mig);
END
$bootstrap$;

-- Forget the passwords held in this session's settings
RESET ALL;
SQL

echo "FolioTrack roles ready: migration=$DB_MIGRATION_USER app=$DB_APP_USER readonly=$DB_READONLY_USER (database $POSTGRES_DB)"
)

bootstrap_roles
