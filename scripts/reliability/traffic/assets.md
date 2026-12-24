# 파일 전송과 AI 작업 배정 검증

2026년 12월 25일 로컬 합성 시험에서 서버 29건과 Chrome 시나리오가 통과했다. 운영 DB, 실제 사용자 파일, 외부 AI 호출을 사용하지 않았다. 파일·AI 변경을 분리한 빌드에서 채팅 전송 POST는 기존 구현을 사용했다. 전체 변경의 통합 검증은 별도로 진행한다.

## 전후 결과

| 조건 | 기존 | 변경 후 | 확인한 범위 |
| --- | ---: | ---: | --- |
| 같은 256 KiB 파일을 100명이 처음 열 때 원본 로더가 반환한 본문 | 26,214,400 B | 262,144 B | 본문 100회 → 1회, 변경 후 권한 검사 100회 |
| 합성 PNG의 미리보기와 원본을 번갈아 다시 요청할 때 추가 본문 | 4,509,953 B | 0 B | 두 번째 조합에서 두 요청 모두 304 |
| 384 KiB 녹음 한 건의 재검사 1회당 입력 JSON | 524,427 B | 105 B | 재검사 4회 합계 2,097,288 B 감소 |
| AI 대기열 첫 10회 배정에 포함된 사용자 | 1명 | 10명 | 100명, 109건 |
| 첫 30회 배정에 포함된 사용자 | 21명 | 30명 | 같은 대기열 |
| 첫 100회 배정에 포함된 사용자 | 91명 | 100명 | 같은 대기열 |

**파일.** `FileBodyCacheTest`에서 기존 `FileDelivery.read`를 100회 실행하고 같은 입력으로 캐시를 비운 서버에 가상 스레드 100개를 동시에 시작했다. 로더는 DB의 버전 일치 시 본문을 생략하는 계약을 모사한다. 실제 권한 회수와 파일 버전 접근은 PostgreSQL 통합 시험 2건에서 확인했다. 서버는 매번 DB 권한과 버전을 확인하고 불변 원본과 축소본만 프로세스 메모리에 합계 10 MiB, 최대 32개, 로드 후 2분까지 재사용한다. 만료된 항목은 접근 시 또는 30초 주기 청소 시 제거한다. 프로세스 재시작·만료·퇴출·서로 다른 파일에는 첫 조회 비용이 든다.

**브라우저.** Chrome 159에서 시드 278의 1024×1024 PNG와 512×512 축소본을 사용했다. 기존 화면은 두 형식을 바꿀 때 직전 항목이 사라졌으므로 비교 기준은 두 본문 크기의 합이다. 변경 후 같은 카드에서 두 형식을 다시 열면 각각 서버 확인 후 304로 재사용한다. 접근 회수 후 404에서 이미지를 숨기고, 축소 실패 시 원본과 다운로드 파일의 바이트가 일치했다. 캐시는 화면 메모리 합계 10 MiB·최대 8개다. 축소본과 원본을 처음 모두 받으면 브라우저에는 두 본문이 전송된다.

**AI.** PostgreSQL 17.12에 첫 사용자 10건, 이후 99명이 각 1건씩 등록한 순서로 대기열을 구성했다. 생성순 조회와 실제 작업 배정 순서를 비교했다. 사용자별 가장 오래된 건을 대상으로 마지막 배정 시각을 반영해 이미 기다리던 사용자가 먼저 기회를 얻는다. 한 사용자의 10건은 원래 순서를 지켰다. 배정 시험은 외부 전송 전에 종료하므로 실제 처리 완료 건수와 구분한다. 전역 일일 호출 한도와 중복 방지, 녹음의 전사·생성 예산은 유지한다. 하루 호출 30회라면 모든 사용자의 당일 AI 처리까지 보장할 수 없다.

녹음은 시드 42의 데이터를 사용했다. 동일한 행에서 전체 입력과 미디어를 제외한 입력을 각각 JSON으로 직렬화해 크기를 비교했다. 전사 직전, 전사 저장, 생성 직전, 완료 시점의 재조회 4건은 `pg_stat_statements`로 확인했다. 녹음 동의와 출처 재검사를 유지하고 원본 상세 조회도 가능하다.

이 표의 바이트는 해당 본문만 센 값이다. PostgreSQL 소켓 전송량, HTTP 헤더, 암호화 비용, 사용량 대시보드 수치는 별도 측정이 필요하다. 서로 다른 파일의 저장량과 백업량은 줄지 않는다. 이 결과로 월 무료 한도 준수나 100명의 동시 응답 시간을 판정할 수 없다.

## 재현

운영 환경 변수를 제거한 저장소 루트에서 JDK 25, Docker, PostgreSQL 17.12 이미지와 Gradle 의존성을 준비한다. 브라우저 시험은 Node 24, Chrome과 설치된 `playwright-core/index.mjs` 절대 경로를 가리키는 `PW`를 사용한다. 브라우저 요청은 모두 가로챈다.

```sh
(cd backend && ./gradlew --offline --max-workers=2 --console=plain test \
  --tests '*AiReliabilityTest' --tests '*FileBodyCacheTest' --tests '*FileDeliveryTest' \
  --tests '*OidcSessionIntegrationTest.revalidatesChatAttachmentsWithCurrentRoomAccess' \
  --tests '*OidcSessionIntegrationTest.validatesFileUploadsAndProtectsOriginalVersionsAndDownloads')
grep -hE 'AI_DISPATCH|AI_RECHECK|FILE_FANOUT' backend/build/test-results/test/TEST-*.xml
(cd frontend && npm ci && npm run build)
node scripts/file-delivery-smoke.mjs "$PW"
```

서버 결과는 `AiReliabilityTest` 20건, `FileBodyCacheTest` 4건, `FileDeliveryTest` 3건, `OidcSessionIntegrationTest`에서 선택한 2건이다. 브라우저 출력의 `reads`, `avoidedRepeatBytes`, `errors`를 확인한다. PNG 인코딩에 따라 크기는 달라질 수 있다.
