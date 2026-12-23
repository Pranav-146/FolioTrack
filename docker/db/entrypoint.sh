#!/bin/sh
# The database container's entrypoint: the FolioTrack production check, then the postgres image's own entrypoint,
# unchanged (exec, so postgres stays PID 1 and gets signals). The check runs on EVERY start, so a placeholder password
# in production mode keeps the database down on every restart (see production-check.sh for why not an initdb script).
set -e
sh /foliotrack/production-check.sh
exec docker-entrypoint.sh "$@"
