package com.foliotrack.config;

import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

// Fails startup if the main datasource logs in as a role that could change the schema: a superuser, a role with
// CREATEROLE/CREATEDB, a role with CREATE on schema public (e.g. the migration role), or one that owns tables.
//
// Least privilege is only real if it can't be undone by a config slip: pointing DB_APP_USER at the migration
// or superuser login would otherwise "work" and quietly give a compromised app full DDL. Checked once, after all
// beans exist and before the web server accepts requests, so a misconfigured app never serves traffic.
@Component
public class DatabaseRoleGuard implements SmartInitializingSingleton {

    private static final String ROLE_CHECK = """
            SELECT r.rolname,
                   r.rolsuper,
                   r.rolcreaterole,
                   r.rolcreatedb,
                   has_schema_privilege(current_user, 'public', 'CREATE') AS can_create_in_public,
                   EXISTS (SELECT 1 FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
                           WHERE n.nspname = 'public' AND c.relowner = r.oid) AS owns_tables
            FROM pg_roles r
            WHERE r.rolname = current_user""";

    private final JdbcTemplate jdbcTemplate;

    public DatabaseRoleGuard(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public void afterSingletonsInstantiated() {
        Map<String, Object> role = jdbcTemplate.queryForMap(ROLE_CHECK);
        List<String> problems = new ArrayList<>();
        addIf(problems, role, "rolsuper", "is a superuser");
        addIf(problems, role, "rolcreaterole", "has CREATEROLE");
        addIf(problems, role, "rolcreatedb", "has CREATEDB");
        addIf(problems, role, "can_create_in_public", "can CREATE in schema public");
        addIf(problems, role, "owns_tables", "owns tables in schema public");
        if (!problems.isEmpty()) {
            throw new IllegalStateException("The application's database login '" + role.get("rolname") + "' "
                    + String.join(", ", problems) + ". Set DB_APP_USER to the least-privilege runtime role; "
                    + "only Flyway (DB_MIGRATION_USER) may change the schema.");
        }
    }

    private static void addIf(List<String> problems, Map<String, Object> role, String column, String problem) {
        if (Boolean.TRUE.equals(role.get(column))) {
            problems.add(problem);
        }
    }
}
