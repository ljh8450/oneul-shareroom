# 오늘 화면을 열 때의 루틴 및 회고 조회

[#295](https://github.com/ljh8450/oneul-shareroom/issues/295) · [진입 #284](https://github.com/ljh8450/oneul-shareroom/issues/284) · [100명 사용 시나리오](session-wire.md) · [OpenAPI](../../../docs/initial/develop/openapi.yaml)

## 변경과 대체 경로

오늘 화면의 루틴은 기존 두 조회 결과를 모두 기다린 후 표시했다. 이제 `GET /api/planner/days/{day}/routine?includeTemplates=1` 한 건에 양식 목록과 선택한 루틴을 싣는다. 같은 소유자와 날짜의 두 목록은 SQL 한 건에서 분리해 읽는다. 기존 필드, 양식의 제목·ID 순서, 항목의 위치·ID 순서와 이전 메모를 보존한다. 날짜만 묻는 기존 요청은 이전과 같은 응답을 받는다. 새 클라이언트가 이전 서버에서 유효한 일자 응답을 받았을 때 양식 필드가 없으면 목록을 한 번 더 읽는다. 값이 빈 목록일 때나 오류가 났을 때는 자동 재호출하지 않는다.

두 요청 모두 예상 계정이 현재 세션과 일치해야 한다. 날짜·계정이 바뀌면 이전 요청을 취소하고 편집값을 초기화한다. 초기 기본 루틴 생성은 편집이 가능할 때만 별도 PUT을 사용한다. 주간 통계는 읽기 SQL 한 건의 스냅샷을 사용한다. 이전처럼 회고를 저장할 때 일정의 소유자·버전과 이동 이력을 검사한다. 읽을 때는 그날의 미완료 할 일만 조회한 다음 이미 이동한 항목을 제외한다. 회고와 이동 이력, 후보를 함께 읽는 동안 REPEATABLE READ를 유지한다.

## 로컬 검증

JDK 25, PostgreSQL 17.12 Testcontainers, Node 24, Chrome. 프런트 의존성을 설치하고 빌드한 후 저장소 루트에서 실행한다. 환경변수 SHAREROOM_PLAYWRIGHT_MODULE은 로컬 Playwright Core의 진입 파일 경로다. 모의 응답만 쓴다.

```powershell
node scripts/reliability/traffic/entry-smoke.mjs
node scripts/reliability/traffic/routine-entry-smoke.mjs
```

OAuth 모의 로그인과 실제 격리 DB는 [DesktopTrafficTest](java/DesktopTrafficTest.java)에서 확인한다. 100명에게 미계획 할 일을 12건씩 둔다. 새 사용자는 양식이 없어 기본값을 만드는 쓰기는 없다. 모든 경로는 HTTP 성공을 확인하며 루틴 새 필드가 배열인지도 검사한다. 양식·이력·권한은 OidcSessionIntegrationTest, 서울 자정과 이동·삭제·정렬은 ReflectionCandidatesTest에서 따로 검증한다.

다음 명령은 [이전 버전](https://github.com/ljh8450/oneul-shareroom/commit/0944653dca64800cf59b4eae79ef4d9306c0f939)과 변경본의 저장소 루트에서 실행한다. 두 버전 모두 아래 lab에 같은 변경본 시험 폴더를 지정한다.

```powershell
$lab = (Resolve-Path '../today-entry/scripts/reliability/traffic').Path
$env:SHAREROOM_RELIABILITY='streams'
$env:SR_FILES='one'
$env:SR_ROUTINE='combined' # 이전 버전에서는 split
Push-Location backend
try {
    .\gradlew.bat --offline --max-workers=2 --console=plain -I "$lab/traffic.gradle" test --tests '*DesktopTrafficTest'
} finally { Pop-Location }
```

기본 모드는 이전 실험을 재현한다. 새 비교는 첫 예열을 제외하고 10·30·50·100명 동시, 100명 1초 및 5초 분산을 각각 3번 측정한다. 1인당 /api/me 이후 추가 조회를 3개까지 겹쳐 보낸다. 각 회차 p95 세 건의 중앙값과 통과 횟수를 함께 본다. 화면 시간은 사람별 첫 조회 시작부터 마지막 응답을 받을 때까지이며 화면 표시 시점과 다르다. 연결 대기 수는 10ms마다 표본을 읽은 최댓값이다. PG 명령은 측정용 질의를 제외한 pg_stat_statements 합계로 풀과 세션 명령을 포함한다. 전송량은 응답 본문, 헤더 근사, PG 소켓 양방향의 구간 합계다. 인증 준비, 외부 통신 및 TLS 추가 비용은 제외했다. 실제 Render·Supabase 사용량이나 운영 지연을 보장하지 않는다.
