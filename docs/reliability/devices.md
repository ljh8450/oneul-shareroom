# Chrome 통화 재접속과 기기 필기 복구

2026-12-22 KST, 기준 b05c385의 변경분을 Windows Chrome 헤드리스에서 확인했다. Java 25와 PostgreSQL 17.12 임시 컨테이너, Node 24, Vite 운영 빌드를 사용했다. 인증은 루프백 모의 OIDC, 화면은 합성 캔버스, 마이크와 카메라는 Chrome 가상 장치다. STUN·TURN 서버를 설정하지 않았고 앱의 외부 HTTP 요청을 차단했다. 운영 계정·실제 미디어·유료 공급자는 사용하지 않았다.

## 25 · #221 · E16

| 확인 | 격리 결과 |
| --- | --- |
| 같은 로그인, 같은 방, 다른 탭 | 두 번째 탭 입장 후 방에 한 연결만 남았다. 입장 확인 후 첫 탭의 가상 트랙 종료 확인까지 1,186 ms, 교체 전 ID의 동기화·늦은 신호는 모두 404였다. |
| 같은 계정, 별도 로그인 두 개 | Chrome 컨텍스트를 분리했다. 두 연결이 공존했고 동시 화면 공유 요청의 응답은 204와 409였다. 동기화에서 발행자는 한 명이었다. |
| 서버 임대 20초 전후 | 실제 DB 시계를 사용했다. 입장 응답부터 19,091 ms 후 동기화는 200, 별도 로그인에서 20,473 ms 후 동기화는 404였다. 새 ID 재입장 후 이전 신호를 전달하지 않았다. |
| 페이지 타이머 중단 | 가상 카메라를 켜고 페이지 타이머만 21초 멈췄다. 갱신 0건, 동기화 404, 타이머 재개 후 1,031 ms에 트랙 종료를 확인했다. 재입장 시 카메라는 꺼져 있었다. 별도 합성 freeze 이벤트에서도 트랙과 통화가 종료됐다. |
| 네트워크 중단과 복구 | 오프라인 이벤트 뒤 카메라 트랙이 종료됐다. 온라인 전환 후 새 ID로 입장했고 카메라 초기값은 꺼짐이었다. |
| 공유 중 팀 권한 회수 | 관찰자의 화면 수신 프레임 증가와 발행자의 활성 트랙 3개를 확인한 뒤 팀에서 제외했다. 제외 요청 시작부터 트랙 종료 확인까지 546 ms, 관찰자 화면에서 퇴장 확인까지 583 ms였다. 제외된 연결이 보낸 신호는 404였다. |

시간은 최종 로컬 실행 한 번의 관측값이다. 회수 시간에는 API 왕복과 UI 상태 확인이 포함된다. 동일 계정의 두 브라우저 컨텍스트는 별도 세션을 재현할 뿐 두 실기기의 네트워크 특성을 검증하지 않는다.

**초기 실패와 재검증.** Chrome 동결 명령만 보낸 경우 20.7초 후 동기화가 200이었다. 활성 카메라 탭의 타이머가 멈췄는지 확인할 수 없었다. Playwright 시계를 멈추는 두 번째 시험은 정지 시각으로 시간을 전진할 때 마지막 동기화 한 건까지 포함해 실패했다. 이를 분리하고 마지막 동기화가 끝난 뒤 새로 21초를 재서 갱신 0건과 임대 만료를 확인했다. 실제 OS 절전은 미실행이다.

### 12월 23일 · #221 독립 재현

기준 `2c0398d`에 통화 전용 시험을 추가했다. 위 Windows Chrome 수치는 12월 22일의 이전 실행에서 얻었다. 아래 표는 새 실행의 판정 기준이다. 새 실행의 통과 수나 회수 시간으로 이전 수치를 사용하지 않는다.

| 시험 | 확인할 결과 |
| --- | --- |
| [임대 경계](../../backend/src/test/java/com/oneul/shareroom/meeting/live/application/MeetingMediaLeaseBoundaryTest.java) | 입장 후 19,999,999µs에는 기존 키를 재사용하고 갱신한다. 20,000,000µs와 20,000,001µs에는 갱신을 거절하고 같은 키로 입장해도 새 연결을 준다. 각 시각의 종료 요청은 별도 세션에서 확인한다. 만료된 행은 활성 목록에서 빠지며 늦은 종료로 다른 연결을 삭제하지 않는다. |
| 같은 방의 여러 로그인과 탭 | 같은 계정으로 각각 로그인한 Chrome 컨텍스트 두 개는 같은 입장 키를 써도 서로 다른 연결을 갖는다. 동시 공유는 204와 409 한 건씩이고 실제 발행자는 한 명이다. 같은 로그인에 속한 두 탭은 활성 키 재사용 후 새 키로 교체한다. 이전 신호가 읽히지 않고 양방향의 늦은 신호를 거절해야 한다. |
| 타이머 정지와 네트워크 단절 | Chrome에서 가상 카메라를 켠 뒤 타이머를 21초 멈춘다. 갱신 0건과 실제 DB 만료를 대조한다. 별도로 카메라와 화면 공유 중에 오프라인으로 전환한다. 트랙 종료를 확인한 다음 온라인으로 돌아와 새 ID로 입장한다. |
| 접근 권한과 재입장 | 팀 외부인의 입장을 거절한다. 팀장이 가상 음성·카메라·공유 화면의 수신 증가를 확인한 뒤 공유자를 제외한다. 송신 트랙 3개와 상대 연결이 종료되고, 기존 공유 화면이 사라지며, 제외된 사용자의 입장과 신호를 거절해야 한다. 재초대 후 멤버십 행의 ID는 같아도 이전 연결을 사용할 수 없다. |
| 발행자 교대와 통화 종료 | 새 연결은 음성·카메라·공유가 꺼진 채 시작한다. 양방향으로 화면을 공유하고, 한 명이 공유 중인 동안 다른 발행 요청을 거절한다. 자발적 퇴장 뒤 재입장하고 카메라를 켠 상태에서 회차를 마무리하면 양쪽의 연결이 종료되고 동일 회차에 재입장할 수 없다. |

DB 경계 시험은 폐기할 PostgreSQL 17.12에서 트랜잭션마다 설치된 활성 참가자 뷰의 SQL을 읽는다. 임시 뷰와 서비스 쿼리에서 동일한 고정 시각을 사용하도록 해당 트랜잭션의 함수 검색 경로만 설정한다. 매번 시각과 최초 20초 만료값을 대조하고 시험 종료 시 롤백한다. 관찰자, 갱신, 종료, 재입장용 세션을 분리해 한 동작이 다른 동작의 만료 시각을 바꾸지 않게 했다. 브라우저 시험은 독립 DB와 원래 시계를 사용한다.

실행 환경은 Linux, Java 25, Docker, Node 24, Playwright Core와 Chrome이다. 아래 두 명령은 독립적으로 실행할 수 있다. 브라우저 시험에서는 먼저 저장소의 `frontend`에서 `npm ci`와 `npm run build`를 실행하고 `SHAREROOM_PLAYWRIGHT_MODULE`에 Playwright Core의 `index.mjs` 절대 경로를 지정한다. Chrome 실행 파일을 직접 지정하려면 `SHAREROOM_CHROME_PATH`를 설정한다.

~~~bash
# 저장소 루트 기준
(cd backend && ./gradlew --no-daemon --rerun-tasks test \
  --tests com.oneul.shareroom.meeting.live.application.MeetingMediaLeaseBoundaryTest)

export SPRING_WEB_RESOURCES_STATIC_LOCATIONS="file:$PWD/frontend/dist/"
export SHAREROOM_TEAM_BROWSER_SMOKE="$PWD/scripts/call-recovery-smoke.mjs"
export SHAREROOM_MEDIA_SMOKE=1
export SHAREROOM_MEDIA_STUN_URLS='' SHAREROOM_MEDIA_TURN_URLS='' SHAREROOM_MEDIA_TURN_SECRET=''
export SHAREROOM_MEDIA_RELAY_ONLY=false SHAREROOM_AI_WORKER_ENABLED=false
export SHAREROOM_AI_BASE_URL=http://127.0.0.1:1
(cd backend && ./gradlew --no-daemon --rerun-tasks test \
  --tests com.oneul.shareroom.auth.OidcSessionIntegrationTest.runsTeamAcceptanceInChromeWithMockOidcAndPostgres)
~~~

기본 시험 리소스의 `static/index.html`은 빈 문서다. 이 브라우저 시험에만 위 빌드 경로를 지정하고 모듈 스크립트가 실제로 로드되는지 확인한다. 격리 OIDC의 리디렉션 경로와 브라우저별 세션을 먼저 대조한다. 화면에 유지되는 실시간 연결이 있어 모든 네트워크 요청의 종료를 기다리는 대신 서버의 동기화 결과로 유효한 연결을 확인한다.

두 실행에서 각각 JUnit 3건과 1건의 성공, 실패·제외 0건 및 집계 행을 모두 확인한다. 서버 시험은 `CALL_LEASE` 세 줄을 출력한다. [통화 전용 Chrome 시험](../../scripts/call-recovery-smoke.mjs)은 성공 시 `CALL_RECOVERY` 한 줄, 실패 시 `CALL_FAILED`와 단계명, 오류 분류와 스크립트 줄 번호만 출력한다. `SHAREROOM_CALL_SUMMARY_FILE`을 지정하면 같은 줄을 해당 파일에 추가한다. 실행마다 새 경로를 쓴다. 원시 로그, 세션, 참가자 ID, 공유 권한 토큰과 미디어 신호 본문은 공개하지 않는다.

- `replacementMs`는 새 탭 입장 확인 후 이전 탭의 가상 트랙 종료를 확인할 때까지의 시간이다. `offlineStopMs`는 오프라인 전환 요청부터 해당 트랙 종료 확인까지의 시간이다.
- `revokeStopMs`와 `observerRemovedMs`는 제외 요청 시작부터 각각 발행자 트랙 종료, 관찰자의 참가자·화면·연결 정리까지의 시간이다. CSRF 확인과 API 왕복, UI 관찰이 포함된다. `newMembership`은 새 초대 수락에 따른 권한 재획득을 뜻한다.
- 두 컨텍스트는 한 컴퓨터의 분리된 로그인이다. 브라우저 오프라인 토글과 합성 화면은 실물 두 기기의 통신망 전환, 운영체제 절전, 카메라·마이크 표시등과 운영 중계망 검증을 대신할 수 없다. 실기기 시험은 아래 AT-37로 별도 판정한다.

## 27 · #222 · E21

- **통과**. 필기 1획을 저장하고 다시 열어 캔버스와 만료 시각을 대조했다. 읽기만 해도 기한이 연장되는 동작은 없었다. QuotaExceededError와 SecurityError를 필기 저장에 주입했다. 각 경우 실패 안내가 표시됐고 이전 저장본은 그대로였다. 용량 부족 후 다시 열었을 때 기존 1획을 복원했다. 저장 권한 복구 후 명시적으로 다시 저장해 2획을 확인했다. 이 과정에서 서버 작업은 0건이었다.
- **통과**. 손상된 JSON, 만료된 시각, 캔버스를 벗어난 영역은 표시하지 않고 다시 열 때 정리했다. 저장한 초안을 AI에 제출한 뒤 첫 성공 응답만 502로 바꿨다. 두 요청이 같은 멱등 키를 사용했고 서버 작업은 1건이었다.
- **통과**. 명시적 로그아웃과 세션 만료를 별도로 실행했다. 다른 계정으로 들어가면 빈 필기가 표시되고 이전 계정의 서버 작업은 보이지 않았다. 같은 계정으로 돌아오면 기한 안의 필기와 서버 작업 1건이 보였다. 기기 원본 삭제 후에도 서버 작업은 유지됐다. 팀에서 제외된 계정의 통화 탭과 비통화 탭에서 모두 필기 캔버스가 사라졌다. 같은 회차를 다시 열어도 표시되지 않았다.

기기 필기는 계정·멤버십·회차별로 분리한다. 일반 로그아웃 뒤 같은 계정으로 돌아오면 마지막 변경 후 30일 이내의 유효한 필기를 복원한다. 공용 기기에서는 로그아웃 전에 기기 원본을 지우는 편이 안전하다.

### 계정 삭제 후 같은 브라우저에서 재진입

2026-12-22에 [추가 시나리오](../../scripts/devices-browser-smoke.mjs)를 모의 로그인과 전용 V48 DB로 실행했다. Chrome의 동일한 저장소에서 E의 두 선은 상단·하단에, F의 한 선은 중앙에 그렸다. D는 빈 상태에서 시작했다. 900×600 캔버스를 높이 200픽셀씩 나누어 각 구간에 선이 있는지 검사했다.

**수정 전**에는 E의 계정을 삭제해도 이 브라우저에 개인 필기 키 1개가 남았다. 앱에서 다른 계정이 볼 수 없더라도 원문은 기기에 남는 문제였다.

**수정 후**에는 [영구 삭제 확인](../../frontend/src/features/account/DataSettings.tsx) 응답의 요청 ID와 종류가 일치하고 상태가 `COMPLETED`일 때만 [이 계정의 필기 키](../../frontend/src/features/ai/sketchStorage.ts)를 정리한다. 기존 개인·회차 형식을 유지했다. 재시험에는 E의 실제 캔버스 입력과 별도로 합성 회차 키 1개를 추가했다.

| 확인한 동작 | 결과 |
| --- | --- |
| 삭제 전 로그아웃과 같은 계정 복귀 | E의 유효한 초안과 서버 작업 1건을 복원했다. 기기 원본만 지운 후 서버 작업 상태 조회는 200이었다. 그 뒤 E의 두 선을 새로 그렸다. |
| E의 삭제 요청 대기 및 거절 | 서버의 `PENDING` 응답 후, 이어서 Playwright로 주입한 HTTP 403과 `BLOCKED` 응답 후에도 본인 2개와 F 1개의 저장값이 그대로였다. |
| E의 다른 탭에서 영구 삭제 확정 | 테스트 서버에서 200과 `COMPLETED`를 받았다. E의 키는 2→0개, F의 키는 1→1개였다. 기존 필기 탭의 캔버스가 사라졌고 세션과 작업 상태 조회는 401이었다. |
| 삭제한 E로 다시 로그인 시도 | 로그인 실패 안내가 표시됐다. 계정 조회 401, 캔버스 0개였다. |
| F로 로그인 후 로그아웃하고 D로 로그인 | F는 중앙선만 복원했고 D는 빈 화면이었다. 두 계정 모두 E의 상단·하단 필기 노출 0건, 서버 작업 목록 0건, E의 작업 상태 조회 404였다. |
| D의 필기 저장 후 저장소 접근 차단 | 삭제 확인 직전 `localStorage`에 `SecurityError`를 주입했다. 서버 삭제는 `COMPLETED`, 계정 조회는 401이었다. 새로고침 후 D와 F의 키는 각각 1개 남았고 로그인 화면에 필기는 보이지 않았다. |

확인 대화상자에는 이 브라우저의 필기 정리와 저장소 차단·다른 기기의 한계를 안내한다. 저장소 접근 차단, 다른 기기·브라우저, 오프라인 상태의 탭, 삭제 완료 응답 유실은 이 화면에서 정리를 보장할 수 없다. 다른 탭이 동시에 다시 쓰는 경우도 미검증이다. 30일 만료 검사는 해당 키를 다시 읽을 때 동작하므로 만료 시각에 물리 삭제가 보장되지는 않는다.

수정 후 별도 Vite 출력으로 실행한 Chrome 통합 시험 1건이 87.533초에 통과했다. [Node 회귀 시험](../../scripts/retry-storage.test.mjs) 5건도 통과했다. 그중 E21은 3건으로 기존 키 형식, 접두사가 같은 계정 ID 구분, 잘못된 계정 값, 부분 삭제 실패와 저장소 열거 거절을 검사했다.

## 재실행

로컬 Docker 이미지와 Gradle 캐시, 프런트엔드 의존성, Chrome, Playwright Core를 준비한다. 저장소 루트에서 아래 명령을 실행한다. 모든 주소와 포트는 테스트 실행마다 루프백에서 할당한다.

~~~powershell
node --test scripts/retry-storage.test.mjs
Set-Location frontend
npm run build
Set-Location ../backend
$env:SHAREROOM_DEVICE_SMOKE='1'
$env:SHAREROOM_AI_WORKER_ENABLED='false'
$env:SHAREROOM_AI_BASE_URL='http://127.0.0.1:1'
$env:SHAREROOM_PLAYWRIGHT_MODULE='C:/path/to/playwright-core/index.mjs'
$env:SHAREROOM_TEAM_BROWSER_SMOKE=(Resolve-Path ../scripts/team-browser-smoke.mjs).Path
$env:SHAREROOM_MEDIA_STUN_URLS=''
$env:SHAREROOM_MEDIA_TURN_URLS=''
$env:SHAREROOM_MEDIA_TURN_SECRET=''
$env:SHAREROOM_MEDIA_RELAY_ONLY='false'
./gradlew.bat --offline test --tests 'com.oneul.shareroom.auth.OidcSessionIntegrationTest.runsTeamAcceptanceInChromeWithMockOidcAndPostgres' --rerun-tasks
~~~

다른 Vite 출력 폴더를 사용할 때는 SHAREROOM_DEVICE_DIST로 절대 경로를 전달한다. 계정 삭제 시험에서는 AI 작업 저장과 조회만 사용하고 외부 전송 작업자를 껐다. [시나리오와 판정](../../scripts/devices-browser-smoke.mjs), [가상 미디어 계측](../../scripts/meeting-media-browser-smoke.mjs), [기기 보관 정책](../../frontend/src/features/ai/sketchStorage.ts)을 참고한다.

## 실기기 미실행

AT-37은 실제 두 기기에서 같은 회차에 로그인하고 화면 공유 중 절전·와이파이와 이동통신 간 전환·권한 회수를 수행한다. 마이크와 카메라 표시등, 공유 중단 시각, 상대 화면의 수신 종료, 재입장 시 초기 상태를 기기별로 남긴다. AT-33은 저장 공간이 부족한 실제 휴대폰·태블릿에서 필기 후 회전·강제 종료·재실행·계정 교체를 수행한다. 기존 저장본, 실패 안내, 다른 계정 노출과 서버 작업 건수를 각각 확인한다. 운영 인수와 실제 장치 해제는 미실행이다.
