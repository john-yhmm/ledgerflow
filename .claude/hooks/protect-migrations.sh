#!/usr/bin/env bash
# PreToolUse hook for Edit and Write: refuses to change a Flyway migration that is already committed.
# Exit 2 blocks the tool call and shows stderr to Claude. New, uncommitted migrations stay editable.
# This prevents accidents by the file tools only. scripts/verify.sh catches every other route.
set -uo pipefail

file_path=$(jq -r '.tool_input.file_path // empty') || {
  echo "protect-migrations: could not read the hook input, so the edit is blocked." >&2
  exit 2
}

case "$file_path" in
  */backend/db/migration/*.sql) ;;
  *) exit 0 ;;
esac

directory=$(dirname "$file_path")
name=$(basename "$file_path")

# A migration in a directory that does not exist yet cannot be committed.
[ -d "$directory" ] || exit 0

if [ -n "$(git -C "$directory" log --all --format=%h -1 -- "$name" 2>/dev/null)" ]; then
  echo "Blocked: $name is committed, and committed migrations never change. Add a new migration instead. See docs/database/migrations.md." >&2
  exit 2
fi
exit 0
