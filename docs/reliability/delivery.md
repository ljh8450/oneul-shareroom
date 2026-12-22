# 예약·발송·장애 기록 검증

2026-12-22 KST에 Java 25, Testcontainers PostgreSQL 17.12, 합성 공급자로 실행했다. 실제 푸시 발송과 운영 DB 접근은 0건이다. 대상은 계획 14·15·16·23과 21의 발송 경계다.

## 실행기 비교

공용 스케줄러 한 스레드에서 발송을 직접 실행하던 방식과 `PushDispatcher`가 같은 배치를 별도 스레드로 실행하는 방식을 비교했다. 한 배치에서 120ms 접수, 2ms 접수, 2ms 거절을 순환하며 총 20회 처리한다. 방식별 예열 1회 후 5회, Hikari 연결 4개에서 PostgreSQL 한 행 갱신 100회와 합성 응답 100회를 각각 관찰했다. 표의 단위는 ms다.

| 실행 | 다음 예약 확인 대기 중앙값 | 배치 시작부터 응답까지 p95 | 풀 획득 p95 | 갱신 전체 p95 |
| --- | ---: | ---: | ---: | ---: |
| 공용 스레드 | 882.272 | 881.373 | 0.097300 | 1.587 |
| 발송 분리 | 0.082 | 888.651 | 0.030400 | 1.460 |

첫 발송 시작 뒤 같은 스케줄러에 제출한 콜백의 대기가 줄었다. 발송 응답 p95는 7.278ms 늘었다.

## E25 예약 작업 중첩

[ScheduledOverlapDrillTest](../../backend/src/test/java/com/oneul/shareroom/push/application/ScheduledOverlapDrillTest.java)는 Spring이 등록한 개인 알림 5초, 루틴 30초, API 통계 10초, AI 1.5초 간격을 검사한다. 한 스레드의 `ThreadPoolTaskScheduler`에서 개인 알림 20건을 처리하고 첫 모의 전송이 시작되면 루틴·통계·AI 콜백을 동시에 실행 대기시킨다. 아래는 이때부터 각 콜백이 시작될 때까지의 지연과 팀 이름 저장 100건의 p95다. 단위는 ms다.

| 실행 | 반복 | 루틴 | 통계 | AI | 저장 p95 |
| --- | ---: | ---: | ---: | ---: | ---: |
| 공용 스레드 | 1 | 2898.520 | 2985.480 | 2989.130 | 13.607 |
| 발송 분리 | 1 | 0.158 | 15.845 | 17.389 | 11.638 |
| 공용 스레드 | 2 | 2862.815 | 2885.053 | 2887.586 | 19.084 |
| 발송 분리 | 2 | 0.309 | 25.033 | 27.318 | 10.951 |
| 공용 스레드 | 3 | 2738.233 | 2753.501 | 2755.256 | 11.527 |
| 발송 분리 | 3 | 0.210 | 18.458 | 20.347 | 12.055 |

세 번 모두 발송 분리 시 각 콜백은 28ms 이내에 시작됐다. 실제 루틴 날짜 행이 생성되고 API 누계가 1 증가했으며 모의 생성기를 거친 AI 작업이 `REVIEW`로 전환됐다. 푸시는 건별 120ms 지연을 주고 17건 접수, 일시 거절·결과 미확인·만료 각 1건을 모의했다. 업무 시각을 61초 전진시켜 거절 1건만 다시 처리했다. 매회 처리 가능 대기는 20→1→0건, 최종 접수 18건·미확인 1건·만료 1건이다.

팀 저장은 Spring 서비스 호출부터 커밋까지 측정했고 외부 푸시·AI 전송은 모의했다. 위 비교는 등록된 작업을 같은 시점에 맞춰 재생한 결과다. 실행 간격은 별도 재검증에서 실제 시간으로 측정했다. 각 작업의 두 번째 호출이 겹치도록 최초 시작을 맞추고 설정된 고정 지연을 적용했다.

| 첫 시작부터 두 번째 시작까지 | 설정 지연 | 공용 스레드 | 발송 분리 |
| --- | ---: | ---: | ---: |
| 루틴 | 30,000 | 31,296.630 | 30,008.532 |
| API 통계 | 10,000 | 11,294.966 | 10,000.844 |
| AI | 1,500 | 2,796.481 | 1,501.875 |

두 방식 모두 개인 알림 20건을 접수했다. 공용 스레드에서는 세 작업이 모두 마지막 모의 응답 후에 시작했고, 분리한 경우 세 작업이 모두 발송 중에 시작했다. 위 간격은 방식별 1회 관찰값이다. 장기 운영 중 최대 지연이나 처리량을 보장하지 않는다.

## E18 부분 장애와 앱 교체

[FailureCollectorDrillTest](../../backend/src/test/java/com/oneul/shareroom/auth/FailureCollectorDrillTest.java)는 루프백 OIDC와 실제 HTTP 서버를 사용한다. 첫 시도에서 같은 팀에 열린 회차를 더 만들려다 409를 받았다. 이후 각 회차를 생성하고 공개 API로 취소했다. 아래 수치는 생성 요청부터 201 응답 해석까지다. 취소 시간은 제외했다.

헬스 200 UP을 유지한 채 특정 합성 제목만 DB 제약으로 거절해 500 응답 8개를 만들었다. 장애 참조 테이블 쓰기도 제한해 대기 파일을 보존했다. 테스트 전용 Logback 어댑터는 최대 4개를 보관하며 로컬 HTTP 수집기로 분류 로그만 전달한다. 첫 응답을 120ms 늦추고 수집기 503을 유지한 뒤 복구했다. 첫 실행에서 로그 8건 중 수신 확인 6건, 의도한 버퍼 초과 2건, 첫 확인 135ms, 최장 확인 15,991ms였다. 누락된 두 로그는 성공으로 집계하지 않았다.

| HTTP 회차 생성 | 1회 p95 | 2회 p95 | 3회 p95 |
| --- | ---: | ---: | ---: |
| 정상 | 28.885 | 27.506 | 26.105 |
| 수집기 503 | 27.299 | 29.584 | 29.455 |
| 앱 교체 후 | 32.209 | 28.277 | 27.486 |

모든 구간에서 단일 클라이언트로 100회씩 세 번 측정해 제안 기준 1,000ms를 통과했다. 첫 앱을 종료하고 참조 테이블의 제약을 제거한 뒤 별도 Spring 앱을 같은 DB·스풀 경로로 시작했다. 기존 쿠키로 로그인 상태를 재사용했고 교체 후 첫 생성은 47ms에 201을 반환했다. 대기 파일 8개가 모두 같은 사건 1개로 복구됐다. 커밋 후 파일 삭제 전 중단을 모의해 파일 1개를 다시 넣어도 중복 기록은 없었다. 예열·교체 직후를 포함한 정상 생성은 911건이다.

수신기 자체에서도 수신한 로그가 정확히 6개인지 검사하도록 강화하고 재실행했다. 발행 8건·확인 6건·버퍼 초과 2건·복구 8건·사건 1개로 일치했다. 첫 확인은 136ms, 최장 확인은 11,331ms, 교체 후 첫 생성은 29ms였다. 세 반복 중 저장 p95 최댓값은 정상 27.357ms, 503 중 24.308ms, 교체 후 25.531ms였다.

실제 PostgreSQL 컨테이너 중단·재개는 별도의 `IncidentRelayIntegrationTest`에서 검사한다. 여기서 관찰한 503·버퍼 초과·재시도·수신 지연은 테스트 어댑터에 한정된다. 운영 환경에는 해당 로컬 수집기를 설치하지 않았다.

## 발송 규칙과 판정

- 모임·공지 발송은 1초, 상호작용은 2초, 개인은 5초마다 확인한다. 프로세스당 큐별 실행 1개, 총 4개이며 이미 실행 중이면 추가 작업을 쌓지 않는다. 종료 시 새 확인을 중단하고 8초 후 남은 실행에 인터럽트를 보낸다. 외부 요청 제한은 5초다.
- 모임은 기존 30초 임대와 토큰으로 이전 작업자의 결과를 막는다. 임대 만료와 일시 오류 재시도는 공급자 중복 접수 가능성이 남는다. 개인·공지의 결과 미확인은 재발송하지 않는다. 모든 큐에서 공급자 접수와 기기 표시를 분리한다.
- 상호작용은 후보를 최대 12건 조회하고 전송 직전 현재 이벤트·미열람·기기 등록 버전·권한·시도 수를 재확인해 한 기기씩 승인한다. 승인 전 중단은 다음 확인에서 재개한다. 승인 후 응답 유실이나 중단은 V48의 `pending=false`와 `ready_at='infinity'`로 남기며 자동 재전송하지 않는다. 공급자 도달 전 중단됐다면 기기 알림이 누락될 수 있다. 사용자는 앱 받은함에서 미열람을 확인할 수 있다. 새 이벤트는 이전 상태를 대체한다.
- 상호작용의 일시 거절과 전송 전 연결 실패는 5·10·20초와 공급자 `Retry-After` 중 긴 지연을 적용해 24시간 안에 최대 4회까지 시도한다. 읽음이나 이벤트 교체 후 도착한 응답이 새 대기를 덮지 않는다. 이전 버전에서 시도 4회가 끝나 대기 시각을 지난 행도 미확인 수에 포함한다.
- `ReminderWorkerIntegrationTest`에서 임대 만료 직후 1µs, 개인 정각·만료와 배치 20건, 두 작업자, 재기동, 최신 이벤트와 기기 변경, 부분 접수와 사라진 기기, 마지막 시도 중단, V47→V48 친구 요청 수신자를 확인했다. `ServiceReliabilityTest`의 소규모 환경은 메시지 10건 뒤 0·1·2대 대상과 늦은 읽음 404, 현재 읽음 204를 대조한다. B20~22·B34~35와 E12~15의 서버 경로에 해당한다.

### 전송 전 연결 실패와 응답 유실

[발송기](../../backend/src/main/java/com/oneul/shareroom/push/infrastructure/WebPushSender.java)는 HTTP 클라이언트가 아직 암호화된 본문을 요청하지 않았고 최상위 예외가 `HttpConnectTimeoutException`, `ConnectException`, `UnknownHostException`인 경우에만 `CONNECTION_FAILED`를 반환한다. 본문 구독이 한 번이라도 시작됐으면 같은 예외도 `NETWORK_ERROR`로 남긴다. 일반 I/O 오류와 읽기 시간 초과, 다른 예외에 감싸진 연결 오류도 미확인이다. 예외 메시지로 전송 여부를 추정하지 않는다.

| 모의 조건 | 전송 전 연결 실패 | 전송 결과 미확인 |
| --- | --- | --- |
| 역할 공지 후 같은 기기의 기본 알림을 켬 | 공지 FAILED, 기본 알림 1회 접수 | 공지 UNKNOWN, 기본 알림 취소·추가 전송 0건 |
| 상호작용 | 한 번 실패 뒤 다음 시도에서 접수, 계속 실패하면 4회 종료 | 최초 1회 뒤 작업자를 다시 만들어도 추가 전송 0건 |
| 개인 알림 | 60초가 되기 1µs 전까지 대기, 60초에 재시도 1회 접수 | UNKNOWN, 추가 전송 0건 |

[단위 시험](../../backend/src/test/java/com/oneul/shareroom/push/infrastructure/WebPushSenderTest.java)과 [PostgreSQL 통합 시험](../../backend/src/test/java/com/oneul/shareroom/push/infrastructure/ReminderWorkerIntegrationTest.java)에서 이 구분을 검증했다. 수정 전 새 시험 6건 중 4건이 실패했다. 역할 공지 연결 시간 초과가 UNKNOWN으로 남고 상호작용이 재시도 대기로 돌아오지 않았다. 수정 후 같은 6건이 통과했다. 상호작용 재시도는 대기 시각이 미래임을 확인한 뒤 DB에서 도래시켰다. 연결 실패와 응답 유실은 전송 어댑터로 모의했다. 실제 공급자·기기·프록시의 예외 형태는 검증하지 않았다.

개인 알림의 연결 실패 시험을 추가하고 발송기 4건·작업자 31건·발송 분리 1건을 함께 실행해 36건 모두 통과했다. 임시 DB 복원 후 발송 시험도 포함했다. 일반 모임 알림은 기존 정책대로 시작 시각까지 네트워크 오류를 재시도한다. 위 표의 역할 공지 미확인에 따른 기본 알림 취소와 구분한다.

## 기한을 지난 미발송 행

24시간 이상 중단된 동안 남은 상호작용은 처리 가능한 대기 건수와 발송 결과 카운터 양쪽에서 빠질 수 있다. `shareroom_push_interaction_expired_pending`은 받은함의 같은 이벤트와 연결된 미열람·발송 대기 행 중 DB 기준 발생 후 24시간 이상이고 시도 수가 4 미만인 기기 행을 센다. 4회 소진과 결과 미확인은 별도 관측한다. 현재 권한이나 기기 활성 여부와 관계없이 남은 행 수를 세며 읽음·새 이벤트·보존 기한 정리에 따라 감소한다. 누적 유실 건수로 해석하지 않는다.

스크레이프와 30초 주기 대기 조회에서 분리해 5분마다 읽으며 쿼리 제한은 2초다. 조회 오류 또는 10분 넘게 갱신이 없으면 `NaN`으로 노출한다. 관찰 과정에서 발송 상태를 갱신하지 않는다. DB 트랜잭션 시각을 기준으로 만료 1µs 전에는 0건, 정각과 1µs 후에는 2건을 확인했다. 72시간 경과 후 시도 횟수가 다른 세 기기 중 기한이 지난 대기 1건만 잡혔으며 추가 전송은 없었다.

[ExpiredInteractionMetricsDrillTest](../../backend/src/test/java/com/oneul/shareroom/push/infrastructure/ExpiredInteractionMetricsDrillTest.java)에서 합성 기기 행 10,000건 중 기한을 지난 대기 100건을 준비했다. 예열 후 20회 집계 p95는 3.954ms였다. 별도 연결에서 테이블을 잠그자 2,012.713ms 뒤 조회가 취소됐고, Prometheus HTTP 응답으로 100→`NaN`→100을 확인했다. 수집 토큰 없는 요청은 차단됐고 인증된 응답에서 합성 계정·기기 주소·수집 토큰이 노출되지 않았다. 실제 운영 분포에 따른 스캔 비용은 별도 관찰 대상이다.

## E12 개인 알림의 기기 재등록

사용자는 개인 알림 상세의 **상태 새로고침**으로 조회 시점의 결과를 확인한다. 조회 실패 시 기존 입력을 남기고 이전 결과임을 알린다. 재등록을 안내할 때 설정에서 직접 알림을 켜면 같은 항목으로 돌아갈 수 있다. 돌아간 뒤에는 서버에서 상태를 다시 읽는다. 같은 계정으로 열린 현재 화면 안에서만 복귀 링크를 보관한다.

| 현재 예약의 상태 | 표시 |
| --- | --- |
| 사용자가 끈 알림 | 알림 꺼짐 |
| 한 기기 이상에서 공급자가 접수함 | 푸시 접수 |
| 접수 없이 예정 시각에서 한 시간 이상 지남 | 만료 |
| 예정 시각부터 한 시간 미만이며 전송 이력이 한 건 이상이고 모두 GONE, 활성 구독 0개 | 기기 재등록 필요 |
| 그 외의 활성 예약 | 예약 |

이전 시각의 접수나 다른 계정의 구독은 제외한다. 접수는 기기 표시와 읽음을 보장하지 않는다. 전송 결과가 섞여 있으면 모든 주소가 만료됐다고 표시하지 않는다. 새 기기의 접수는 다음 발송 시도 후에만 확인할 수 있다. 같은 기기·예약에 대한 재발송 차단과 취소·완료 처리는 그대로 유지한다.

1. [상태 시험](../../backend/src/test/java/com/oneul/shareroom/push/infrastructure/PersonalReminderStatusTest.java)에서 PostgreSQL과 모의 공급자를 사용한다. 예약 경계, 지연된 만료 응답, 동일 주소와 새 주소 등록, 다른 기기 접수, 100건 목록을 검사한다. 지연 응답 시험은 순서를 지정해 재생한다.
2. 저장소 루트에서 프런트엔드를 빌드하고 Chrome과 Playwright를 준비한 뒤 `node scripts/reminder-expiry-smoke.mjs frontend/dist <playwright-core/index.mjs> <빈-결과-폴더>`를 실행한다. [화면 시험](../../scripts/reminder-expiry-smoke.mjs)은 기기 권한·서비스 워커·HTTP를 모의한다. 이전 주소만 남은 상태와 503 후 재시도, 등록 충돌, 저장 중 새로고침, 복귀 경로까지 확인한다.
3. 실기기에서는 만료된 수신 주소로 다시 보내지 않는지, 새 주소에서 받은 푸시를 열었을 때 해당 항목을 확인할 수 있는지 별도로 검수한다. 실제 담당자 수신 시각부터 복구가 확인될 때까지 사건 번호로 연결한다.

## 운영 확인

[#211 격리 리허설](../../ops/metrics/README.md#친구-요청-한-건의-적체부터-해소까지)은 신규 친구 요청을 만든 뒤 실시간으로 300초 임계값과 2분 지속 조건을 기다린다. 같은 사건에서 로컬 담당자 할당 응답, 모의 푸시 접수, 적체 해소, 30초 경보 유지와 릴레이의 해소 통지 수신을 대조한다. 운영 인수 시에는 승인된 담당 채널의 실제 수신과 상세 확인, 복구 확인을 각각 기록하고 같은 사건인지 대조한다. 이슈 할당 성공만으로 사람의 수신을 판정하지 않는다.

1. `metrics` 프로필에서 큐별 `shareroom_push_backlog`와 `shareroom_push_oldest_delay_seconds`를 확인한다. 상호작용이 5번째 큐다. AI 대기와 3분을 넘긴 임대는 `shareroom_ai_backlog`, `shareroom_ai_oldest_delay_seconds`로 구분한다. 상호작용과 AI의 기준은 DB 시각이다. 모임·개인·공지의 기준은 앱 시각이다. DB 실패 또는 갱신 두 주기 초과 시 값은 `NaN`이다.
2. `shareroom_push_worker_last_success_seconds`는 마지막 정상 확인 시각이며 빈 큐 확인도 포함한다. `shareroom_push_worker_skips_total`과 `shareroom_push_worker_failures_total` 증분, `shareroom_push_results_total`의 큐별 결과를 대조한다. `shareroom_push_interaction_unconfirmed`에는 전송 중인 요청도 포함된다. `shareroom_push_interaction_no_device`는 24시간 이내 미열람 중 현재 가용 기기가 없는 수다. [경보 규칙과 복구 리허설](../../ops/metrics/README.md)에서 담당자 통지 시각과 실제 복구를 따로 기록한다.
3. 저장 실패는 로그에 임의 요청 번호·배포 버전·경로 유형·오류 분류를 먼저 남긴다. 회차 실패의 로컬 스풀을 통해 DB로 옮긴다. `shareroom_incident_spool_failures_total`과 `shareroom_incident_relay_retries_total`, `shareroom_incident_relay_delay_seconds`를 확인한다. 마지막 값은 DB 기록까지의 지연이다. DB 중단과 같은 요청 재처리, 스풀 쓰기 실패, 로그의 합성 비밀 제외를 검증했다.
4. 인스턴스 교체 때 기존 스풀 볼륨을 재연결해야 소유자별 복구가 가능하다. 스풀에는 소유자 ID가 있어 서비스 계정으로 읽기·쓰기를 제한한다. 진단 로그는 당직 담당자에게 최소 접근 권한으로 7일 보관하는 안을 제안한다. 권한 변경·열람 감사 기록은 별도 저장소와 관리자 권한을 쓴다. 운영 수집기의 수신 확인·유실·보존 정책, 실제 호스트 교체와 영속 볼륨 연결, 실기기 표시·재등록과 실제 통지는 미실행이다.

## 재현

Docker가 실행되고 PostgreSQL 및 Prometheus 이미지가 준비된 환경에서 실행한다. 첫 회 발송·장애 관련 6개 클래스 38건은 실패·건너뜀 없이 통과했다. 스풀 쓰기 실패 시험 추가 후 변경한 두 클래스 3건도 재실행해 통과했다. 경보 규칙은 299초·300초, 2분 지속, 누락·앱 중단과 복구를 검사했다.

```sh
cd backend
SHAREROOM_RECOVERY_DRILL=1 ./gradlew --offline test \
  --tests '*WebPushSenderTest' --tests '*ReminderWorkerIntegrationTest' --tests '*PushDispatcherTest'
SHAREROOM_PUSH_COMPARISON=1 SHAREROOM_RECOVERY_DRILL=1 ./gradlew --offline test \
  --tests '*PushDispatcherTest' --tests '*PushSchedulerComparisonTest' \
  --tests '*ApiStorageDiagnosticsTest' --tests '*MeetingFailureQueueTest' \
  --tests '*ReminderWorkerIntegrationTest' --tests '*IncidentRelayIntegrationTest'
SHAREROOM_SCHEDULER_DRILL=1 ./gradlew --offline test --tests '*ScheduledOverlapDrillTest'
SHAREROOM_COLLECTOR_DRILL=1 ./gradlew --offline test --tests '*FailureCollectorDrillTest'
SHAREROOM_METRICS_DRILL=1 ./gradlew --offline test --tests '*ExpiredInteractionMetricsDrillTest'
cd ../ops/metrics
docker run --rm --pull=never --network=none --entrypoint /bin/promtool \
  -v "$PWD:/fixtures:ro" -w /fixtures prom/prometheus:v3.13.7 test rules push.rules.test.yml
```

각 실행 직후 JUnit XML 표준 출력에서 `DISPATCH`·`SCHEDULER`·`PERIODIC`·`SAVE`·`COLLECTOR`·`REPLACEMENT`·`EXPIRED` 접두사의 결과를 추출한다. 다음 실행 전 필요한 요약만 저장한다.

## 릴레이 최초 선점과 시각 정밀도 · #235

새 환경의 첫 처리에서 `incident_relay_gate.not_before`를 현재 시각으로 초기화한다. Java의 나노초를 그대로 쓰면 PostgreSQL에서 다음 마이크로초로 반올림돼 방금 생성한 제한보다 현재 시각이 이르다고 판단할 수 있다. 릴레이의 평시 확인 간격은 2초다. 최초 삽입 시각만 마이크로초로 내린다. 다른 작업자가 먼저 생성한 행, 공급자 대기 기한, 기존 잠금과 재시도 정책은 유지한다.

`IncidentRelayIntegrationTest`는 원래 시각의 저장·재조회 결과가 1ns 미래가 되는 조건을 PostgreSQL에서 먼저 대조한다. 첫 선점 성공과 이중 선점 차단, 기존 제한 1ns 전의 거절과 정각 재개를 확인한다. 리허설은 수신기 기동·최초 선점·모의 수신·이슈 연결·경보 지속을 각각 다른 단계명으로 보고한다. 과거의 `assignment` 한 줄만으로 당시 실패 원인을 확정할 수 없다.
