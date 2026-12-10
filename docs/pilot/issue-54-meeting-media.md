# 회차 통화와 실기기 인수

예정 또는 일정 미정 회차의 **발표와 회차 대화 → 통화 입장**에서 시작한다. 마이크와 카메라는 입장 후 본인이 켠다. 화면 캡처 기능이 있는 브라우저에서는 **화면 공유 시작**으로 공유할 대상을 선택한다. 캡처 기능이 없는 브라우저에서는 입장 전부터 **회차 자료 발표로 이동**을 사용할 수 있고, 통화 중 다른 참가자가 송출하면 **공유 화면 보기**로 수신 영상에 이동할 수 있다. **현장 참여 QR**은 로그인 후 같은 회차의 발표 위치를 연다.

## 기기별 확인 결과

2026-12-10 파일럿에서 PC Chrome 159(Wi-Fi)가 시험 탭을 공유하고 Galaxy S25(Android 17, Chrome 158, LTE)가 수신했다. [#101 실기기 검증](https://github.com/ljh8450/oneul-shareroom/issues/101#issuecomment-7582323009)

| 환경 | 내 화면 송출 | 상대 화면 수신 | 회차 자료 발표 |
| --- | --- | --- | --- |
| Windows Chrome 159 | 탭 송출 통과 | 미실행 | 팀장 페이지 전환 통과 |
| Galaxy S25 일반 Chrome · 설치 PWA · TWA 0.1 | 세 환경 모두 캡처 API 없음 | 세 환경 모두 통과 | 세 환경 모두 팀장의 페이지 전환 수신 통과 |
| iPhone Safari · 홈 화면 PWA | 미실행 | 미실행 | 미실행 |

iPhone은 시험 기기를 확보하지 못했다. Windows의 창·전체 화면 송출도 미실행이다.

## 검증 환경 구성

- HTTPS 주소에서 같은 앱 빌드를 사용한다. Flyway V22가 적용된 PostgreSQL과 기존 세션 인증이 필요하다. 브라우저는 참가자 쌍마다 WebRTC로 연결한다. Spring은 회차 접근, 발행 상태와 SDP 교환을 관리한다. 미디어 트랙은 브라우저 사이에서 전송되며 중계가 필요하면 TURN을 경유한다.
- 외부 네트워크에서는 파일럿용 TURN 서버를 준비한다. coturn의 `use-auth-secret`, `static-auth-secret`, `realm`을 설정하고 브라우저가 접근할 수 있는 주소, 리스너와 릴레이 포트 범위를 연다. NAT 뒤라면 공개 릴레이 주소 매핑도 설정한다. Spring에 `SHAREROOM_MEDIA_TURN_URLS`(쉼표로 구분한 `turn:`·`turns:` 주소)와 `SHAREROOM_MEDIA_TURN_SECRET`을 함께 설정한다. 브라우저에는 1시간 유효한 참가자별 HMAC 자격 증명을 발급한다. `SHAREROOM_MEDIA_STUN_URLS`에는 사용할 STUN 주소를 지정할 수 있다. [coturn 설정](https://github.com/coturn/coturn/wiki/turnserver)
- 중계 필수 조건은 검증 환경에서 `SHAREROOM_MEDIA_RELAY_ONLY=true`로 재시작해 재현한다. `chrome://webrtc-internals`에서 선택된 candidate pair의 타입과 송수신 프레임·오디오 샘플 증가를 확인한다. 기본값 `false`에서는 ICE가 사용 가능한 경로를 선택한다. [W3C WebRTC](https://www.w3.org/TR/webrtc/)
- 통화 세션은 동일 로그인 세션·회차의 새 입장으로 교체된다. 참가자 목록과 SDP 수신자는 활성 멤버십의 가입 시각, 로그인 세션, 열린 회차, 최근 20초 이내의 연결 갱신을 확인한다. 화면 공유 점유는 참가자별로 해제하거나 만료 후 회수한다. 접속·SDP 테이블은 일시 데이터다. PostgreSQL 논리 백업에는 `--exclude-table-data=meeting_media_peers`, `--exclude-table-data=meeting_media_signals`를 적용한다.

## 두 기기 인수

팀장 A와 멤버 B가 다른 네트워크에서 앱을 열고 팀 외부인 C용 별도 계정을 준비한다. 각 항목에 빌드, 브라우저·기기, 네트워크, 실행 시각, 관찰 결과를 기록한다.

| 기준 | 실행과 관찰 |
| --- | --- |
| AT-29 | A가 회차를 열고 B가 휴대폰으로 QR을 스캔한다. 로그인 뒤 같은 발표·자료·피드백이 보이는지, A의 슬라이드 이동이 B에게 반영되는지 확인한다. 양쪽이 마이크를 켜고 서로 들은 문구를 대조한다. 음소거·화면 공유자 교체·네트워크 중단 후 재입장을 확인한다. 기본 ICE 정책과 강제 중계에서 선택된 경로를 기록한다. |
| AT-35 | 양쪽의 입장 직후 카메라가 꺼져 있는지 확인한다. 각자 켠 뒤 미리보기와 상대 영상을 확인한다. A가 화면을 공유하고 카메라만 끈 뒤 B에게 음성과 공유 화면이 계속 도착하는지 확인한다. |
| AT-36 | B가 카메라 권한을 거부하고 마이크와 채팅을 이용한다. 장치가 없는 환경과 사용 중 장치 분리를 재현한다. 안내에 따라 설정·장치를 복구하고 같은 회차에서 다시 켠다. |
| AT-37 | 카메라를 켜고 네트워크 끊김·통화 나가기·회차 마무리·멤버 제외를 각각 재현한다. 카메라 사용 표시와 상대 영상이 사라지고 재입장 시 꺼져 있는지 확인한다. C와 제외된 B가 보관한 QR로 통화에 입장할 수 없는지 확인한다. |

## 반복 가능한 로컬 검사

프로젝트 Node로 `frontend`에서 `npm ci`, `npm run build`를 실행한다. Java 25, Docker, Chrome 및 Playwright Core가 있는 환경에서 `SHAREROOM_TEAM_BROWSER_SMOKE`에 `scripts/team-browser-smoke.mjs`의 절대 경로, `SHAREROOM_PLAYWRIGHT_MODULE`에 설치한 `playwright-core/index.mjs` 경로를 지정한다. `SHAREROOM_MEDIA_SMOKE=1`로 `backend`에서 `gradlew test --rerun --tests "*.runsTeamAcceptanceInChromeWithMockOidcAndPostgres"`를 실행한다. `SHAREROOM_LIVE_MEETING_SMOKE=1`은 기존 QR 이미지 해독과 발표·피드백 회귀를 함께 실행한다. 브라우저 검사는 Chrome의 가상 마이크·카메라와 캔버스 공유 트랙을 사용한다.
