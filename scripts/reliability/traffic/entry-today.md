# 오늘 첫 진입의 계정·일정 요청 비교

[#287](https://github.com/ljh8450/oneul-shareroom/issues/287)의 측정 구간은 이미 로그인된 사용자가 새 문서에서 계정을 확인하고 서울 기준 오늘의 첫 목록을 받는 시점까지다. [600건 진입 스트레스](admission.md), 브라우저 첫 화면 표시 시간, 신규 로그인은 별도 지표다.

## 변경과 안전 조건

- 해시가 없는 `/`와 `/today` 최초 로드에서만 `GET /api/me`에 `X-Include-Today: 1`을 붙인다. 일반 조회와 묶음 조회 모두 `Vary: X-Include-Today`, `Cache-Control: private, no-store`를 반환한다. 기존 허용 목록·활성 계정·삭제 대장 확인을 거친 계정 ID로만 오늘의 20개 미계획 항목과 다음 커서를 읽는다. 프로필의 서울 날짜는 이 일정과 일치시킨다.
- 화면은 응답의 계정·조회자·날짜·시간대와 목록 형태를 확인하고 해당 계정의 최초 읽기에서만 결과를 사용한다. 5초가 지나면 다시 조회한다. 경로가 달라졌거나 세션을 재확인하면 이전 전달값을 사용하지 않는다. 계정 전환, 로그아웃, 취소, 재접속 뒤에는 방금 확인한 계정의 자료를 읽는다. 기존 친구 진입과 쓰기용 CSRF 경로는 유지한다.
- 이전 서버가 일반 계정을 반환하면 원래의 `/api/today?pagedUnplanned=true`를 호출한다. 묶음 요청에서 5xx가 발생하면 계정만 한 번 재확인해 다른 화면도 사용할 수 있게 한다. 이 경우 핵심 요청은 3회가 될 수 있다. 거부·형식 오류·취소를 이런 재시도 대상으로 삼지 않는다.

## 2026년 12월 25일 로컬 측정

Java 25, Docker PostgreSQL 17.12, Hikari 4개 연결, 합성 OIDC, 사용자 100명 각자 미계획 할 일 12개를 사용했다. 같은 후보 빌드에서 이전 공개 API와 선택 헤더를 번갈아 호출했다. 각각 한 차례 예열 후 각 6회, 순서는 AB·BA를 세 번 반복했다. 매회 100개 세션을 동시에 시작하고 모든 계정과 각자의 일정 내용이 기준 조회와 일치하는지 확인했다. 한 JVM에서 예열된 세션을 사용했으므로 새 인스턴스의 기동 시간과 캐시 초기 비용은 반영하지 않았다.

| 항목 | 기존 두 요청 | 묶음 한 요청 |
|---|---:|---:|
| 100명당 HTTP 요청 | 200 | 100 |
| 계정 확인 시작부터 일정 JSON 해석까지 p95, ms | 654.606 (616.351~932.020) | 351.090 (337.533~456.908) |
| 개별 HTTP p95, ms | 376.066 (338.181~564.869) | 350.973 (337.428~456.707) |
| 동선 p95 300ms 미만 | 0/6 | 0/6 |
| DB 호출 | 1,500 | 800 |
| 세션 조회·수정 | 400·200 | 200·100 |
| DB → 앱, B | 506,900 | 324,900 |
| 앱 → DB, B | 154,256.5 | 99,000.5 |
| HTTP 응답 본문, B | 251,300 | 258,000 |

표는 여섯 번의 중앙값이다. 괄호는 실행별 p95의 최솟값~최댓값이다. 동선 p95는 46.4%, DB 응답량은 35.9% 감소했다. 묶음 응답에 조회자와 구조를 추가해 HTTP 본문은 100명 기준 6,700B 늘었다. 매일 100명씩 한 달 31일에 한 번씩 진입하는 조건에서 DB 응답 절감 추정치는 약 5.64MB다. HTTP 헤더·TLS·실제 과금량은 제외했다. **300ms 목표는 미달했다.**

Chrome의 합성 첫 진입에서는 계정과 일정 외에도 배지·라이브 무대·루틴 템플릿·일일 루틴·회고·주간 통계·AI·파일 조회가 관찰됐다. 이런 별도 조회, 브라우저 렌더링과 클릭, 연결 복원은 위 부하 측정에 합산하지 않았다. 실제 전체 화면 시간은 따로 확인해야 한다.

## 검증 및 재현

로컬 Gradle 회귀 15건과 부하 시험 1건, Node 쓰기 토큰 3건, 요청을 가로채 합성 응답만 돌려준 Chrome 11개 경로가 통과했다. 서버는 서울 자정·페이지 커서·계정 간 격리·삭제·만료를 확인했다. Chrome은 새·이전 서버, 계정 전환과 지연 응답, 401, 오프라인 복귀, 조회자 불일치, 503 복구, 루트·해시·친구 경로를 확인했다.

루트에서 PowerShell로 실행한다. 사전에 Java 25, Gradle 오프라인 캐시, 로컬 컨테이너 이미지, 프런트엔드 의존성, Chrome과 Playwright가 필요하다. 운영 환경 설정이 없는 셸에서만 실행한다.

```powershell
$traffic = Join-Path (Get-Location) 'scripts/reliability/traffic'
$out = New-Item -ItemType Directory -Force -Path (Join-Path $env:TEMP 'today-entry')
$env:SHAREROOM_RELIABILITY = 'streams'
Push-Location backend
try {
    .\gradlew.bat --offline --max-workers=2 --console=plain -I "$traffic/traffic.gradle" test `
      --tests '*PilotAccessIntegrationTest' --tests '*SessionProfileIntegrationTest' `
      --tests '*OidcSessionIntegrationTest.today*' --tests '*OidcSessionIntegrationTest.friendEntry*' `
      --tests '*OidcSessionIntegrationTest.cachedWriteToken*' `
      --tests '*OidcSessionIntegrationTest.requiresLoginAndRejectsExpiredSessions' `
      --tests '*OidcSessionIntegrationTest.rejectsInvalidCsrfWithoutLosingTheSessionAndDeletesItOnValidLogout' `
      --tests '*OidcSessionIntegrationTest.pagesUnplannedTasks*' --tests '*TodayEntryTrafficTest' *> "$out/entry-run.log"
    if ($LASTEXITCODE -ne 0) { throw 'Entry suite failed' }
} finally { Pop-Location }
python -I -B "$traffic/entry-cost.py" "$out/entry-run.log" > "$out/entry-cost.json"
python -I -B "$traffic/entry-cost.py" "$out/entry-cost.json"
npm.cmd --prefix frontend run build
node --test scripts/write-binding.test.mjs
$env:SHAREROOM_PLAYWRIGHT_MODULE = '../issue-07-browser/node_modules/playwright-core/index.mjs'
node "$traffic/entry-smoke.mjs" > "$out/browser.jsonl"
```

외부 공유 자료는 집계 JSON과 합성 브라우저 경로에 한정한다. 로컬 Gradle 원본 로그는 공개하지 않는다.

## 1초 분산 진입 비교

일일 활성 사용자 100명은 하루 동안 서비스를 쓴 서로 다른 사용자 수다. 100명이 같은 순간에 접속한다는 조건은 별도로 시험했다. 이번 추가 실험은 100명의 예정 출발 시각을 0·10·…·990ms로 나눈 집중 유입 시나리오다. 하루 평균 트래픽을 예측하지는 않는다.

기본 시험의 데이터, 두 API 경로, 4개 연결, 예열과 6쌍의 교대 순서를 유지한다. 모든 가상 사용자가 대기한 뒤 공통 시작점으로부터 각자 배정한 시각에 출발한다. 앞 사용자의 응답을 기다리지 않는다. 실제 출발부터 측정한 동선 외에 예정 시각부터 JSON 해석까지의 동선도 측정한다. 두 번째 값에는 부하 생성기에서 시작이 지연된 시간도 들어간다. 1초에 걸친 유입 자체를 개별 사용자의 응답 시간에 더하지 않는다.

| 2026년 12월 25일 로컬 분산 시험 | 기존 두 요청 | 묶음 한 요청 |
|---|---:|---:|
| 실제 출발 폭, ms | 991.187 (990.141~991.984) | 990.713 (990.419~990.864) |
| 예정 대비 출발 지연 p95, ms | 1.919 (1.642~2.121) | 1.879 (1.731~1.993) |
| 실제 출발부터 동선 p95, ms | 33.429 (22.462~109.856) | 16.690 (10.231~22.584) |
| 예정 시각부터 동선 p95, ms | 34.377 (22.910~110.130) | 17.730 (10.810~25.399) |
| 개별 HTTP p95, ms | 17.296 (11.464~60.384) | 16.544 (10.097~22.237) |
| 실제·예정 기준 동선 p95 모두 300ms 미만 | 6/6 | 6/6 |
| DB → 앱 중앙값, B | 506,955.5 | 324,937 |
| 앱 → DB 중앙값, B | 154,379.5 | 99,018 |

시간은 여섯 실행의 중앙값과 최솟값~최댓값이다. 분산 유입에서 묶음 요청의 동선 p95 중앙값은 약 50.1% 감소했다. 두 방식 모두 이 조건에서는 목표를 충족했다. 같은 인원이 동시에 출발한 기본 시험은 두 방식 모두 0/6회였다. 이 결과만으로 100명의 일일 사용량, 전체 화면 성능이나 운영 지연을 보장할 수 없다.

앞의 PowerShell 환경에서 다음 명령을 추가로 실행한다. 선택 변수를 설정하지 않거나 0으로 두면 기본 동시 진입이다. 분산 실험의 추가 필드가 있는 행과 기본 실험의 행을 섞으면 집계 검증이 실패한다.

```powershell
$env:SR_DAY_SPREAD_MS = '1000'
Push-Location backend
try {
    .\gradlew.bat --offline --max-workers=2 --console=plain -I "$traffic/traffic.gradle" test `
        --tests '*TodayEntryTrafficTest' *> "$out/entry-spread.log"
    if ($LASTEXITCODE -ne 0) { throw 'Spread test failed' }
} finally {
    Pop-Location
    Remove-Item Env:SR_DAY_SPREAD_MS
}
python -I -B "$traffic/entry-cost.py" "$out/entry-spread.log" > "$out/entry-spread.json"
python -I -B "$traffic/entry-cost.py" "$out/entry-spread.json"
```
