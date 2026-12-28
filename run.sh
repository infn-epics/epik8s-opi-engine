#!/bin/bash
# The display engine on this Mac.   ./run.sh build
#   ENGINE_KEY=… PVWS=ws://<host>/pvws/pv ./run.sh <folder with opi/ and deploy/>
set -euo pipefail
cd "$(dirname "$0")"
PHOEBUS=${PHOEBUS:-../phoebus-upstream/phoebus-product/target/lib}
export JAVA_HOME=${JAVA_HOME_21:-/Library/Java/JavaVirtualMachines/temurin-21.jdk/Contents/Home}
HERE=$(pwd -P); PHOEBUS=$(cd "$PHOEBUS" && pwd -P)
CP=$HERE/build
# All of Phoebus except the libraries that talk to PVs over the network (skip-jars.txt).
for j in "$PHOEBUS"/*.jar; do basename "$j" | grep -qEf skip-jars.txt || CP="$CP:$j"; done
if [ "${1:-}" = build ]; then mkdir -p build; "$JAVA_HOME/bin/javac" -nowarn -cp "$CP" -d build src/epik8s/engine/*.java; cp -R resources/. build/; exit; fi
ROOT=$(cd "$1" && pwd -P); mkdir -p work/users
printf 'org.csstudio.display.builder.runtime/python_path=%s\n' "${PYTHON_PATH:-$ROOT/opi/epik8s-opi/Scripts}" > work/settings.ini
[ -n "${SETTINGS:-}" ] && cat "$SETTINGS" >> work/settings.ini
export ENGINE_WORK=$HERE/work/users
export ENGINE_WRAP="sandbox-exec -D WORK=$HERE/work -D HOME=$HOME -D JAVA=$JAVA_HOME -f $HERE/sandbox.sb"
exec "$JAVA_HOME/bin/java" -Xmx64m -Dpvws="${PVWS:?address of the PV web service, ws://…/pvws/pv}" -Dsettings="$HERE/work/settings.ini" -cp "$CP" epik8s.engine.Supervisor "$ROOT"
