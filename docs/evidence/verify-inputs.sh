#!/bin/sh
# Regenerate the build manifest on stdout. Run from the project root.
set -eu
export LC_ALL=C
find .dockerignore .github .gitignore .mvn Dockerfile compose.yaml compose.events.yaml compose.monitoring.yaml demo.sh fixtures mvnw mvnw.cmd pom.xml \
     simulation docs/evidence/verify-inputs.sh ops/recovery/run.py ops/rehearsal/run.py ops/rehearsal/gate.yaml ops/rehearsal/broken/V3__reject_candidate.sql ops/rehearsal/V3__workspace_queue.sql ops/monitoring/prometheus ops/monitoring/grafana ops/queue/fixture.sql src web/angular.json web/package.json web/package-lock.json web/playwright.config.ts web/tsconfig*.json \
     web/e2e web/src -type f ! -name '.DS_Store' | sort | while IFS= read -r file; do
    shasum -a 256 "$file"
done
