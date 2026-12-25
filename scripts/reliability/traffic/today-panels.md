# 오늘 첫 화면 통합 조회와 100명 진입 실험

[#303](https://github.com/ljh8450/oneul-shareroom/issues/303) · [상위 용량 목표 #282](https://github.com/ljh8450/oneul-shareroom/issues/282) · [동시 진입 #284](https://github.com/ljh8450/oneul-shareroom/issues/284)

## 경계

1. 로그인 상태에서 데스크톱으로 오늘 화면에 진입한다. `X-Include-Today: 1`을 보낸 `GET /api/me`에서 계정과 첫 일정을 먼저 받는다. 응답이 `X-Today-Panels: 1`로 지원을 표시하면 같은 계정의 오늘 날짜로 보조 조회를 시작한다. 첫 화면의 해당 조회는 9건에서 2건이다. 로그인 과정, 별도 팀 정보, 루틴 최초 설치와 후속 조작은 별도다.
2. `GET /api/today/panels`에서 알림 수, 진행 중 발표, 루틴과 목록, 회고 후보, 주간 통계, AI 대상과 작업, 개인 파일 첫 페이지를 읽는다. 세션의 활성 사용자와 헤더를 대조한다. 사용자와 날짜는 서버가 확인한다. 저장된 회고는 같은 연결에서 이동 식별자와 공개 가능한 제목을 두 번 더 읽는다.
3. 각 기능의 단독 조회와 같은 SQL·바인딩·결과 변환을 사용한다. 읽기 전용 REPEATABLE READ 트랜잭션 안에서 pgJDBC에 고정 SELECT 9건과 바인딩을 한꺼번에 넘기고 모든 결과 집합이 있어야 응답한다. HTTP 1건은 DB 1문장 또는 전체 처리의 네트워크 왕복 1회와 다른 단위다. 운영 풀러를 경유하는 속도와 호환성은 별도 확인 대상이다.
4. 브라우저는 한 번의 진입에만 공유한다. 구 서버와 모바일에서는 개별 경로를 사용한다. 404·5xx는 필요한 패널을 개별 조회한다. 계정·날짜 불일치와 인증·권한 오류 및 429에서 우회 요청을 보내지 않는다. 첫 조회가 취소되면 복귀 시 세션 확인 후 중단된 AI 목록을 다시 읽는다. 수동 변경과 기본 루틴 설치에는 기존 쓰기 경로와 CSRF 검사를 사용한다.

## 로컬 재현

JDK 25, Docker의 PostgreSQL 17.12 및 로컬 Gradle 의존성, Node 24, Chrome, Playwright Core를 사용한다. 운영 연결 설정이 없는 별도 작업 트리 두 개를 준비한다. 기준은 `a21dfec04418d1ea9642bcf0746c9610360276e9`이고 비교 대상은 이 변경이다. 두 버전에서 후보의 동일한 실험 코드를 사용한다.

```powershell
# 후보 루트에서 먼저 실행한다.
$lab = (Resolve-Path scripts/reliability/traffic/traffic.gradle).Path
npm.cmd --prefix frontend ci --offline
npm.cmd --prefix frontend run build
$env:SHAREROOM_PLAYWRIGHT_MODULE = (Resolve-Path '경로/playwright-core/index.mjs').Path
node scripts/reliability/traffic/today-panels-smoke.mjs
node scripts/reliability/traffic/entry-smoke.mjs
node scripts/reliability/traffic/routine-entry-smoke.mjs
node scripts/reliability/traffic/files-entry-smoke.mjs
Set-Location backend
.\gradlew.bat --offline --max-workers=2 test --tests '*OidcSessionIntegrationTest.todayPanels*'
# 기준과 후보의 backend에서 각각 실행한다. $lab은 후보의 절대 경로를 유지한다.
$env:SHAREROOM_RELIABILITY = 'streams'
$env:SR_FILES = 'one'
$env:SR_ROUTINE = 'panels' # 기준은 combined
.\gradlew.bat --offline --max-workers=2 --console=plain -I $lab test --tests '*DesktopTrafficTest'
```

로컬 DB와 합성 로그인만 허용한다. 합성 계정 100개, 미배정 일정 인당 12개, 비어 있는 보조 목록, 앱 가용 프로세서 수 2, 힙 512 MiB, DB 풀 4개로 고정했다. HTTP 클라이언트가 기존 보조 GET을 1인당 최대 세 건씩 겹쳐 보낸다. 응답 본문이 모두 도착하면 종료한다. 로그인, JS 파싱, 렌더링, 실제 네트워크 지연과 기기 성능은 시간에 포함하지 않는다.

## 2026-12-25 측정

기준 → HTTP만 통합한 중간안 2회 → DB에도 묶어 보낸 최종안 2회 → 기준 순서다. 각 실행마다 100명 예열 후 여섯 조건을 세 번 반복했다. 표는 조건별 여섯 p95의 중앙값(ms)이다. 마지막 열은 최종안에서 **모든 API 경로의 p95가 각각 300ms 미만**인 회차다.

| 인원과 진입 범위 | API 기존 | API 중간 | API 최종 | 전체 도착 기존 | 전체 도착 최종 | 통과 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 10명 동시 | 93 | 69 | 35 | 239 | 54 | 6/6 |
| 30명 동시 | 265 | 225 | 101 | 643 | 149 | 6/6 |
| 50명 동시 | 423 | 375 | 204 | 1,133 | 296 | 6/6 |
| 100명 동시 | 943 | 778 | 469 | 2,318 | 685 | 0/6 |
| 100명 1초 분산 | 516 | 103 | 28 | 1,639 | 48 | 6/6 |
| 100명 5초 분산 | 18 | 34 | 15 | 63 | 27 | 6/6 |

100명 동시 진입에서 요청은 900→200건, PG 응답은 중앙값 1,388,970.5→530,578 B, PG 요청은 609,789→278,550.5 B다. 100명분의 HTTP 본문은 335,600→350,500 B로 늘었다. 헤더 필드와 PG 요청, HTTP 본문 합계는 1,162,789→681,450.5 B다. 유휴 스케줄러와 세션 동작이 측정 구간에 포함될 수 있다. 실행 순서와 로컬 부하가 변동 요인이다. 이 수치와 다른 실험의 감소율은 합산할 수 없다.

모든 구간의 HTTP 오류는 0이었다. 최종안에서는 예열 포함 응답 2,540개를 계정과 날짜별로 확인했다. 측정 후 대표 계정의 기존 8개 응답에서 사용자 식별자 2곳만 각 계정에 맞게 바꿔 전체 JSON을 대조했다. 서로 다른 회고·루틴·주간 완료·파일 21개·AI 작업 51개·팀 탈퇴·읽지 않은 대화·윤일·누락·중복 일자와 잘못된 계정은 별도 HTTP 통합 시험에서 검증했다. 실제 데이터가 많은 계정의 100명 동시 진입은 미실행이다. 전 기능 100명 확대는 보류한다.
