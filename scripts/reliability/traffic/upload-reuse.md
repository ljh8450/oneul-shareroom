# 업로드 직후 최초 열람에서 DB 본문 재전송 줄이기

[#282](https://github.com/ljh8450/oneul-shareroom/issues/282) · [기존 동시 열람 시험](assets.md) · [HTTP와 PG17 검증](../../../backend/src/test/java/com/oneul/shareroom/auth/UploadReuseIntegrationTest.java)

## 바꾼 경로

사용자가 방금 업로드한 자료를 첫 열람자가 요청하면 이전에는 DB에서 원문을 다시 받았다. 개인 파일, 회차 자료와 교체 버전, 친구·팀·회의 채팅 첨부를 성공적으로 저장한 직후에만 기존 메모리 캐시의 빈 공간을 사용한다. 게시 이벤트에는 파일 본문을 넣지 않는다.

- 저장 트랜잭션이 성공하면 검증된 요청 바이트를 한 번 복사한다. 사본의 SHA-256이 접수 시 값과 같을 때만 등록한다. 동시 복사는 하나로 제한한다. 복사 중이거나 여유가 없으면 건너뛴다. 미등록·롤백·재시도·무결성 불일치·캐시 오류 시 기존 조회 경로를 사용한다.
- 캐시는 원본과 축소본 합계 10 MiB·32개, 등록 후 2분 한도를 유지한다. 업로드가 기존 항목을 밀어내거나 만료를 연장할 수 없다. 철회가 커밋되면 같은 자료의 메모리 사본을 모든 버전에서 제외한다.
- 채팅은 방 종류·메시지를 구별하고 첨부의 실제 파일 ID로 버전을 확인한다. 사용자별 접근권과 현재 버전은 매번 DB에서 검사한다. 권한이 사라지면 캐시가 있어도 응답에 원문을 넣지 않는다. 조건부 요청의 304도 같은 검사를 거친다.

## 결과

2026년 12월 25일 KST, Windows JDK 25, 로컬 Spring HTTP, 모의 OIDC와 격리 PostgreSQL 17.12를 사용했다. 단위 및 통합 14건이 통과했다. 원격 서비스와 운영 파일은 사용하지 않았다.

| 측정 | 캐시를 비운 경우 | 저장 직후 재사용 |
| --- | ---: | ---: |
| 64 KiB 자료 100건 열람 시 DB → 앱 JDBC 수신 합 | 7,100,309 B | 134,552 B |
| 같은 요청에서 브라우저 역할의 HTTP 클라이언트가 받은 원본 본문 합 | 6,553,600 B | 6,553,600 B |

DB 응답은 6,965,757 B(98.10%) 줄었다. 한 사용자가 서로 다른 텍스트 자료 100개를 차례로 등록했다. 각 자료에서 바로 GET을 실행하고, 시험용 트랜잭션으로 캐시만 비운 뒤 같은 URL을 한 번 더 열었다. 두 응답 모두 원본과 일치했다. 두 번째 요청 직전에 캐시를 비워 기존 첫 열람 조건을 재현했다. 같은 빌드의 짝 비교이며, 100명이 서로 다른 파일을 동시에 여는 시험은 수행하지 않았다. 이전의 동일 자료 100명 동시 열람 시험도 함께 통과했다.

친구가 65,536 B 첨부를 처음 열 때 DB 수신량은 1,485 B였다. 같은 키로 두 번 전송한 메시지는 한 건만 남았고 조건부 조회는 304였다. 친구 관계 해제 후에는 일반 조회와 조건부 조회가 모두 404였다. 별도 시험에서 팀 권한 회수, 새 버전과 기존 버전의 원문, 개인 자료의 다른 사용자 접근 거부, 충돌·철회·롤백·만료·허용량·잘못된 검산값을 확인했다.

수치는 GET 구간의 JDBC 소켓 읽기 합계이며 세션·권한·버전 등 부가 응답도 포함한다. 업로드 요청과 파일의 영속 저장량·백업·동기화량, HTTP 헤더와 운영 TLS, 공급자 집계는 포함하지 않는다. 등록 후 한 번도 열지 않으면 복사와 검산 비용만 추가된다. 서버 재시작·만료·공간 부족·다른 인스턴스로의 분산이 있으면 같은 절감률을 기대할 수 없다. 월 무료 한도나 실제 100명 동시 성능은 별도로 검증한다.

## 재현

운영 환경 변수가 없는 개발 장비에서 JDK 25, Docker, postgres:17.12 이미지와 로컬 Gradle 의존성을 준비한다. 저장소 루트에서 아래와 같이 실행한다.

```sh
(cd backend && ./gradlew --offline --max-workers=2 --console=plain test \
  --tests '*UploadReuseIntegrationTest' --tests '*FileBodyCacheTest' --tests '*FileDeliveryTest' \
  --tests '*OidcSessionIntegrationTest.revalidatesChatAttachmentsWithCurrentRoomAccess' \
  --tests '*OidcSessionIntegrationTest.validatesFileUploadsAndProtectsOriginalVersionsAndDownloads' \
  --tests '*OidcSessionIntegrationTest.isolatesFriendTeamAndMeetingChatIncludingRevocationAndRetries' \
  --tests '*OidcSessionIntegrationTest.chatSocketDeliversOnlyCommittedAuthorizedMessages')
grep -hE 'UPLOAD_REUSE|UPLOAD_CHAT|FILE_FANOUT' backend/build/test-results/test/TEST-*.xml
```

`UploadReuseIntegrationTest` 1건, `FileBodyCacheTest` 6건, `FileDeliveryTest` 3건, `OidcSessionIntegrationTest` 선택 4건을 확인한다. 세션과 드라이버의 준비된 쿼리 상태에 따라 수신량은 소폭 달라질 수 있다.
