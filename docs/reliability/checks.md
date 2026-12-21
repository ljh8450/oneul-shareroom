# 검증 순서와 실패 판정

## 모든 PR

[워크플로우](../../.github/workflows/pr-checks.yml)는 JDK 25, Docker, PostgreSQL 17.12, Python 3, Node 24.22.3에서 실행한다. 아래는 저장소 루트에서 시작하는 셸 예시다.

```sh
(cd backend && ./gradlew --no-daemon --console=plain test bootJar)
python3 -B scripts/reliability/verify-results.py backend/build/test-results/test
python3 -B scripts/reliability/test-results.py
(cd frontend && npm ci && npm run build)
node --test scripts/field-value.test.mjs scripts/ai-review.test.mjs scripts/retry-storage.test.mjs scripts/reliability/qualify.test.mjs scripts/meeting-call.test.mjs
(cd scripts/openapi && npm ci --ignore-scripts && npm run check)
```

- JUnit의 필수 목록에는 실제 PostgreSQL의 소형 적재·재적재, 요청 경합과 접근 권한, AI 전송·재시도, 파일·알림·버전 호환이 들어 있다. [판정 코드](../../scripts/reliability/verify-results.py)에서 목록을 관리한다. 전체 실패와 필수 사례의 중복·누락·제외를 검사한다. 선택 시험이 건너뛰어져도 필수 항목의 성공 건수에 더하지 않는다.
- 앱 연결 풀 4개와 별도 관찰 연결 1개를 쓴다. 대기자 1명 때 2회, 2명 때 2회, 3명 때 1회 잠금 관찰과 연결 종료를 검사한다. 정각을 맞추지 못한 경우에는 해당 JUnit 검증이 실패한다. [경계·엣지 표](coverage.md)의 일부는 아래 별도 시험으로만 확인한다.
- 기준 커밋 b05c385에서는 풀 안에서 대기자를 관찰할 때 시간 초과가 발생했다. 첫 확장 실행에서 초대 만료 직전 시험이 실제 시간 진행에 따라 실패해 제어 시각과 ±2초 입력으로 바꾸었다. B14는 공백 정규화와 글자 수 초과를 서로 다른 입력으로 분리했다. Chrome에서 세션 변경 전 대기 중인 요청과 화면 저장 완료를 기다리도록 수정했다. 재검증 전후의 판정을 따로 보존한다.

첫 PR 검사 [50897017430](https://github.com/ljh8450/oneul-shareroom/actions/runs/50897017430)에서는 로컬 환경 변수에만 있던 Hikari 최대 4개 조건이 빠져 경합 시험 두 건이 실패했다. 테스트 구성에 직접 고정한 뒤 환경 변수를 제거하고 같은 두 건을 재검증했다. B16 통합 시험에서는 전체 팀에 작성자가 포함되는 규칙을 누락했다. 수신 인원을 임의로 고정하지 않고 전체 활성 멤버의 ID와 실제 수신자 ID를 비교했다.

경계 B01~B36은 JUnit 검증 단위와 연결한다. 미디어 13개와 시각 15개는 인자별로 발생한 실행 이름까지 대조한다. 한 그룹에서 누락된 필수 사례가 있으면 해당 그룹을 미실행으로, 실패가 있으면 실패로 기록한다. 출력의 커밋은 GitHub가 PR에서 실제로 시험한 임시 병합본의 SHA이며 PR 브랜치의 SHA와 다를 수 있다. 브라우저 정·역순 조합 18개와 별도 JVM 기동은 [시각 검증](clocks.md)에서 따로 실행한다.

## 정기 검사와 출시 전 확인

[정기 워크플로우](../../.github/workflows/reliability-sanity.yml)는 매일 UTC 19시 23분과 수동 실행을 지원한다. `SHAREROOM_RELIABILITY=sanity`로 일상 데이터와 100개 행동을 검사하고, 별도 `--mode sanity` 검증으로 경로 구성, 응답 표본, 미완료를 확인한다. 시간당 처리량이나 실제 사용자의 허용치를 뜻하지 않는다. [부하 도구](../../scripts/reliability/README.md)의 장시간·누적·복원 명령을 별도 실행한다.

- 출시 전 확장 검사는 아래 환경 변수를 같은 셸에서 설정한 뒤 backend에서 `./gradlew test bootJar --rerun-tasks`를 실행한다. 정기 검증 및 브라우저와 분리한다.
- Chrome은 frontend 빌드 뒤 `SHAREROOM_TEAM_BROWSER_SMOKE`에 scripts/team-browser-smoke.mjs의 절대 경로, `SHAREROOM_PLAYWRIGHT_MODULE`에 playwright-core/index.mjs의 절대 경로, `SHAREROOM_BROWSER_OUTPUT`에 별도 결과 폴더를 지정한다. `SHAREROOM_PLANNER_BROWSER_SMOKE=1 SHAREROOM_AI_BROWSER_SMOKE=1 SHAREROOM_BILLING_BROWSER_SMOKE=1` 묶음과 `SHAREROOM_REENTRY_SMOKE=1`, `SHAREROOM_DEVICE_SMOKE=1`을 각각 별도 프로세스에서 실행한다. 필터는 `./gradlew test --rerun-tasks --tests '*runsTeamAcceptanceInChromeWithMockOidcAndPostgres'`다. 모의 인증과 가상 장치를 사용한다.
- 실제 iPhone, 통화 상대 기기와 유료 공급자, 운영 장애 복구는 해당 담당자의 별도 인수 기록을 남긴다. 새 제한의 차단 전환과 부하 상향도 별도다.

```sh
export SHAREROOM_DB_POOL_SIZE=4 SPRING_DATASOURCE_HIKARI_MAXIMUMPOOLSIZE=4
export SHAREROOM_RECOVERY_DRILL=1 SHAREROOM_TODAY_PAGES=1 SHAREROOM_TEAM_CONTENTION=1
export SHAREROOM_PUSH_COMPARISON=1 SHAREROOM_EXPORT_COMPARISON=1 SHAREROOM_BASELINE=1
export SHAREROOM_QUERY_PLANS=1 SHAREROOM_BILLING_COMPARISON=1 SHAREROOM_SCHEDULER_DRILL=1
export SHAREROOM_COLLECTOR_DRILL=1 SHAREROOM_METRICS_DRILL=1
```

## 외부 감시기는 별도 배포

| 대상 | 소스 또는 기록 | 확인 범위 |
| --- | --- | --- |
| 변경 전 운영 앱 | c5bb1e29554c07687e5bf8556bd2786a676895d1 · dep-dckonrmc6qcc73ddqrpg | oneul-shareroom.onrender.com · 앱 저장소의 ops/pilot-health 코드는 파일럿 호스트를 가리킴 |
| 별도 감시기 | 69f884f3ef2fb5cc3a43b12df3feff1c5221ff5d · b1ec0044-aa79-4a24-9b07-661267ca38ba | 운영 /actuator/health · 10분 간격 · 12월 12일 전환 기록의 실제 실행과 이번 모의 검사를 구분 |

별도 감시기 커밋이 있는 로컬 저장소에서 Node 24로 `node scripts/reliability/monitor-check.mjs`를 실행한다. 이 커밋이 없는 얕은 체크아웃은 검사 불가다. 파일럿 코드를 운영 감시기로 자동 배포하지 않는다. 운영 변경 전에는 대상, 커밋, 배포 ID, 최근 실행과 통지 도착을 각각 확인한다.

오프라인 모의 검사에서 예약 누락 시 연속 횟수를 끊고 연속 실패 두 번과 연속 정상 두 번을 한 사건으로 연결했다. 등록 응답 유실 후 중복을 대조했다. 이번 작업에서 감시기를 새로 배포하거나 실제 담당자에게 발송하지 않았다. 현재 통지 수신과 예약의 실시간 가동 여부는 미실행이다.
