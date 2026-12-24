# 100명 동시 진입 검증

## 판정 기준

기존 세션 100개가 동시에 진입할 때 HTTP 600건의 p95가 300ms 미만인지 비교한다. 각 사용자는 내 정보, 오늘, 할 일, 친구 대화 기록, WebSocket 연결, 대화 증분, CSRF 토큰을 순서대로 요청한다. WebSocket 연결과 사용자별 전체 동선은 별도로 측정한다. 매 실행마다 10·30·50·100명 순으로 규모별 진입을 한 번씩 측정한다. 전후 각각 독립 실행한 세 p95의 중앙값, 최솟값과 최댓값, 목표 통과 횟수를 보고한다. 운영 응답 시간이나 신규 로그인 시간은 이 값으로 보장할 수 없다.

기준 코드는 `2b412b57`이다. 측정에 사용한 기존 로컬 체크아웃 `bf4350fb`는 Git 트리 `2cfd777a2bc55ef3f7dd19e238f1a76443550eed`가 같다. 비교 대상 두 버전은 모두 #283의 WebSocket 방식이다. 기존 폴링 비교용 `live.py`와 계측 선택 전의 실행 방식은 그대로 둔다.

## 재현

Java 25와 Gradle 오프라인 캐시, 로컬 Docker와 PostgreSQL 17.12 이미지가 필요하다. 기존 버전의 프런트엔드 빌드 결과를 두 실험에 공통으로 쓴다. 별도 부하 작업을 종료하고 새 PowerShell에서 실행한다. 두 백엔드 위치와 기존 프런트엔드 리소스 경로를 준비한다.

```powershell
$candidate = (Get-Location).Path
$baseline = (Resolve-Path '../live-traffic').Path
$traffic = Join-Path $candidate 'scripts/reliability/traffic'
$logs = New-Item -ItemType Directory -Force -Path (Join-Path $env:TEMP 'admission-latency')
$env:SHAREROOM_RELIABILITY = 'streams'
$env:SR_VARIANT = 'after'
$env:SR_ENTRY_TIMINGS = 'true'
foreach ($build in @('before', 'after1', 'before2', 'after2', 'before3', 'after3')) {
    $root = if ($build.StartsWith('before')) { $baseline } else { $candidate }
    Push-Location (Join-Path $root 'backend')
    try {
        .\gradlew.bat --offline --max-workers=2 --console=plain -I "$traffic/traffic.gradle" test --tests '*LiveTrafficTest' *> "$logs/$build.log"
        if ($LASTEXITCODE -ne 0) { throw "$build failed" }
    } finally { Pop-Location }
}
python -I -B "$traffic/admission.py" --series "$logs/before.log" "$logs/after1.log" `
    "$logs/before2.log" "$logs/after2.log" "$logs/before3.log" "$logs/after3.log" `
    "$baseline/frontend/dist/assets" > "$logs/admission-series.json"
python -I -B "$traffic/admission.py" "$logs/admission-series.json"
```

별도 회귀는 후보 버전의 `backend`에서 다음과 같이 실행한다.

```powershell
.\gradlew.bat --offline --max-workers=2 --console=plain -I "$traffic/traffic.gradle" test `
    --tests '*PilotAccessIntegrationTest' --tests '*SessionProfileIntegrationTest' `
    --tests '*OidcSessionIntegrationTest.isolatesFriendTeamAndMeetingChatIncludingRevocationAndRetries' `
    --tests '*OidcSessionIntegrationTest.synchronizesVersionedStageAndDropsConnectedMembersOnRevocation' `
    --tests '*OidcSessionIntegrationTest.*Session*' --tests '*OidcSessionIntegrationTest.*Task*' `
    --tests '*OidcSessionIntegrationTest.*Event*' --tests '*OidcSessionIntegrationTest.today*' `
    --tests '*OidcSessionIntegrationTest.cachedWriteToken*' --tests '*OidcSessionIntegrationTest.*Logout*' `
    --tests '*OidcSessionIntegrationTest.friendEntry*' --tests '*GoogleOidcConfigurationTest' `
    --tests '*ShareroomApplicationTest.*Session*'
```

대상 44건 통과, 실패·건너뜀 각 0건. 첫 후보에서 기존 JPA 업무 트랜잭션 안의 계정 이름 변경이 세션 저장과 함께 커밋되는 결함을 재현했다. 업무 변경은 롤백되고 세션 저장과 철회만 독립적으로 유지되도록 수정해 두 경로를 모두 검증했다. 다른 계정의 프로필 재사용 방지, 권한 있는 빈 팀 대화의 200 응답과 권한 철회 후 404 응답을 검사했다.

로컬 합성 DB 이름과 호스트, 합성 로그인 제공자 주소, Hikari 최대 4개를 점검한다. 계측을 선택한 경우에만 진입 전 합성 PostgreSQL 컨테이너의 문장 통계를 초기화한다. Hikari 사용·대기 수는 10ms마다 관측한 최댓값이다. 문장 통계는 진입 구간 전체를 집계하므로 같은 DB에 대한 백그라운드 작업이 일부 섞일 수 있다. 원본 로그는 공개하지 않는다. 집계 JSON에는 API별 p95(μs), SQL 호출·행·공유 버퍼 통계, 88개 구간별 전송량, 월간 추정치와 원본 로그의 SHA-256만 남긴다.

## 변경 범위와 한계

- 프로필은 현재 요청·인증 계정에 한해 재사용한다. 활성 계정과 삭제 대장을 요청마다 조회한다. 세션은 같은 4개 연결 풀과 기존 `REQUIRES_NEW` 전파 규칙을 쓴다. 활성 트랜잭션·동기화·연결 바인딩 중 하나라도 있으면 기존 JPA 매니저로 격리한다. 모두 없을 때 JDBC 매니저를 쓴다.
- 채팅 조회는 친구 관계 또는 팀 소속과 메시지를 한 SQL 문장의 스냅샷에서 확인한다. 권한 없음은 404, 허용된 빈 대화는 빈 목록이다.
- 오늘 일정과 준비물, 할 일과 미계획 목록을 한 문장에서 읽는다. 두 목록에 포함되는 준비물, 정렬, 미계획 다음 페이지와 서울 시간 경계를 유지한다.
- 월간 값은 100명 매일 3시간, 31일, 동일한 정적 리소스와 #280 고정 비용을 적용한 십진 GB 모델이다. 혼합은 채팅 30분·3회, 집중은 채팅 3시간·36회로 하루 14,400건이다. 알림 추가 조회는 집중에 읽지 않은 건수 조회를 더한다. 실청구량, 누적 DB 증가에 따른 백업 전송 증가, 별도 파일·AI·회의 미디어 비용은 여기서 판정하지 않는다.
