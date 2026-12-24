# 100명 채팅과 첫 화면, 회의 사용 비용 비교

[#291](https://github.com/ljh8450/oneul-shareroom/issues/291) · [#282](https://github.com/ljh8450/oneul-shareroom/issues/282) · [개선 전 5d816db](https://github.com/ljh8450/oneul-shareroom/commit/5d816db6c2338dedfc4a334f8a130c65366c13d2)

## 읽기 경계

[자료 목록과 권한 회귀](files-entry.md) · [녹음 동의와 피드백 확인](ai-consent.md)

합성 로그인에서 사용자별 직렬화 속성 3개의 길이가 47·205·3,795 B였다. 64 B까지는 원본을, 65 B 이상은 같은 세션·속성의 현재 지문을 매번 조회한다. 변경되면 같은 연결에서 세션 식별자와 지문을 한 번 더 대조한 뒤 실제 바이트를 읽는다. 동일한 20분·512건 범위에 있는 직렬화 원문에만 적용한다. DB 세션·속성 삭제, 만료, 회전 및 쓰기 권한은 계속 검사한다. 속성 저장과 복원 형식은 그대로다. 세션 조회를 기본 원문 방식으로 되돌릴 때는 기존 `shareroom.session.compact=false` 설정을 사용할 수 있다.

오늘과 회의의 파일 첫 목록은 화면이 처음 표시되는 같은 시점에 AI와 첨부 패널 둘이 각각 조회하던 요청이다. 같은 계정과 작업 화면에서만 공유하고 각각 취소할 수 있다. 권한이나 계정이 바뀌거나 다음 목록을 요청하면 다시 조회한다. 회의 피드백 정리는 현재 불러온 원문에만 적용하며 위치·해결 상태로 표시 순서를 바꿔도 종류·문장이 다른 의견을 한꺼번에 선택하지 않는다.

동의 상태 조회는 현재 활성 멤버십과 회차 공개 범위, 정책을 포함한 SQL 한 번으로 처리한다. 동의 변경과 녹음 직전에는 기존 잠금과 검증을 유지한다. 최초 확인 이후 미동의·비활성 상태로 패널이 화면 밖에 있으면 다음 표시 때 다시 확인한다. 미동의·비활성 화면 안에서는 30초, 동의·전사 등 활성 상태에서는 2초다. 녹음 중 별도 1초 검사를 유지한다. 사용자 행동과 재진입·오류가 확인 횟수를 늘릴 수 있다.

## 로컬 재현

운영 시스템에 접속하지 않는다. JDK 25, PostgreSQL 17.12 Testcontainers와 Node 24를 사용한다. 기준과 후보를 담은 두 작업 트리를 준비한다. 다음 명령은 각각의 저장소 루트에서 실행한다. `$lab`은 양쪽 모두 후보 트리의 절대 경로를 사용한다. DB 이름과 루프백 주소, 모의 OIDC 발급자, Hikari 최대 연결 4개를 검사한다.

```powershell
$lab = (Resolve-Path '../session-wire/scripts/reliability/traffic').Path
$env:SHAREROOM_RELIABILITY = 'streams'
$env:SR_VARIANT = 'after'
$env:SR_ENTRY_TIMINGS = 'true'
$env:SR_FILES = 'one' # 기준은 two
$logs = New-Item -ItemType Directory -Force -Path (Join-Path $env:TEMP "oneul-desk-$env:SR_FILES")
Push-Location backend
try {
    .\gradlew.bat --offline --max-workers=2 --console=plain -I "$lab/traffic.gradle" test --tests '*DesktopTrafficTest' *> "$logs/desk.log"
    if ($LASTEXITCODE) { throw 'Desktop test failed' }
    foreach ($n in 1,2,3) {
        .\gradlew.bat --offline --max-workers=2 --console=plain -I "$lab/traffic.gradle" test --tests '*LiveTrafficTest' *> "$logs/load$n.log"
        if ($LASTEXITCODE) { throw 'Live test failed' }
    }
} finally { Pop-Location }
```

[기존 채팅 시험](burst-capacity.md)은 동일 V48 데이터와 10·30·50·100명, 100명은 연결 4개에 50쌍, 400개 메시지와 200개 읽음 처리로 구성한다. 실행마다 p95를 구한 뒤 세 실행의 중앙값과 실패 횟수를 확인한다. 동일 조건의 직전 기록과 비교하며 호스트 부하가 다를 수 있다. 브라우저, 외부 네트워크, 실제 최초 기동과 로그인은 포함하지 않는다.

[데스크톱 HTTP 시험](java/DesktopTrafficTest.java)은 한 사람당 미계획 할 일 12개와 100개 개별 세션으로 계정과 오늘 묶음 응답을 확인한다. 이어 배지·발표·루틴·회고·통계·AI·첨부를 사용자당 최대 3개씩 동시에 조회한다. 파일 GET 수만 두 번과 한 번으로 다르다. 브라우저에서 관측한 경로를 적용한 재생이며 실제 페이지 렌더 시간은 제외한다. 이어 10개 팀 각 10명이 자기 회차의 녹음 동의 상태를 조회한다. 각 시험은 최초 예열을 제외하고 3번 측정한다. 응답 본문, 응답 필드 길이의 근사값, PG 양방향 전송량과 API·동선 지연을 구분한다.

[PC 동기화](../../../ops/standby/cipher-sync.md)는 별도 실험이다. 운영 경로를 교체하지 않는다. 기존 클라우드 작업·일별 백업과 비용을 구분한다. 월 환산에는 실제 변경된 표의 전체 크기, 대용량 첨부 파일, 원격 AI, 미디어와 외부 제공자별 전송 집계가 추가로 필요하다.
