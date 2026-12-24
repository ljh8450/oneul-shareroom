#!/usr/bin/env bash
# Synthetic credentials are created after networking is disabled. No project settings mounted.
set +x
set -euo pipefail
cd "$(dirname "$0")/../.."
image="oneul-cloud-test-$(openssl rand -hex 10)"
docker build --tag "$image" - <<'DOCKERFILE'
FROM node:22-bookworm-slim AS deps
RUN npm install --ignore-scripts --no-fund --no-audit --prefix /tmp/runtime @deno/linux-x64-glibc@2.9.10
FROM postgres:17.12
COPY --from=deps /tmp/runtime/node_modules/@deno/linux-x64-glibc/deno /usr/local/bin/deno
ENV DENO_DIR=/opt/deno-cache DENO_NO_UPDATE_CHECK=1
RUN apt-get update && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends python3 python3-psycopg python3-cryptography ca-certificates && apt-get clean
RUN deno cache --no-config --node-modules-dir=none npm:postgres@3.4.8 && chown -R postgres:postgres /opt/deno-cache
DOCKERFILE
trap 'docker image rm "$image" >/dev/null' EXIT
docker run --rm --network none --user postgres --entrypoint bash \
  --mount "type=bind,source=$PWD/ops/standby,target=/lab/ops/standby,readonly" \
  --mount "type=bind,source=$PWD/backend/src/main/resources/db/migration,target=/lab/backend/src/main/resources/db/migration,readonly" \
  --mount "type=bind,source=$PWD/supabase/functions/oneul-cloud-sync,target=/lab/supabase/functions/oneul-cloud-sync,readonly" \
  "$image" -ec '
    cd /lab
    deno fmt --no-config --check supabase/functions/oneul-cloud-sync ops/standby/cloud_test.mjs
    deno check --no-config --cached-only --node-modules-dir=none supabase/functions/oneul-cloud-sync/index.ts
    python3 -B ops/standby/test_cloud.py /usr/lib/postgresql/17/bin /usr/local/bin/deno
  '
