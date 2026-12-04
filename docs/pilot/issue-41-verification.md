# #41 표시 이름과 팀장 위임 검증

2026-12-05 KST · `feature/personal-planning` · 기준 커밋 `fa846fa` · [이슈 #41](https://github.com/ljh8450/oneul-shareroom/issues/41)

## 검증 대상

AT-15의 `ACC-02`, `TEAM-03`을 확인한다. 팀장 A, 일반 멤버 B, 제외 대상 C의 로그인 세션을 분리한다. B가 자료를 먼저 등록하면 표시 이름 변경 뒤 A가 같은 자료의 작성자와 팀 명단에서 새 이름을 확인할 수 있다. A가 팀 이름을 바꾸고 B에게 팀장을 넘기면 B가 자기 세션으로 초대 링크를 만들고 A의 같은 작업은 거절돼야 한다.

## 로컬 결과

| 확인 | 결과 | 관찰 |
| --- | --- | --- |
| 표시 이름과 기존 자료 | 통과 | 모바일의 B가 새 이름을 저장했다. 데스크톱의 A가 같은 멤버와 기존 자료에서 새 이름을 확인했다. HTTP 통합 테스트에서 Google 발급자·주체, 내부 계정 ID와 멤버십 ID를 대조했고 모의 Google 재로그인 뒤에도 저장된 이름이 유지됐다. |
| 팀 이름과 현재 팀장 권한 | 통과 | A가 팀 이름을 바꾸고 B에게 위임했다. A 화면에서 팀 설정과 초대 UI가 사라졌고 API는 A의 팀장 작업을 `403`으로 거절했다. B의 기존 세션으로 팀 설정을 열고 초대 링크를 발급했다. 일반 멤버는 `403`, 팀 외부인은 `404`를 받았다. |
| 멤버 제외와 저장 응답 유실 | 통과 | 확인 창을 연 뒤 대상 멤버를 제외했다. 확정 요청은 `409`를 받았고 화면이 최신 멤버 목록을 조회했다. 이후 위임을 저장한 상태에서 첫 응답을 `502`로 바꾸자, 같은 키로 재시도해 완료 화면과 바뀐 역할을 확인했다. |
| 동시 위임과 감사 저장 실패 | 통과 | PostgreSQL에서 같은 팀의 동시 요청과 재시도를 직렬화했다. 활성 팀장 한 명과 위임 감사 행 한 건을 확인했다. 감사 행을 강제로 거절했을 때 기존 팀장을 유지했고 요청 키도 롤백돼 같은 키로 다시 저장할 수 있었다. |

첫 전체 테스트에서 V7 마이그레이션 회귀가 기본 최신 버전까지 올라가면서 실패했다. 그 테스트의 목표를 V8로 고정하고, 기존 V8 팀·계정을 보존하는 V9 업그레이드 테스트를 추가했다. 최종 재실행은 백엔드 테스트 84건, 실행 JAR, 프런트엔드 타입 검사·빌드, OpenAPI 파싱과 내부 참조 검사를 통과했다. 백엔드 실행에는 팀·회차·오늘·푸시·회차 준비·3~5인 반복 모임 브라우저 회귀를 포함했다.

## 로컬 재현

Windows에서 Java 25, Node.js 24, Chrome, Playwright와 Docker를 사용한다. 모의 OIDC와 Testcontainers PostgreSQL 17.12에서 데스크톱 1440×900, 모바일 390×844 크기의 독립 Chrome 프로필로 실행한다.

1. 체크아웃 루트에서 `npm --prefix frontend run build`와 `npm --prefix scripts/openapi run check`를 실행한다.
2. `SHAREROOM_TEAM_BROWSER_SMOKE`에 `scripts/team-browser-smoke.mjs`의 절대 경로를, `SHAREROOM_SETTINGS_BROWSER_SMOKE`에 `1`을 설정한다. 프로젝트 외부의 Playwright를 쓰면 `SHAREROOM_PLAYWRIGHT_MODULE`에 `playwright-core/index.mjs`의 절대 경로를 넣는다.
3. `backend`에서 `./gradlew.bat test bootJar --rerun-tasks`를 실행한다. 브라우저 시나리오는 [settings-browser-smoke.mjs](../../scripts/settings-browser-smoke.mjs)에서 실행한다.

## 실제 계정·HTTPS 인수 · 미실행

실제 두 계정 A와 B가 별도 HTTPS 검증 팀에 참여한다. B가 기존 자료를 하나 등록한 뒤 프로필 이름을 바꾼다. A가 같은 팀 명단과 같은 회차 자료에서 B의 새 이름을 확인한다. A가 팀 이름을 바꾸고 B에게 위임한 뒤 각자의 기존 탭에서 최신 상태를 확인한다. B만 새 초대를 만들 수 있고 A는 기존 자료를 읽을 수 있어야 한다. 빌드, 관찰 시각, 각 계정 역할과 결과를 남긴다.
