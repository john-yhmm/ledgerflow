# Shared by the scripts. Source it; do not run it.

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
JAR="$ROOT/backend/target/ledgerflow.jar"

fail() {
  echo "ERROR: $*" >&2
  exit 1
}

java_command() {
  if [ -n "${JAVA_HOME:-}" ]; then echo "$JAVA_HOME/bin/java"; else echo java; fi
}

require_java_25() {
  local version
  version=$("$(java_command)" -XshowSettings:properties -version 2>&1 | sed -n 's/^ *java\.specification\.version = //p')
  [ "$version" = "25" ] || fail "JDK 25 is needed, found '${version:-none}'. Set JAVA_HOME to a JDK 25."
}

require_docker() {
  docker info >/dev/null 2>&1 || fail "Docker is not running."
}

load_env() {
  [ -f "$ROOT/.env" ] || fail ".env is missing. Run ./init.sh first."
  set -a
  # shellcheck source=/dev/null
  . "$ROOT/.env"
  set +a
}
