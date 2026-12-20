-- Flyway callback, not a versioned migration: it runs after EVERY migrate, as the migration role, and is never
-- recorded in flyway_schema_history (so it can change without touching any checksum).
--
-- The role bootstrap gives the runtime role DML on every table the migration role creates (ALTER DEFAULT
-- PRIVILEGES). On a fresh database that includes flyway_schema_history, which Flyway creates after the bootstrap
-- has run. The application never needs to read or write migration history, so take it away again.
-- Guarded, so it is a no-op where the runtime role doesn't exist (e.g. a database set up some other way).
DO $$
BEGIN
    IF EXISTS (SELECT FROM pg_roles WHERE rolname = '${app_user}') THEN
        EXECUTE format('REVOKE ALL ON TABLE flyway_schema_history FROM %I', '${app_user}');
    END IF;
END
$$;
