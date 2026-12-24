# 60초 동안 녹음 동의를 확인할 때의 전송량

[#297](https://github.com/ljh8450/oneul-shareroom/issues/297) · [회의의 동의 변경 알림](meeting-consent.md) · [OpenAPI](../../../docs/initial/develop/openapi.yaml)

## 확인 순서

1. 회의 팀장이 녹음을 시작할 때 마이크 허가 전후로 `recording-consent/me?record=1`을 조회한다. 팀장이며 전원 동의 상태이고 두 응답의 동의 시점이 같아야 한다. 계정 헤더를 포함한다. 팀원의 기존 개인 동의 조회와 철회는 그대로다.
2. 실제 녹음이 시작되면 전용 연결 `recording-consent/me/watch`를 연다. 인증된 세션, 서비스와 같은 출처, 현재 팀장과 회차 공개 범위를 확인한다. 연결 직후 응답은 본인 식별용이다. 마이크 권한으로 사용할 수 없다. 마이크가 없는 동안 전용 주기 작업은 없다.
3. 1초마다 요청 순번과 시작 시점의 동의 버전을 보낸다. 각 확인은 별도의 SQL 한 건에서 현재 권한·가입 시점·계정 삭제·세션 상태·해당 회의 멤버의 정책과 동의를 다시 읽는다. 검증된 순번만 회신한다. 매초 새 검사를 수행하는 동안에만 패널 타이머의 같은 확인을 생략한다. 변경 신호와 전사 검토는 별도로 조회한다.
4. 종료 시 진행 중인 응답이 성공해야 하며 별도 HTTP 확인도 통과해야 한다. 녹음 원본은 이 연결로 보내지 않는다. 제출 시에는 기존 서버의 잠금과 동의 검사도 수행한다.
5. 브라우저가 연결을 지원하지 않거나 구버전 등으로 열리지 못하면 매초 HTTP를 사용한다. 열린 후 오류, 권한 회수, 순번 불일치, 응답 제한 900ms 및 과도한 검사 지연은 녹음 폐기로 이어진다. 다른 화면으로 이동하거나 계정이 바뀌어도 폐기한다.

소켓은 계정당 2개, 인스턴스당 128개, 60회까지이며 요청 간격은 최소 700ms다. 유휴 5초, 연결 후 65초가 지난 요청을 차단한다. 본문은 길이와 형식을 제한한다. 한도 초과 시 기존 세션의 처리 대기열에 넣지 않는다. 60초보다 긴 회의에서 매분 재시작하는 경우와 한 번만 녹음하는 경우의 비용은 다르다.

## 로컬에서 재현

JDK 25, Docker PostgreSQL 17.12 격리 DB, DB 연결 4개, V48, 모의 인증을 사용한다. 기준 [875901c](https://github.com/ljh8450/oneul-shareroom/commit/875901cd4b968977f592805322f1b6f0cb69ad99)과 변경본에서 같은 시험 파일을 사용한다. 팀 10개, 팀마다 10명이 동의한 회차에 각 팀장 1명이 들어간다.

```powershell
$lab = (Resolve-Path '../recording-checks/scripts/reliability/traffic').Path
$env:SHAREROOM_RELIABILITY='streams'
$env:SR_RECORD='after' # 기존은 before
Push-Location backend
try {
    .\gradlew.bat --offline --max-workers=2 --console=plain -I "$lab/traffic.gradle" test --tests '*RecordingTrafficTest'
} finally { Pop-Location }
```

[실험 코드](java/RecordingTrafficTest.java)의 prepare와 record, stop을 합산한다. 초기 2회·종료 1회 HTTP와 중간 59회 확인을 포함한다. 이전에는 2초마다 패널 확인도 30회 추가했다. 별도의 restart 및 withdraw 구간에서는 다른 DB 연결을 통해 한 회차에서 동의를 철회한다. 약 1초 뒤 다음 검사에서 바로 해당 회차만 거절되는지 본다. 철회 지연은 이 조건에서의 단일 관측이다. 이전 HTTP는 본문과 헤더 길이 근사, 새 소켓은 프레임 길이와 HTTP 101 필수 헤더 최소치만 집계한다. PG 요청을 웹 발신에, PG 응답을 DB 발신에 포함한다. 프록시와 TLS, 별도 회차 연결, 실제 마이크와 외부 AI·미디어 처리는 제외한다.

브라우저는 로컬 프런트 의존성을 설치하고 Playwright Core의 진입 파일 절대 경로를 PW로 지정한다. `node scripts/recording-watch-smoke.mjs "$PW"`와 `node scripts/meeting-consent-smoke.mjs "$PW" chrome`을 실행한다. 가상 시계와 합성 장치로 시작·종료·중복·시간 초과·계정 전환과 변경 신호를 검사한다. 서버 회귀는 AiConsentReadTest 및 OidcSessionIntegrationTest의 recordingWatch 계열을 사용한다. 계정당 연결 상한은 실제 소켓으로 검사했다. 128개 전체 접속 한도와 65초 이후 요청은 별도로 부하를 가하지 않았다.
