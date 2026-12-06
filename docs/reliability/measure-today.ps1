param([string] $Checkout = (Join-Path $PSScriptRoot '../..'))
$ErrorActionPreference = 'Stop'
$checkoutPath = (Resolve-Path -LiteralPath $Checkout).Path
$revision = git -C $checkoutPath rev-parse --short HEAD
$source = Get-Content -Encoding utf8 -Raw (Join-Path $checkoutPath 'backend/src/main/java/com/oneul/shareroom/today/TodayService.java')
$options = [System.Text.RegularExpressions.RegexOptions]::Singleline
$select = [regex]::Match($source, 'String SELECT_PERSONAL_TASK = """(.*?)"""', $options)
$due = [regex]::Match($source, 'String TASK_DUE = "([^"]+)"')
$where = [regex]::Match($source, 'var unplanned = jdbc.query\(SELECT_PERSONAL_TASK \+ """(.*?)"""', $options)
if (!$select.Success -or !$due.Success -or !$where.Success) { throw 'TodayService SQL extraction failed' }
$query = $select.Groups[1].Value.Replace('%s', $due.Groups[1].Value) + $where.Groups[1].Value
$migrations = Get-ChildItem (Join-Path $checkoutPath 'backend/src/main/resources/db/migration') -Filter 'V*__*.sql' |
    Sort-Object { [int]($_.BaseName.Split('_')[0].Substring(1)) }
$parts = @(foreach ($file in $migrations) { Get-Content -Encoding utf8 -Raw -LiteralPath $file.FullName })
foreach ($rows in 100, 10000) {
    $owner = "md5('owner-$rows')::uuid"
    $parts += @"
INSERT INTO accounts(id,oidc_issuer,oidc_subject,display_name) VALUES($owner,'synthetic','owner-$rows','fixture');
INSERT INTO personal_tasks(id,owner_id,title,memo,created_at)
SELECT md5('baseline-$rows-' || n)::uuid, $owner, 'task ' || n, repeat('x',80),
       timestamptz '2026-01-01 00:00:00Z' + n * interval '1 second'
FROM generate_series(1,$rows) AS n;
"@
}
$parts += 'ANALYZE;'
foreach ($rows in 100, 10000) {
    $prepared = $query.Replace('?', "md5('owner-$rows')::uuid")
    foreach ($round in 0..3) {
        $parts += "\echo revision=$revision rows=$rows round=$round"
        $parts += "EXPLAIN (ANALYZE, BUFFERS, TIMING OFF) $prepared;"
    }
}
# PostgreSQL runs as a non-root user in a disposable, network-isolated container.
$bootstrap = 'set -eu; initdb -A trust -D /tmp/auditdb >/dev/null; pg_ctl -D /tmp/auditdb -l /tmp/pg.log -o "-k /tmp" -w start >/dev/null; psql -qX -v ON_ERROR_STOP=1 -h /tmp -d postgres'
$OutputEncoding = [System.Text.UTF8Encoding]::new($false)
($parts -join [Environment]::NewLine) | docker run --rm -i --pull=never --network none --user postgres --entrypoint bash postgres:17.12 -c $bootstrap
if ($LASTEXITCODE -ne 0) { throw "PostgreSQL measurement failed ($LASTEXITCODE)" }
