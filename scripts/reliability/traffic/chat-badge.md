# 채팅 중 미확인 알림 재조회

[작업 #299](https://github.com/ljh8450/oneul-shareroom/issues/299) · [100명 사용 기준 #282](https://github.com/ljh8450/oneul-shareroom/issues/282) · [정기 조회와 메시지 모형](session-wire.md)

## 조건과 재현

JDK 25와 Docker의 임시 PostgreSQL 17.12를 사용한다. 로컬 시드에서 50쌍 100개의 기존 세션과 채팅 소켓을 열고 연결 풀 4개로 진행했다. 새 실험 파일을 기존 코드와 후보 측에 똑같이 적용한다. 아래는 별도 기준 작업 트리를 만든 상태에서 후보 루트의 PowerShell 예시다. 부하 실행은 루프백만 허용한다.

```powershell
$lab=(Resolve-Path scripts/reliability/traffic/traffic.gradle).Path
$env:SHAREROOM_RELIABILITY='streams'
foreach ($v in 'before','after') {
    $env:SR_BADGE=$v
    if ($v -eq 'before') { Push-Location ../recording-checks/backend } else { Push-Location backend }
    try {
        .\gradlew.bat --offline --max-workers=2 --console=plain -I $lab test --tests '*BadgeTrafficTest'
        if ($LASTEXITCODE) { throw 'badge experiment failed' }
    } finally { Pop-Location }
}
```

기준은 9525f501c46e497e7ad3236413ab46a2b22d8eeb와 같은 트리다. 서버 회귀는 OidcSessionIntegrationTest.chatBadge* 및 chatSocket*에서 확인한다. Chrome은 로컬 프런트 빌드와 모의 HTTP·WebSocket·가상 시계를 사용한다. 프런트 빌드 후 루트에서 `node scripts/chat-badge-smoke.mjs <playwright-core/index.mjs 경로>`와 `node scripts/chat-refresh-smoke.mjs <같은 경로> frontend/dist`를 실행한다. 첫 실험에서 요청 도중 화면을 옮기면 개수가 1에 머물렀다. 미완료 요청만 HTTP로 넘기고 다시 확인하니 9로 바뀌었다. 실제 푸시 전송과 기기별 백그라운드 동작은 별도다.

## 같은 시드에서 비교한 결과

| 실험 | 기존 HTTP | 활성 소켓 |
| --- | ---: | ---: |
| 동시 400회 확인 p95 중앙값 | 160.305 ms | 29.235 ms |
| 10 ms 간격으로 시작한 400회 확인 p95 중앙값 | 9.174 ms | 4.270 ms |
| 동시 400회 DB 응답 중앙값 | 576,620 B | 22,470 B |
| 50명 발신과 100명 확인 동시 실행 시 배지 p95 | 343.989 ms | 34.254 ms |
| 같은 시험에서 상대방 50명 수신 p95 | 454.776 ms | 236.734 ms |
| 준비 단계 100회 p95 | 144.235 ms | 237.669 ms |

각 조건을 세 번 실행해 2,400회씩 대조했다. 준비 단계와 채팅 경합은 각각 1회로 분리했다. 준비 단계는 새 쿼리의 첫 실행 비용이 포함돼 느렸다. 앞뒤에 HTTP로 계정별 실제 합계를 대조하고, 발신자를 바꾼 뒤 읽지 않은 건수가 변경된 경우도 확인했다. 브라우저의 기존 500ms 대기와 서비스 워커 푸시 지연은 서버 확인 시간에서 제외했다. 정상 화면의 읽음 처리로 충분한 경우에는 추가 확인을 시작하지 않는다.

## 계산과 제한

- 31일, 매일 36회 집중 구간마다 100명에 4회 추가 확인이라는 가정이다. 이전 모형에서 이 추가분만 빼고, 새로 측정한 여섯 구간 중 제공자마다 가장 큰 전송량을 넣는다. 새 응답의 숫자 길이에 건당 8 B를 할증하고 초기·재연결 4회에 ready 프레임 증가 13 B, 정적 자산 gzip 차이도 더한다.
- HTTP 길이는 헤더 필드와 본문 근사, WS는 서버에서 보낸 텍스트와 프레임, DB는 CountingSockets의 양방향 누계 차이다. 웹에서 DB로 보낸 길이도 웹 예산에 포함한다. 실제 계량과 네트워크 부가 비용, 새 로그인, 원본 파일·음성·외부 AI를 모두 포괄할 수 없다.
- 소켓을 쓸 수 없거나 잘못된 응답이면 HTTP로 돌아간다. 반복 단절이나 여러 탭 등으로 두 방식 모두 비용이 발생할 수 있다. 수신 실패 시 재시도 비용은 별도로 검토해야 한다. 이 시험만으로 100명 운영이나 전체 무료 한도 준수를 승인하지 않는다.