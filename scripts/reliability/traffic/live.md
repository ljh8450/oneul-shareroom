# 일일 100명과 실시간 대화 검증

[#282](https://github.com/ljh8450/oneul-shareroom/issues/282)에서 하루 100명, 1인당 3시간, 친구 방 50개를 가정했다. 메시지 지연은 전송 HTTP를 시작한 시점부터 상대 클라이언트에 도착하기까지 측정한다. 기존 화면의 타이머 대기는 제외하고 양쪽 HTTP 응답이 끝날 때까지 기다린 후 즉시 조회한다. 새 경로는 서버 커밋 후 수신 클라이언트의 WebSocket 콜백에서 기록한다. 키보드 입력, 화면 표시, 모바일 네트워크와 무료 서버 기동 시간은 포함하지 않는다.

## 재현

기존 [시험 도구](README.md)와 같은 사전 준비가 필요하다. 후보 루트에서 두 빌드에 같은 시험 소스를 주입한다. 기본 대상은 로컬 PostgreSQL 17.12 Testcontainers, 마이그레이션 V48, 발신 차단, 모의 OIDC와 4개 DB 연결이다. 일반 CI에서 이 부하는 실행하지 않는다.

```sh
git worktree add --detach ../live-base ad9a336b2c9cc31f76d118a3d84ec846cdc21887
lab="$PWD/scripts/reliability/traffic"
(cd ../live-base/frontend && npm ci && npm run build)
(cd frontend && npm ci && npm run build)
(cd ../live-base/backend && SR_VARIANT=before ./gradlew --console=plain --max-workers=2 -I "$lab/traffic.gradle" test --tests '*LiveTrafficTest') > before.log
(cd backend && SR_VARIANT=after ./gradlew --console=plain --max-workers=2 -I "$lab/traffic.gradle" test --tests '*LiveTrafficTest') > after.log
python3 -I -B "$lab/live.py" before.log after.log ../live-base/frontend/dist/assets frontend/dist/assets > traffic.json
python3 -I -B "$lab/live.py" traffic.json
node --test scripts/write-binding.test.mjs scripts/chat-history.test.mjs
```

로그는 외부에 올리지 않는다. 결과 JSON에는 허용한 정수 계수와 빌드 해시만 남긴다. 실패한 빌드, 단계 누락이나 중복, 건수 불일치는 중단한다. 시드 20261221에서 시작해 모의 로그인한 100명에게 각 12개 일정과 두 명당 대화 35건을 준비하고 10명으로 예열한다. 가상 스레드와 로컬 웹 서버가 같은 JVM에서 실행되며 CPU 수 설정은 2, 테스트 힙 상한은 512 MiB다. 실제 제공자 CPU·메모리와 지연을 재현하지 않는다.

## 경계와 판정

- 10·30·50·100명이 독립 쿠키로 같은 시점에 진입한다. 목록, 발표 상태, 배지, 최근 30건, 빈 차분, 채팅 집중을 각 3회 수행한다. 같은 구간의 바이트와 p95·p99 각각의 중앙값을 표시한다. 합산 백분위와 개별 실행 최댓값은 다르다.
- 한 구간에서 방마다 8건을 번갈아 전송한다. 본문과 소유자, 순서 및 HTTP 상태를 검사한다. 기존 방식은 1회 저장마다 토큰·계정 확인, 양쪽 차분 조회, 읽음 쓰기와 배지 조회를 포함한다. 변경본은 같은 계정의 메모리 토큰, 양쪽 프레임, 2건마다 1회인 읽음 요청과 배지 헤더를 사용한다. 실제 클라이언트의 6초 대기와 최대 12초 병합을 5초마다 도착하는 상대 메시지에 대해 2회로 근사한다. 미열람, 다시 보임, 종료, 재시도에 따라 달라진다.
- 동시 집중은 장벽으로 모든 방의 전송을 맞춘다. 별도 20초 시험은 방별 시작을 50ms씩 늦추고 2.5초마다 전송한다. 추가 자동 조회 시험은 1초 분산을 10ms 간격 표본으로 나눈다. 실제 난수 타이머의 최악값은 보장하지 않는다. 채팅 수신 p95 1초, p99 2초, API p95 300ms, 저장 p95 500ms, 오류 0.1% 미만을 서로 구분한다.
- 31일 모형은 매일 100명 전원이 JS·CSS 전체를 gzip으로 한 번씩 받고 접속한다고 가정한다. 혼합은 오늘 120분, 친구 60분 중 채팅 30분, 집중 구간 3회다. 채팅 집중은 친구 방 180분과 집중 구간 36회다. 이전 3시간 유휴 채팅의 453회 중 전체 대조 150회를 적용했다. 새 화면은 5분마다 대조, 15분마다 전체, 시간마다 재연결 1회, 15분마다 쓰기 토큰 갱신, 20분마다 세션 캐시 재획득을 가정한다. 자동 조회는 가장 빠른 타이머를 쓴다.
- Render는 HTTP 본문·응답 필드, 프레임, 웹→DB와 정적 자원, Supabase는 DB→웹을 더한다. 소켓 헤더·심장박동, 캐시 재조회는 추정치다. #280의 고정 참조량 0.939 GB와 1.978 GB를 유지한다. 이 중 DB는 변경 없는 동기화와 PC 백업을 포함한다. TLS, 운영 프록시, 푸시 발송과 추가 읽기, 회의, AI, 파일, 신규 데이터의 실제 백업·복원, 다른 서비스 사용량은 따로 봐야 한다. 제공자별 4.5 GB는 내부 목표다. [Render](https://render.com/docs/outbound-bandwidth)와 [Supabase](https://supabase.com/docs/guides/platform/billing-on-supabase)의 각 5 GB에 대조한다.
- 별도로 메시지와 중복 방지 원장 14,400쌍을 삽입한다. 40 B 본문, 3개 테이블과 인덱스의 전후 차이다. 일별 단순 곱은 페이지 분할이나 정리, 추가 데이터에 따라 달라진다. DB의 500 MB는 월마다 초기화되지 않는다. 4,097건 전체 복사 하한은 UUID와 해시만 센다. 매일 전체 백업을 받는 조건의 최소 필드 합은 COPY 원문 가정이며 실제 압축이나 과금 측정과 구분한다. 복구 시험 전에 [#268](https://github.com/ljh8450/oneul-shareroom/issues/268)을 확인한다.

[채팅과 재접속](chat.md) · [회의와 화면별 검증](meetings.md) · [AI와 파일](assets.md)
