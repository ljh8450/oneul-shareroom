# AI 검토의 원본 조회와 적용 이력

[작업 #301](https://github.com/ljh8450/oneul-shareroom/issues/301) · [100명 목표 #282](https://github.com/ljh8450/oneul-shareroom/issues/282)

## 설계

상세 보기와 원본으로 재시도할 때, 작업자가 처리할 때는 원래 입력이 필요하다. 현재 대상 조회, 선택 적용과 취소, 입력 또는 결과 삭제는 AI 작업의 소유자와 팀, 접근 조건, 버전과 동의 시점에 필요한 정보만 사용한다. 기존 잠금 순서를 유지하고 이 경로에서 입력의 audio, image, photo, ink 필드를 PostgreSQL에서 제외한다. 원본과 결과의 저장·삭제 규칙은 바꾸지 않는다.

적용 내역은 한 SQL로 읽고 개별 처리 시 해당 작업의 지정한 적용만 가져온다. 적용 시각이 같으면 적용 ID 순, 항목은 리소스 ID와 변경 ID 순이다. 같은 리소스를 여러 번 수정한 경우와 자식이 없는 내역을 보존한다. 재시도 허용 검사는 이력 존재 여부만 읽는다. 회의 최종 버전과 실행 취소 순서는 기존 검사를 유지한다.

## 조건과 재현

기준 [#300](https://github.com/ljh8450/oneul-shareroom/commit/692d2dcd3bd9a6608b598676913e2aab45a9c34a)과 변경본을 별도 트리에 둔다. JDK 25, 로컬 Docker의 PG 17.12·연결 4개, 합성 계정과 HTTP를 사용한다. 작업 한 건의 128 KiB는 실제로 재생할 수 없는 임의 바이트다. Base64와 접두사를 합치면 174,787 B다. 검토 대기 상태를 직접 구성하고 외부 AI는 호출하지 않는다.

```powershell
$lab=(Resolve-Path scripts/reliability/traffic/traffic.gradle).Path
$env:SHAREROOM_RELIABILITY='streams'
foreach ($v in 'before','after') {
    $env:SR_AI_REVIEW=$v
    if ($v -eq 'before') { Push-Location ../chat-badge/backend } else { Push-Location backend }
    try {
        .\gradlew.bat --offline --max-workers=2 --console=plain -I $lab test --tests '*AiReviewTrafficTest'
        if ($LASTEXITCODE) { throw 'review experiment failed' }
    } finally { Pop-Location }
}
```

권한과 동의 철회, 원본 확인과 실행 취소 재생, 동일 시각의 이력과 빈 항목은 OidcSessionIntegrationTest.aiReviewRead*와 기존 ai*에서 검증한다.

## 전후 결과

예열 1회 후 3회 측정한 구간별 중앙값이다. DB 응답은 CountingSockets에서 잰 바이트로, 저장량이나 네트워크 전체 비용과 다르다.

| 검토 단계 | 기존 DB 응답 (B) | 개선 DB 응답 (B) |
| --- | ---: | ---: |
| 현재 대상 조회 | 176,504 | 1,704 |
| 선택 적용 | 177,596 | 2,756 |
| 적용 취소 | 177,535 | 2,675 |
| 상세 보기 | 177,224 | 177,184 |
| 원본 삭제 | 176,413 | 1,613 |
| 위 5개 중앙값의 합 | 885,272 | 185,932 |
| 별도 작업에서 결과만 삭제 | 176,413 | 1,613 |

검토 5단계의 HTTP 본문 합은 양쪽 모두 176,665 B였다. 미디어 없는 별도 조회에서 이력 20건·변경 40개의 이력 관련 SQL이 41→1건, 전체 명령은 48→8건이었다. 이력이 없을 때 관련 SQL은 양쪽 모두 한 건이다.

이전 #300의 분할 백업·PC 무변경·소켓 처리율 100% 가정에 이 검토만 매일 15건 더하면 월 DB 4.763→4.438 GB다. 업로드와 작업 생성, 모델 호출, 사본 변경 및 재시도는 제외했다. 기존 AI 상한과 원본 보관 정책은 그대로다. 실제 무료 제공 용량이나 100명 전 기능 인수의 근거로 단독 사용하지 않는다.