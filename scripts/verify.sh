#!/usr/bin/env bash
# The one command that decides whether the repository is healthy.
#
#   verify.sh quick  format, compile, unit tests, module rules. No Docker. Always ends with PARTIAL.
#   verify.sh full   everything, on real PostgreSQL. The only result that may be called "verified".
set -euo pipefail
. "$(dirname "$0")/common.sh"
cd "$ROOT"

mode=${1:-}
case "$mode" in
  quick | full) ;;
  *) echo "usage: $0 quick|full" >&2; exit 64 ;;
esac

finished=false
scratch=$(mktemp -d)
on_exit() {
  local status=$?
  rm -rf "$scratch"
  if [ "$finished" != true ]; then
    echo
    echo "RESULT: FAILED ($mode)"
    [ "$status" -ne 0 ] || exit 1
  fi
}
trap on_exit EXIT

step() { printf '\n== %s\n' "$*"; }

# A committed migration must be identical to the version in the commit that added it.
check_migrations() {
  [ "$(git rev-parse --is-shallow-repository)" = false ] || fail "Shallow clone: the history of migrations cannot be checked."
  local path added count=0 broken=0
  while IFS= read -r path; do
    [ -n "$path" ] || continue
    count=$((count + 1))
    added=$(git log --no-renames --diff-filter=A --format=%H -- "$path" | tail -n 1)
    if [ ! -f "$path" ]; then
      echo "deleted: $path" >&2
      broken=1
    elif [ "$(git rev-parse "$added:$path")" != "$(git hash-object "$path")" ]; then
      echo "changed since it was committed: $path" >&2
      broken=1
    fi
  done < <(git log --no-renames --diff-filter=A --name-only --format= -- backend/db/migration | sort -u)
  [ "$broken" -eq 0 ] || fail "Committed migrations never change. Add a new one: docs/database/migrations.md"
  echo "$count committed, none changed"
}

count_tests() {
  python3 -I - "$@" <<'PY'
import pathlib, sys, xml.etree.ElementTree as E
total = skipped = 0
for directory in sys.argv[1:]:
    for report in pathlib.Path(directory).glob("TEST-*.xml"):
        suite = E.parse(report).getroot()
        total += int(suite.get("tests")); skipped += int(suite.get("skipped"))
print(f"{total} run, {skipped} skipped")
PY
}

require_java_25
uncommitted=""
[ -z "$(git status --porcelain)" ] || uncommitted=" + uncommitted changes"
version="$(git rev-parse --short HEAD)$uncommitted"
step "Commit"
echo "$version on $(git branch --show-current)"

step "Migrations"
check_migrations

step "Feature list"
# Requirements that are already on the main branch must still be there.
baseline=()
for main in main origin/main; do
  if git cat-file -e "$main:feature-list.json" 2>/dev/null; then
    git show "$main:feature-list.json" >"$scratch/baseline.json"
    baseline=(--baseline "$scratch/baseline.json")
    break
  fi
done
python3 -I scripts/check_features.py feature-list.json ${baseline[@]+"${baseline[@]}"}

if [ "$mode" = quick ]; then
  step "Format, compile, unit tests, module rules"
  (cd backend && ./mvnw -B -q clean spotless:check test)
  step "Summary"
  echo "tests: $(count_tests backend/target/surefire-reports)"
  finished=true
  echo
  echo "RESULT: PARTIAL. Database, race and crash tests did not run. Use: $0 full"
  exit 0
fi

require_docker
step "Format, compile, all tests"
(cd backend && ./mvnw -B -q clean spotless:check verify)

step "Claims in the feature list"
python3 -I scripts/check_features.py feature-list.json --reports backend/target/surefire-reports backend/target/failsafe-reports

step "Summary"
echo "unit tests:     $(count_tests backend/target/surefire-reports)"
echo "database tests: $(count_tests backend/target/failsafe-reports)"
echo "java:           $("$(java_command)" -XshowSettings:properties -version 2>&1 | sed -n 's/^ *java\.runtime\.version = //p')"
echo "postgres:       $(sed -n 's/^ *image: //p' compose.yaml)"
finished=true
echo
echo "RESULT: FULL PASS ($version)"
