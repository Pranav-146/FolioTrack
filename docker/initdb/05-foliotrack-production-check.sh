#!/bin/sh
# FolioTrack production check for the database container: refuses .env.example's placeholder passwords when
# FOLIOTRACK_PRODUCTION=true. Does nothing otherwise, so a copied .env.example and CI keep working.
#
#   Fresh volume:    runs automatically, before 10-foliotrack-roles.sh (the postgres image runs these files in name
#                    order, once, when it initialises an empty data directory). A placeholder stops initialisation.
#   Existing volume: these files never run again, and POSTGRES_PASSWORD is then ignored by the image: the superuser
#                    keeps the password it was created with. Check the LIVE passwords by hand (DEPLOYMENT.md,
#                    "Switching an existing volume to production mode"):
#                    docker compose exec -T db sh /docker-entrypoint-initdb.d/05-foliotrack-production-check.sh --live
#                    --live also tries each placeholder as a real password login, for the superuser and the three
#                    FolioTrack roles, over TCP to this container's own network address (password authentication;
#                    the socket and loopback may be trusted without a password). A login that works is a failure.
#                    Each refused attempt appears in the PostgreSQL log as "password authentication failed": expected.
#
# Never prints a password, only variable and role names. Keep PLACEHOLDERS equal to PlaceholderSecrets.java (a test
# checks it).
production_check() (
set -eu

PLACEHOLDERS="'change-me' 'change-me-migration' 'change-me-app' 'change-me-too' \
'change-me-local-dev-only-jwt-secret-0123456789' 'change-me-admin-password'"

if [ "${FOLIOTRACK_PRODUCTION:-false}" != "true" ]; then
    echo "FolioTrack production check skipped (FOLIOTRACK_PRODUCTION is not true)"
    return 0
fi

# A placeholder, or anything built on its "change-me" stem, in any case
is_placeholder() {
    lowered=$(printf '%s' "$1" | tr 'A-Z' 'a-z')
    case "$lowered" in
        *change-me*) return 0 ;;
    esac
    return 1
}

failed=""
for name in POSTGRES_PASSWORD DB_MIGRATION_PASSWORD DB_APP_PASSWORD DB_READONLY_PASSWORD; do
    eval "value=\${$name:-}"
    # shellcheck disable=SC2154 # set by the eval above
    if is_placeholder "$value"; then
        failed="$failed $name"
    fi
done

if [ "${1:-}" = "--live" ]; then
    : "${POSTGRES_USER:?}" "${POSTGRES_DB:?}"
    address=$(hostname -i | awk '{print $1}')
    for role in "$POSTGRES_USER" "${DB_MIGRATION_USER:-}" "${DB_APP_USER:-}" "${DB_READONLY_USER:-}"; do
        [ -n "$role" ] || continue
        eval "set -- $PLACEHOLDERS"
        for candidate in "$@"; do
            if PGPASSWORD="$candidate" PGCONNECT_TIMEOUT=5 psql -X -q -w -h "$address" -U "$role" \
                    -d "$POSTGRES_DB" -tAc 'SELECT 1' >/dev/null 2>&1; then
                failed="$failed live-login:$role"
                break
            fi
        done
    done
fi

if [ -n "$failed" ]; then
    echo "FolioTrack production check FAILED: placeholder password in:$failed" >&2
    echo "Set real values in .env (DEPLOYMENT.md, \"Secrets\"); for a live role, see \"Switching an existing volume" \
         "to production mode\"." >&2
    return 1
fi
echo "FolioTrack production check passed"
)

production_check "$@"
