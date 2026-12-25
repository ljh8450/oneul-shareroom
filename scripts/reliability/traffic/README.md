# 10인 협업의 전송량 재현

운영 로그의 방향과 단위, 첫 화면과 할 일 저장의 로컬 비교는 [작업별 DB 전송량과 웹 전송량](operation-traffic.md)에 정리했다.

[#280](https://github.com/ljh8450/oneul-shareroom/issues/280) · 비교 기준은 5845b9b13365d08c36872315aecc5294cc68936f다. 실제 서비스로 보내는 요청은 없다. 로컬 Docker와 JDK 25를 사용하고 운영 환경 변수는 제거한다. 이 폴더의 시험 코드를 두 버전에 똑같이 적용한다. 테스트는 기존 ServiceReliabilityTest의 Testcontainers, V48, 외부 설정 차단, 루프백 모의 인증과 시드 20261221을 쓴다. 로그인한 10명을 두 명씩 묶고 방마다 메시지 35개를 적재한다. 사용자는 최신 30건을 열어 둔다.

## 실행

후보 저장소 루트에서 실행한다. 기준본을 따로 준비했다면 첫 명령을 건너뛴다. 첫 빌드에는 Gradle 의존성과 postgres:17.12 이미지가 필요하다.

```sh
git worktree add --detach ../traffic-base 5845b9b13365d08c36872315aecc5294cc68936f
lab="$PWD/scripts/reliability/traffic"
(cd ../traffic-base/backend && SR_VARIANT=before ./gradlew --console=plain -I "$lab/traffic.gradle" test --tests '*ActiveTrafficTest') > before.log
(cd backend && SR_VARIANT=after ./gradlew --console=plain -I "$lab/traffic.gradle" test --tests '*ActiveTrafficTest') > after.log
python3 -I -B "$lab/summarize.py" before.log after.log > traffic.json
node --test scripts/chat-history.test.mjs
```

두 로그는 로컬에만 둔다. 요약에는 경로·사용자값·내용 없이 바이트와 표본만 포함한다. 브라우저 검증은 Node 24로 각 버전의 frontend에서 npm ci와 npm run build를 실행한 뒤, 후보 루트에서 Chrome과 Playwright의 WebKit으로 진행한다. PW는 설치한 playwright-core/index.mjs의 절대 경로다.

```sh
node scripts/chat-refresh-smoke.mjs "$PW"
node scripts/file-delivery-smoke.mjs "$PW"
export SHAREROOM_PLAYWRIGHT_MODULE="$PW"
node scripts/quiet-poll-smoke.mjs ../traffic-base/frontend/dist --baseline
node scripts/quiet-poll-smoke.mjs frontend/dist
node scripts/quiet-poll-smoke.mjs ../traffic-base/frontend/dist --baseline --webkit
node scripts/quiet-poll-smoke.mjs frontend/dist --webkit
```

## 해석

- 가상 시간으로 화면의 요청 순서를 재생한다. 10개 인증 세션을 동시에 시작하고 실제 HTTP와 로컬 PostgreSQL을 사용한다. 경로를 한 번씩 예열하고, 압축 허용 응답을 복원해 일반 응답과 대조한 뒤 7개 구간을 순서대로 3번 반복한다. 각 반복의 메시지는 다음 반복에 남는다. 속도와 처리 용량을 판정하지 않는다.
- 조회 지연 100ms를 가정한다. 친구 목록·발표 목록·배지는 각각 180초다. 브라우저 검사는 응답 지연 없이 첫 진입을 제외하고 180초 정각까지 센다. 서버 시험은 첫 진입을 포함하고 마지막 경계는 제외한다.
- 채팅은 무변경 180초와 600초를 따로 측정한다. 집중 구간은 마지막 메시지를 확인한 뒤 각 방에서 20초 동안 8회 교대로 저장하는 상황이다. 저장 40건과 양쪽의 읽기 80건을 확인한다. 운영 중 푸시·읽음 표시 등 부가 동작은 제외한다. 긴 대기 후 푸시가 없다면 다음 확인은 최대 24초 뒤다. 이름 등 기존 항목은 60초 경과 후 첫 전체 조회에서 반영한다.
- body는 HTTP 본문, toDb와 fromDb는 JDBC 소켓 양쪽 바이트다. HTTP 헤더·TLS·TCP, 외부 API, 원격 풀러 및 실제 사용자의 분포는 반영하지 않았다. 3회 중앙값으로 방향별 변화를 읽는다. 일정과 할 일 묶음은 첫 조회 요청 20건이며 시나리오의 1초 표시는 1회 단위다.
- 로컬 표본에서 무변경 600초의 채팅 요청은 2,400→300건, 응답 본문 15,912,480→139,293 B, DB 응답 32,677,773→3,237,741 B였다. 집중 구간 본문은 533,888→23,168 B, DB 요청은 139,624→140,649 B였다. 전송량이 큰 방향을 각각 확인해야 한다.
- 파일 캐시는 화면 메모리에 최대 8개·합계 10 MiB로 한정한다. 접근 권한과 파일 버전을 재확인하고 304인 경우에만 재사용한다. 1920×1080 합성 사진은 FileDeliveryTest가 형식별 3회 생성한다. 축소본을 본 뒤 원본까지 받으면 두 번의 본문이 필요하다. 첫 미리보기도 DB에서 원본을 읽는다.
