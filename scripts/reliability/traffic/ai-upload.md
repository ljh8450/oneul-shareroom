# AI 원본과 중복 요청, 개인 파일 재사용 검증 (#305)

기준은 #304가 병합된 1894a1e 소스 트리다. 2026년 12월 25일 Windows 로컬에서 서버와 브라우저를 나눠 시험했다. 합성 자료만 사용했고 운영 웹·DB, 외부 AI와 실제 음성 기기는 사용하지 않았다.

## 무엇을 확인했나

- AI 작업 생성·재시도·상세의 `?omitMedia=1`은 응답에서만 `input.audio`, `image`, `photo`, `ink`를 뺀다. 원본을 열 때마다 일반 상세 GET으로 소유자·현재 자료 접근권·녹음 동의를 확인한다. 예전 클라이언트는 옵션 없이 전체 응답을 받는다. 재시도에서는 서버가 허용한 값만 PostgreSQL에서 합쳐 저장하고 전사 체크포인트를 활용한다.
- AI 초안 화면은 같은 계정·작업 화면에서 마지막으로 접수한 입력의 지문과 작업 ID만 메모리에 기억한다. 같은 입력을 제출하면 이전 작업을 다시 확인하거나 명시적으로 새 작업을 만들 수 있다. 새 화면·다른 탭·다른 계정에는 이 기록이 이어지지 않는다. 참고 자료가 바뀔 수 있어 같은 입력이라도 결과를 자동으로 적용하지 않는다. 통신 결과가 불확실한 쓰기는 기존 멱등성 키 처리를 유지한다.
- 개인 파일을 새로 첨부할 때만 기본 해제된 재사용 옵션을 제공한다. 선택하면 `POST /api/files?reusePrivate=true`로 파일을 전송한다. 기존 파일 확인 또는 이전 성공 응답은 200, 새 저장은 201이다. 회차와 버전 추가 경로는 기존대로다. 이 선택은 저장 중복을 줄일 수 있으며 최초 업로드 전송량은 그대로다.

## 서버 재현

JDK 25, 오프라인 Gradle 캐시, 로컬 Docker에 준비한 PostgreSQL 17.12 이미지를 사용한다. 두 작업 트리 모두에 후보의 같은 `traffic.gradle`을 적용한다. 운영 DB·서비스 키 환경변수 없이 후보 저장소 루트에서 PowerShell로 실행한다. 예시에서 기준 트리는 형제 폴더 `today-panels`다.

```powershell
$lab = (Resolve-Path scripts/reliability/traffic/traffic.gradle).Path
$env:SHAREROOM_RELIABILITY = 'streams'
foreach ($variant in 'uploadBefore','uploadAfter') {
    $env:SR_AI_REVIEW = $variant
    $backend = if ($variant -eq 'uploadBefore') { '../today-panels/backend' } else { 'backend' }
    Push-Location $backend
    try {
        ./gradlew.bat --offline --max-workers=2 --console=plain -I $lab test --tests '*AiReviewTrafficTest'
        if ($LASTEXITCODE -ne 0) { throw 'AI traffic check failed' }
    } finally { Pop-Location }
}
Push-Location backend
try { ./gradlew.bat --offline --max-workers=2 --console=plain test --tests '*AiReliabilityTest' }
finally { Pop-Location }
```

실제 로컬 HTTP 세션과 JDBC 연결 4개를 쓴다. 자동 워커 예약을 꺼두고 각 단계에서 같은 작업 처리기를 한 번씩 호출한다. 외부 전사·생성만 합성 함수로 교체했다. 난수 128 KiB를 인코딩한 174,787 B 음성 필드는 재생하지 않는다. 화면 폴링·사용자 대기·제공자 지연을 제외하고 저장, 권한 재검증, 호출 한도, 전사 체크포인트, 성공·실패 처리까지 실행한다.

**통과** · 두 버전에서 업로드 실험을 완료했다. 후보의 별도 `AiReliabilityTest` 21건이 통과했다. 필기 이미지·사진·획만 생략하는 응답, 같은 요청 키로 전체 원본 다시 읽기, 타인 요청 거절, 첨부 철회 뒤 전체·경량 상세와 재접수 거절, 녹음 동의 철회 뒤 두 응답에서 원본 제거를 포함한다.

로그의 `AI_REVIEW`에서 예열 0회차를 제외한다. 각 회차별로 아래 단계의 `body`, `fromDb`, `toDb`, `durationUs`, `db.calls`를 각각 합산한 뒤 1~3회차의 중앙값을 구한다. 워커의 status 0은 HTTP를 거치지 않는 내부 처리다.

| 구간 | 포함한 단계 | 웹 응답 본문 B | DB→서버 B | 서버→DB B | SQL 호출 수 | 합산 시간 ms |
|---|---|---:|---:|---:|---:|---:|
| 정상 성공 | success-start, worker, completed | 350,518 → 922 | 531,081 → 180,189 | 182,150 → 181,969 | 58 → 56 | 174.574 → 180.742 |
| 생성 실패 후 명시적 재시도 성공 | failure-start, worker, failed, retry, workerRetry, completed | 700,616 → 1,424 | 1,235,807 → 359,223 | 361,844 → 186,642 | 103 → 99 | 227.616 → 221.324 |
| 위에서 재시도 POST만 | failure-retry | 175,043 → 245 | 351,834 → 1,588 | 176,774 → 1,841 | 16 → 15 | 42.138 → 41.104 |
| 전체 상세 단독 | success-original | 175,475 → 175,475 | 176,944 → 176,944 | 779 → 780 | 9 → 9 | 28.634 → 41.014 |

이전 UI는 응답의 원본을 바로 보여줬다. 후보에서 실제로 원본을 한 번 열면 정상 성공 구간에 전체 상세 비용을 더해 웹 본문 176,397 B, DB 응답 357,133 B가 된다. 원본을 반복해 열 때마다 다시 더한다. 동일 키 재전송과 원본 삭제 시험은 별도다. 웹 본문은 HTTP 헤더·압축·TLS를 제외한 값이며 JDBC 계수는 공급자 청구량과 다를 수 있다. 성공 경로 시간은 소폭 증가했다. 3개 표본으로 속도나 동시 처리 성능을 보장할 수 없다.

한도는 한국 시간 기준 서비스 전체 하루 30회다. 정상 음성 작업은 전사 1회와 생성 1회, 생성 실패 후 같은 음성의 재시도까지는 전사 1회와 생성 2회였다. 같은 키의 재전송은 추가 호출 0회다. 각 버전에서 예열 포함 4쌍이 합계 20회로 검증됐다. 다른 AI 호출과 실패가 전혀 없을 때 최대 신규 음성 15건/일이다. 31일 내내 15건씩 원본을 열지 않으면 웹 본문 약 0.163 → 0.00043 GB, DB 응답 0.247 → 0.084 GB다. 제공자에게 보내는 음성·프롬프트, 백업, 저장 용량은 별도다. [기존 작업 검토 실험](ai-review.md)과 이중 합산하지 않는다.

## 브라우저 재현

후보 루트에서 이미 설치한 Node 24.22.3, Chrome과 Playwright Core를 이용한다. npm 캐시는 미리 준비한다. 화면 스크립트는 로컬 Vite 번들과 모의 API를 사용한다.

```powershell
$pw = (Resolve-Path ../issue-07-browser/node_modules/playwright-core/index.mjs).Path
Push-Location frontend
try {
    npm.cmd ci --offline --ignore-scripts --no-audit --no-fund --cache ../../npm-cache
    npm.cmd run build --offline
} finally { Pop-Location }
node scripts/ai-reuse-smoke.mjs $pw chrome --drafts-only ../today-panels
node scripts/ai-reuse-smoke.mjs $pw chrome --checks-only
node scripts/ai-panel-smoke.mjs $pw chrome
node scripts/reliability/traffic/reuse-files-smoke.mjs $pw
```

- **통과** · 같은 글을 두 번 제출하고 이전 작업을 선택하면 작업 접수 POST가 2 → 1건, 최신 권한 확인 상세 GET이 0 → 1건이었다. 명시적 새 생성과 수정한 글은 요청을 유지하고 403 직후에는 새 요청을 보내지 않았다. 실제 제공자 청구량은 측정하지 않았다.
- **통과** · 입력 보조의 날짜·시간·실패 재시도와 동일 전사 요청, 승인·권한 경계, 회의 화면 이동을 확인했다. 회의 전사 화면은 경량 상세 1회와 원본 상세 1회를 분리하고 동의 철회·세션 만료 때 원본을 닫았다. 상태 확인 503 때 원본을 숨기고 권한 재검증 후 편집 내용을 유지했다.
- **통과** · Chrome 159, 폭 390px, 64 KiB 개인 파일로 6회 업로드를 모의했다. 기본 해제, 502 후 선택별 이전 키 두 개 복구, 200과 201 안내, 완료 후 새 키, 새 버전과 회차의 옵션 비노출을 확인했다. 팀 파일 후보 9개 중 연결 제안 1개, 파일 본문 GET 0건이었다. 브라우저 시험은 실제 서버의 파일 내용 일치 판정이나 저장량을 검사하지 않는다.

50명 또는 100명이 같은 날 사용해도 외부 호출 허용량은 동일하다. 이 실험은 요청당 비용과 한 화면의 중복 방지 동작을 확인한다. 일일 인원 전체의 운영 부하, 실서비스 요금, 실제 전사 품질과 지연 검증은 범위 밖이다.
