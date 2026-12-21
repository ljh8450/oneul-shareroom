# 서울 자정과 만료 판정 [#203](https://github.com/ljh8450/oneul-shareroom/issues/203)

2026-12-22에 격리한 PostgreSQL 17.12 V48, 모의 OIDC, Chrome, JDK 25, Node 24.22.3에서 검사했다. 실제 기기·호스트 시각은 변경하지 않았다. AI 제공자와 푸시 서비스에 요청하지 않았다.

## 서로 다른 시계

| 기준 | 제어 방법과 정밀도 | 확인 범위 |
|---|---|---|
| 서울 자정 T | `2028-02-29 00:00:00+09:00`, UTC `2028-02-28T15:00:00Z` | 윤일 시작과 24시간 미사용 초대 만료, 공지 예약 시각을 T에 맞춤 |
| Chrome | Playwright `setFixedTime`으로 두 탭의 `Date.now()`를 T−2초, T, T+2초에 고정. 밀리초. 공지 입력은 분 단위 | 브라우저와 서버의 차이는 −4초부터 +4초까지. 브라우저의 1µs 차이는 검사하지 않음 |
| 앱 | 주입한 Java `Clock.instant()`. Instant는 ns 단위, 초대·공지 비교는 µs 절삭 | 서울 날짜와 초대·공지·루틴, 개인 알림, AI 요청에 담긴 날짜 |
| PostgreSQL | 트랜잭션 시작 시각 D = `now()`를 트랜잭션 내내 유지. `timestamptz` µs 단위 | 앱 D±2초와 AI 임대·개인 예약의 상대 시각을 정확히 재현. 매 테스트 끝에 롤백 |
| 실시간 관측 | JVM `Instant.now()`로 DB 왕복 전후를 감싸고 `clock_timestamp()`와 `now()`를 같은 SQL에서 읽음 | 측정 구간만 관찰. JVM의 ns 표기가 물리적인 정확도를 뜻하지 않음 |

## Chrome과 서버의 조합

[브라우저 시나리오](../../scripts/reliability/clocks.mjs)에서 새 팀과 새 초대로 9개 조합을 실행하고 순서를 뒤집어 9개를 추가했다. 수정 전 같은 입력에서 서버가 T−2초여도 브라우저가 T 또는 T+2초이면 예약을 화면이 막았다. 18회 중 서버가 받을 수 있던 6회 가운데 4회가 이 경우였다. 또한 계정은 JVM의 실제 서울 날짜인 2026-12-22를, 오늘 화면 API는 주입한 2028-02-28 또는 29를 반환했다.

### 수정 후 정방향과 역순

각 칸은 **초대 수락 / 공지 예약**의 첫 HTTP 상태다. 두 순서가 같았다.

| 서버의 서울 시각 | 계정·오늘·팀 화면 날짜 | Chrome 2/28 23시 59분 58초 | Chrome 2/29 0시 정각 | Chrome 2/29 0시 0분 2초 |
|---|---|---|---|---|
| 2/28 23시 59분 58초 | 2028-02-28 | 200 / 202 | 200 / 202 | 200 / 202 |
| 2/29 0시 정각 | 2028-02-29 | 410 / 400 | 410 / 400 | 410 / 400 |
| 2/29 0시 0분 2초 | 2028-02-29 | 410 / 400 | 410 / 400 | 410 / 400 |

- 매번 초대 발급 때는 앱만 T−24시간으로 설정했다. 수락을 두 번씩 호출해도 성공 6개 팀의 멤버는 팀장 포함 2명씩이다. 만료된 12개 팀에는 팀장만 남았고 초대받은 계정의 팀 조회는 모두 404였다.
- 공지를 예약한 6개 팀에서 같은 키로 다시 요청해도 같은 예약 ID가 반환되고 내역은 각각 한 건이었다. 400인 12회에는 저장 0건, 편집 폼 복귀, 안내 문구와 제목·내용·대상·시간 보존을 확인했다. 그중 브라우저 정각 4회는 0시 1분으로 수정해 한 건씩 예약됐다.
- 브라우저가 어느 날짜를 가리켜도 날짜를 지정한 조회는 2월 29일을 유지했다. AI 입력의 서울 날짜는 별도 Java 시험 3건에서 서버 순서대로 2월 28일, 29일, 29일이었다.

### DB와 JVM의 전후 관측

수정 후 18회에서 `clock_timestamp() − now()`는 83~177µs였다. DB 시각에서 JVM 왕복 종료·시작 시각을 각각 뺀 구간의 전체 하한과 상한은 약 −34.3~+14.2ms였다. 예를 들어 브라우저와 앱을 T에 고정한 첫 사례의 실제 UTC는 2026-12-21, JVM 21:06:59.331547~21:06:59.334311, DB 트랜잭션 시작 21:06:59.334457, DB 관측 21:06:59.334596이었다. DB에서 윤일 자정에 직접 측정하지 않았다.

## 서버와 DB의 정각 시험

| 경계 | 직전 | 정각 | 직후 | 기준과 부작용 |
|---|---|---|---|---|
| B10 초대 24시간 | 200 | 410 | 410 | 앱 ±1µs, 매번 새 미사용 초대 |
| B17 예약 목표 시각 | 거절 | 거절 | 허용 | 목표값을 앱 현재 시각 기준 ±1µs로 이동. null은 즉시 처리. HTTP 상태는 위 브라우저 시험에서 검증 |
| B18 연속 응원 3초 | 409 | 허용 | 허용 | 앱 ±1µs, 새 키. 직후는 두 번째 성공에서 3초+1µs |
| B19 하트 반응 30일 | 허용 | 404 | 404 | 앱 ±1µs |
| B20 개인 알림 예정 | 후보 0 | 후보 1 | 후보 1 | 앱 ±2초 정·역순. 직전과 정각은 ±1µs 사례로도 확인 |
| B20 예정+1시간 | 전송 승인 | 거절 | 거절 | 만료 3초 전 선점. 앱만 D−2초, D, D+2초로 변경. 전송 승인 재시도와 재선점 모두 거절. 승인된 건만 모의 완료 |
| B30 AI 임대 3분 | 이전 작업 유지 | 이전 작업 유지 | 미전송만 새 선점 | DB 트랜잭션 시작 D에서 임대 나이를 178·180·182초로 재현. 미전송은 ±1µs도 확인 |

[B04 날짜 경계](../../backend/src/test/java/com/oneul/shareroom/auth/AdmissionAndBoundaryTest.java)에서 `0000-01-01`과 `2027-02-29`는 400, `2028-02-29`와 `2028-03-01`은 200이었다.

[AI·개인 알림 시험](../../backend/src/test/java/com/oneul/shareroom/ai/application/ClockBoundaryIntegrationTest.java)에서 AI는 앱 편차 3개 × DB 임대 나이 3개 × 전송 시작 표시 2개 × 순서 2개로 총 36개 작업을 검사했다. 182초의 미전송은 새 토큰만 확정했다. 전송을 시작한 경우 `PROVIDER_UNKNOWN`을 보존하고 다시 선점하지 않았다. 이전 토큰의 뒤늦은 완료는 어느 쪽에도 반영되지 않았다. 각 트랜잭션의 6개 작업에서 전송 시작 원장은 매번 3개, 실제 외부 호출은 0건이었다.

## E06 서울 자정과 재기동

| 실행 | 제어 시각 | 관측 |
|---|---|---|
| [동시 요청](../../backend/src/test/java/com/oneul/shareroom/auth/OidcSessionIntegrationTest.java) | T−2초 → T → T+2초 | 윤일 항목 0개에서 두 세션의 동시 요청과 준비 작업을 거쳐 같은 항목 1개 반환. 9시 활성 예약 1개 |
| 같은 JVM | 건너뛰기 후 T+120초 | 다시 준비해도 `SKIPPED` 유지, 활성 예약 0개 |
| [별도 프로세스](../../backend/src/test/java/com/oneul/shareroom/today/application/RoutineClockRestartTest.java) | 첫 JVM T | 두 계정에 기기 각 1대. 기본 루틴 미준비와 직접 고른 루틴 건너뛰기를 저장하고 정상 종료 |
| 같은 DB, 새 JVM | T+120초 | 준비 작업을 반복해도 기본 루틴 1개와 자정 기한의 후보 1개. 다른 계정의 선택·건너뛰기 유지. 모의 성공 처리 후 같은 기기 재선점 불가, 전달 이력 1개 |

재기동 시각은 주입했다. 새 JVM의 작업 메서드를 직접 실행했다. 실제 2분 대기, 비정상 종료 및 외부 푸시 수신은 검사하지 않았다.

## 재현과 한계

선택 JUnit **23건 통과, 실패·오류·건너뜀 0건**. Chrome 18개 조합은 그중 OIDC 시나리오 1건 안에 포함된다. 별도 Gradle 빌드 디렉터리에서 실행한 결과다. 아래는 기본 빌드 디렉터리를 쓰는 재현 명령이다. 의존성 캐시와 Chrome, playwright-core, 로컬 Testcontainers 이미지가 필요하다.

~~~powershell
Set-Location frontend
npm.cmd run build
Set-Location ../backend
$env:SHAREROOM_CLOCK_SMOKE='1'
$env:SHAREROOM_TEAM_BROWSER_SMOKE=(Resolve-Path ../scripts/team-browser-smoke.mjs).Path
$env:SHAREROOM_PLAYWRIGHT_MODULE='C:/path/to/playwright-core/index.mjs'
$env:SHAREROOM_DEVICE_DIST=(Resolve-Path ../frontend/dist).Path
./gradlew.bat --offline test --rerun-tasks `
  --tests '*ClockBoundaryIntegrationTest' `
  --tests '*OidcSessionIntegrationTest.midnightDefaultSurvivesConcurrentSessionsAndScheduler' `
  --tests '*OidcSessionIntegrationTest.b10B17B23UseServerTimeAtTheExactExpiry' `
  --tests '*OidcSessionIntegrationTest.b15B18AndB19CheckPagingCooldownAndReactions' `
  --tests '*AdmissionAndBoundaryTest.plannerAndCalendarLimitsAndReplays' `
  --tests '*ReminderWorkerIntegrationTest.personalWindowIncludesDueTimeButExcludesTheExactExpiryAndBatchesAtTwenty' `
  --tests '*AiReliabilityTest.leaseIsStrictlyOlderThanThreeMinutesAndOldAttemptCannotWrite' `
  --tests '*OidcSessionIntegrationTest.runsTeamAcceptanceInChromeWithMockOidcAndPostgres' `
  --tests '*RoutineClockRestartTest'
~~~

실행 로그의 `CLOCK_GRID`는 순서, 서버와 브라우저의 T 대비 초, 계정 날짜, 정정 전 예약 건수, 시계 표본을 남긴다. 순서 검증은 서로 독립된 초대와 작업으로 했다. 이미 만료를 판정한 동일 링크에서 서버 시계 자체가 과거로 돌아가는 경우는 미검증이다. 두 조합 시험에서 앱·브라우저 또는 앱·DB를 제어했다. 모든 시계를 동시에 고정한 3차원 조합, 운영 환경의 NTP 동기화와 실제 장애 시의 편차는 확인하지 않았다.
