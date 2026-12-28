#!/bin/sh
# REPO (/repo), PVWS (ws://…/pvws/pv), PYTHON_PATH, OPI_PATH (opi), ENGINE_KEY and the other ENGINE_* of Supervisor.java
set -eu
REPO=${REPO:-/repo} OPI_PATH=${OPI_PATH:-opi}
echo "org.csstudio.display.builder.runtime/python_path=${PYTHON_PATH:-$REPO/$OPI_PATH/epik8s-opi/Scripts}" > "$ENGINE_WORK/settings.ini"
exec java -Xmx64m -XX:+UseSerialGC -Dpvws="${PVWS:?ws://<host>/pvws/pv}" -Dopi="$OPI_PATH" -Dsettings="$ENGINE_WORK/settings.ini" \
  -Darchive=/app/engine.jsa -cp "/app/engine.jar:$(ls /app/lib/*.jar | sort | tr '\n' ':' | sed 's/:$//')" epik8s.engine.Supervisor "$REPO"
