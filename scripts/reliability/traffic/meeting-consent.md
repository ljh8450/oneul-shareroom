# 회차 동의 변경과 실시간 연결

[#293](https://github.com/ljh8450/oneul-shareroom/issues/293) · [이전 부하 조건](session-wire.md) · [알림 명세](../../../docs/initial/develop/openapi.yaml)

## 선택 구독

기존 회차 스트림 주소에 `?consent=1`을 붙인 경우에만 추가 신호를 보낸다. 연결이 확인되면 `consent` 이벤트의 `check`가 도착한다. 그때 각 기기는 현재 사용자에게 허용된 상태만 기존 GET으로 다시 조회한다. 다음 `alive`는 연결 확인용이다. 어느 신호에도 멤버, 결정, 검증값, 이벤트 ID를 넣지 않는다. 기존 DRAFT·STAGE·FEEDBACK·CHAT·TRANSFER 순번에 영향을 주지 않는다. 서버가 오래된 버전이면 신호가 없으므로 기존 조회가 유지된다.

서버는 구독 중인 회차만 약 1초마다 한 번에 확인한다. 회원 명단 변경 세대와 각 동의의 멤버십, 정책, 결과, 갱신 시각을 검산한다. 변화가 감지되면 기존 회차별 재조회에 합류한다. 이때 현재 세션과 계정, 삭제 대장, 멤버십의 가입 시점과 회차 가시성을 다시 확인한다. 느린 구독자가 놓친 변경도 다시 확인한다. 전송 경로에서 새 DB 테이블이나 회차 이벤트 행을 만들지 않는다. V25의 회원 명단 변경 트리거, 현재 V48 스키마와 기존 동의 확인 API를 사용한다.

활성 구독이 없으면 별도 SQL을 실행하지 않는다. 신호용 조회에 실패한 경우 해당 실시간 구독을 닫아 클라이언트가 HTTP로 복구하도록 한다. 유휴 연결은 약 10초마다 권한과 변경을 확인하고 15초 동안 신호가 없으면 클라이언트가 기존 확인을 재개한다. 녹음 허용 판단은 계속 서버에서 한다. 녹음 중의 1초 확인과 제출·검토, 취소 처리도 별개다.

## 실험

서버의 권한·회차 변경·원복은 `MeetingEventsTest`와 `AiConsentReadTest`에서 검사한다. 기존 스트림이 새 형식을 읽지 못하는 상황은 `OidcSessionIntegrationTest.synchronizesVersionedStageAndDropsConnectedMembersOnRevocation`에서 재현했다. 처음에는 기존 구독에도 동의 알림을 보내 다음 발표 이벤트를 기다리던 검사가 실패했다. 새 프로토콜을 요청하지 않은 연결의 이벤트는 이전 형식을 유지하도록 고쳤다.

클라이언트는 프런트 의존성을 설치하고 루트에서 `node scripts/meeting-consent-smoke.mjs "$PW" chrome`과 `node scripts/ai-consent-smoke.mjs "$PW" chrome`으로 확인한다. `PW`는 Playwright Core 모듈의 절대 경로다. 합성 API와 가상 시각을 사용한다. 미동의·동의 후 대기 모두 정상 신호를 받는 동안 120초 보조 확인을 적용한다. 포커스가 버튼에 남거나 일반 AI 초안을 검토해도 대기 상태가 유지된다. 전사와 녹음 중의 확인은 계속 분리한다. 세션·계정·멤버·회차 교체, 15초 단절과 늦은 응답, 구버전과 재연결을 대조한다.

로컬 JDK 25, PostgreSQL 17.12·V48, Docker와 모의 인증만 사용한다. 기존 [5fb9981](https://github.com/ljh8450/oneul-shareroom/commit/5fb99815f12d8c3e59f5feaf624b28380230c5dc)과 변경 버전의 루트에서 실행한다. 두 버전에 같은 후보 트리의 traffic.gradle과 Java 시험을 적용한다.

```powershell
$lab = (Resolve-Path '../meeting-consent/scripts/reliability/traffic').Path
$env:SHAREROOM_RELIABILITY='streams'
$env:SR_CONSENT='after' # 이전 버전은 before
Push-Location backend
try {
    .\gradlew.bat --offline --max-workers=2 --console=plain -I "$lab/traffic.gradle" test --tests '*MeetingConsentTrafficTest'
} finally { Pop-Location }
```

[시험 코드](java/MeetingConsentTrafficTest.java)는 개인 세션 100개와 10인 회차 10개, 전원 동의 상태에서 시작한다. 두 버전 모두 실제 HTTP 연결과 SSE 100개를 연 뒤 GET 100건을 확인한다. 이어 30초 동안 기존 버전은 2초마다 100건씩, 새 버전은 상태 신호를 기다린다. 마지막에 별도 DB 연결에서 한 명의 동의를 철회한다. 이전 쪽은 직전 조회 직후에 철회해 다음 요청까지 2초가 걸리는 조건이다. 새 버전에서는 해당 회차 10명만 신호를 받고 다시 조회하는지 확인한다. 전체 100명 또는 10명 중 1회 관측으로 운영 지연의 상한을 보장할 수 없다.

전송량은 실제 HTTP 본문·SSE 프레임, 헤더 길이 근사, PG 소켓의 양방향 바이트를 구간별로 합산한다. 시작 직전의 로그인, 수정용 별도 연결, TLS와 통신사 부가 비용, 실제 미디어·외부 AI 요청은 제외했다. 30분으로 늘릴 때는 30초당 비용 60회에 초기 연결과 장기 확인 비용을 별도로 더한다.

이전 방식에서 30초간 GET 1,500건과 DB 응답 1,249,617 B를 기록했다. 최초 구독 방식에서는 GET은 사라졌지만, 바뀌지 않은 회차도 검증값을 반환해 27,403 B와 25,546 B가 들었다. 회차 순서를 맞춰 32바이트씩 묶은 값의 SHA-256을 DB에서 비교하고 일치할 때 빈 결과를 돌려주도록 바꿨다. 최종 2회에서 DB 응답 5,398 B와 5,695 B, 반대로 DB에 보낸 데이터는 71,060 B와 74,579 B였다. 철회부터 해당 10명의 최신 응답까지 p95는 각각 833 ms와 676 ms였다. 30분 가상 시각 실험의 새 조회 1,600건은 최초 100건, 연결 후 100건, 120초마다 보조 확인 1,400건이다.
