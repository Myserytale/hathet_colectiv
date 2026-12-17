#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

echo "=== 1. Compiling Java 21 Backend, Running Checkstyle + SpotBugs & QA Suite ==="
if command -v mvn >/dev/null 2>&1; then
  (cd backend && mvn -B clean verify)
elif command -v docker >/dev/null 2>&1 && docker info >/dev/null 2>&1; then
  mkdir -p "${HOME}/.m2"
  docker run --rm -u "$(id -u):$(id -g)" -e HOME=/tmp \
    -v "$ROOT_DIR/backend:/app/backend" -v "${HOME}/.m2:/tmp/.m2" \
    -w /app/backend maven:3.9-eclipse-temurin-21 \
    mvn -B -Dmaven.repo.local=/tmp/.m2/repository clean verify
else
  echo "Error: Neither 'mvn' nor a running Docker daemon is available to build and verify backend/." >&2
  exit 1
fi

CP_SEP=":"
case "$(uname -s 2>/dev/null || true)" in
  MINGW*|MSYS*|CYGWIN*) CP_SEP=";" ;;
esac
java -cp "backend/target/pulsevenue-backend.jar${CP_SEP}backend/target/test-classes" com.pulsevenue.PulseVenueTest

echo "=== 2. Checking React Frontend Files & ESLint ==="
test -f frontend/package.json
test -f frontend/vite.config.js
test -f frontend/eslint.config.js
test -f frontend/src/App.jsx
test -f frontend/src/styles.css
if [ -x frontend/node_modules/.bin/eslint ]; then
  (cd frontend && npm run lint && npm test)
else
  echo "Note: frontend/node_modules not installed locally; skipping ESLint & Vitest (runs in CI via npm ci && npm run lint && npm test)."
fi

echo "=== 3. Checking PostgreSQL Schema, Static Analysis Configs & Documentation Files ==="
test -s database/schema.sql
test -s database/seed.sql
test -s database/verify_db.sql
test -s database/ER_DIAGRAM.md
test -s backend/config/checkstyle/checkstyle.xml
test -s backend/config/spotbugs/exclude.xml
test -s docs/architecture/ARCHITECTURE.md
grep -Fq "ADR-004" docs/architecture/ARCHITECTURE.md
test -s docs/pm/SIMPLIFICATION_ROADMAP.md
test -s docs/pm/TEAM_ROLES_AND_PLANS.md
test -s docs/pm/ISSUES_BACKLOG.md

echo "✅ All PulseVenue CI/CD Verification Checks Passed!"
