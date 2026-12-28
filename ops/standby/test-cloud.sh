#!/usr/bin/env bash
# Synthetic credentials are created after networking is disabled. No project settings mounted.
set +x
set -euo pipefail
cd "$(dirname "$0")/../.."
mounts=()
args=()
month=0
if [[ ${1:-} == --month ]]; then
  month=1
  shift
fi
if [[ $# == 1 && "$1" == --service ]]; then
  test -x "${JAVA_HOME:?Specify JDK 25}/bin/javac"
  (cd backend && ./gradlew --no-daemon --console=plain bootJar)
  jars=(backend/build/libs/*-SNAPSHOT.jar)
  test "${#jars[@]}" == 1 && test -f "${jars[0]}" || exit 2
  mounts+=(--mount "type=bind,source=$JAVA_HOME,target=/jdk,readonly")
  mounts+=(--mount "type=bind,source=$PWD/${jars[0]},target=/boot.jar,readonly")
  args+=(/jdk/bin/java /boot.jar)
elif [[ $# != 0 ]]; then
  exit 2
fi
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
  --env "LAB_MONTH=$month" \
  "${mounts[@]}" \
  --mount "type=bind,source=$PWD/ops/standby,target=/lab/ops/standby,readonly" \
  --mount "type=bind,source=$PWD/backend/src/main/resources/db/migration,target=/lab/backend/src/main/resources/db/migration,readonly" \
  --mount "type=bind,source=$PWD/supabase/functions/oneul-cloud-sync,target=/lab/supabase/functions/oneul-cloud-sync,readonly" \
  "$image" -ec '
    cd /lab
    deno fmt --no-config --check supabase/functions/oneul-cloud-sync ops/standby/cloud_test.mjs ops/standby/test_monitor.mjs
    deno test --no-config --cached-only ops/standby/test_monitor.mjs
    deno check --no-config --cached-only --node-modules-dir=none supabase/functions/oneul-cloud-sync/index.ts
    python3 -B ops/standby/test_cloud.py /usr/lib/postgresql/17/bin /usr/local/bin/deno "$@"
    python3 -B ops/standby/test_cloud_segments.py /usr/lib/postgresql/17/bin /usr/local/bin/deno "$@"
    python3 -B ops/standby/test_cloud_files.py /usr/lib/postgresql/17/bin /usr/local/bin/deno
    python3 -B ops/standby/test_cloud_study.py /usr/lib/postgresql/17/bin /usr/local/bin/deno
    python3 -B ops/standby/test_cloud_goals.py /usr/lib/postgresql/17/bin /usr/local/bin/deno
    python3 -B ops/standby/test_study_segments.py /usr/lib/postgresql/17/bin /usr/local/bin/deno
    python3 -B ops/standby/test_pc_study.py /usr/lib/postgresql/17/bin
    python3 -B ops/standby/test_pc_series.py /usr/lib/postgresql/17/bin
    if [[ $LAB_MONTH == 1 ]]; then
      python3 -B ops/standby/test_segment_month.py /usr/lib/postgresql/17/bin /usr/local/bin/deno "$@"
    fi
  ' lab "${args[@]}"
