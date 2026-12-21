# 비공개 운영 지표

`metrics` 프로필을 켜면 Spring Actuator가 Prometheus 텍스트를 제공한다. 수집에는 서비스 전용 Bearer 토큰이 필요하다. 일반 앱의 세션과 공개 헬스 주소는 기존 경로를 사용한다. Grafana의 관리자도 독립 자격 증명으로 로그인한다.

| 지표 | 단위와 집계 | 출처 및 해석 |
| --- | --- | --- |
| HTTP 5xx | 경로 그룹별 최근 5분의 요청 수 | Spring MVC의 `http.server.requests` 누적 카운터에서 HTTP 500~599를 집계한다. 새 시계열에는 차이를 계산할 샘플 두 개가 필요하다. 수집 요청은 그래프에서 제외한다. |
| HTTP p95 | 경로 그룹별 최근 5분의 응답시간, 초 | Micrometer 히스토그램 버킷에 `histogram_quantile`을 적용한다. 요청 수가 적은 구간은 표본과 함께 해석한다. |
| DB 풀 대기 | 요청 스레드 수, 수집 시점 | HikariCP의 연결 취득 대기 게이지다. |
| 푸시 적체·최장 지연 | 작업 수와 초, 30초 간격 DB 스냅샷 | 회차 예약·만료된 리스, 개인 알림 재시도, 공지 게시, 공지 발송, 상호작용 발송의 다섯 큐다. 최장 지연은 최초 예약 또는 이벤트 시각 기준이다. DB 집계 실패나 마지막 집계 후 60초 초과는 결측이다. |
| 상호작용 발송 | 기기별 건수 또는 대화별 건수 | 미확인에는 공급자 응답 대기와 최종 선점 후 중단이 포함된다. 기기 없음은 최근 하루의 미열람 중 활성 구독이 없는 수신자의 알림 건수다. [발송 처리와 대응 절차](../../docs/reliability/delivery.md)에서 세부 기준을 확인한다. |
| 발송 기한을 지난 상호작용 | 기기별 잔여 행 수, 5분 간격 | `shareroom_push_interaction_expired_pending`은 장기 중단 등으로 24시간을 넘긴 미열람 대기 행 중 시도가 4회 미만인 수다. 재전송 대기와 결과 미확인에서 분리한다. 쿼리 제한은 2초며 오류 또는 10분 넘게 갱신이 없으면 결측이다. |
| 실행기 상태 | 큐별 최근 성공 시각과 누계 | 발송 실행기를 켜면 마지막 정상 순회 시각, 중복 실행을 생략한 횟수, 예외 횟수, 기기별 처리 결과를 기록한다. |
| AI 대기 | 작업 수와 초 | 미처리 또는 3분 선점 만료 후 회수 가능한 작업 수와 가장 오래된 작업의 생성 후 경과 시간이다. |
| 쓰기 한도 | 기능·판정별 누계 | `shareroom_write_admissions_total`의 `feature`와 `result`로 허용·관찰 시 초과·실제 제한을 구분한다. 한 요청에 적용되는 검사 항목이 여러 개일 수 있다. |
| 회차 장애 기록 | 로컬 기록 실패·재시도 수와 DB 반영 지연 | `shareroom_incident_spool_failures_total`, `shareroom_incident_relay_retries_total`, `shareroom_incident_relay_delay_seconds`는 앱 내부 전달 구간을 계측한다. 외부 수집 여부는 별도 대조한다. |
| AI 완료 결과 | 결과별 최근 5분의 작업 수 | 워커가 완료 상태로 반영한 작업을 프로세스 누적 카운터에 기록한다. 정상, 한도 도달, 공급자 미설정, 실패를 구분한다. 공통 Spring AOP가 작업 완료 트랜잭션의 커밋 이후에만 카운터를 기록한다. 공급자 전송 전 권한 회수와 작업 취소는 감사 기록에서 확인한다. |

HTTP 라벨은 고정된 경로 그룹·메서드·상태 코드로 제한한다. 그 밖의 지표는 풀, 작업 큐, 기능, 고정 결과 코드만 사용한다. 사용자의 주소, 요청 원문, 인증 헤더와 개인·팀 ID는 라벨에 포함되지 않는다.

## 격리 환경에서 실행

1. 저장소의 `backend`에서 Gradle Wrapper로 `bootJar`를 만든다. Windows에서는 `gradlew.bat bootJar`를 사용한다.
2. 소스 밖의 로컬 파일 두 개에 각각 생성한 임의 수집 토큰과 Grafana 비밀번호를 한 줄로 저장한다. 파일 경로를 `SHAREROOM_METRICS_TOKEN_FILE`, `SHAREROOM_GRAFANA_PASSWORD_FILE`에 지정한다.
3. 저장소 루트에서 `docker compose -f ops/metrics/compose.yaml up -d`를 실행한다. `http://127.0.0.1:13000`에서 Grafana에 로그인하고 **오늘, 공유함 운영 지표** 대시보드를 연다.
4. 부하 전후를 비교하려면 이전 테스트의 5분 집계가 남아 있지 않은 새 Compose 프로젝트에서 `node ops/metrics/verify.mjs`를 실행한다. Compose에 `-p`를 지정했다면 스크립트 첫 번째 인자에도 같은 프로젝트 이름을 넘긴다. 스크립트는 해당 프로젝트의 PostgreSQL을 잠시 일시 정지했다가 재개한다.
5. 종료할 때는 같은 Compose 파일에 `down`을 사용한다. 지표 및 Grafana 볼륨은 기본으로 보존된다.

Prometheus와 PostgreSQL은 Compose 내부망에 있고 호스트 포트를 게시하지 않는다. Grafana와 시험 앱의 포트는 Windows 호스트의 루프백에만 공개한다. Prometheus는 15초마다 수집하고 TSDB 데이터를 로컬 볼륨에 7일간 보존한다. 파일럿 트래픽은 수집하지 않는다.

## 운영 화면에서 보는 순서

1. **수집 상태**에서 타깃이 응답하는지 확인한다. 수집 중단은 나머지 패널의 결측 원인이 된다.
2. 경로별 5xx와 p95를 함께 보고 DB 연결 대기와 비교한다. 5xx 없이 p95만 증가할 때는 처리 지연이나 DB 의존성을 먼저 확인한다.
3. 푸시 건수와 최장 지연을 함께 확인해 대량 유입과 처리 정체를 구분한다. AI는 한도 도달과 공급자 오류를 구별한다.
4. 서비스 앱의 운영 화면에서 문의, 발송 이력, AI 사용량을 권한별로 열어 조치한다. Prometheus Bearer 토큰은 수집기에 두고 React 화면에는 연결하지 않는다.

## 발송 적체 경보와 복구 리허설

리허설은 전용 Docker 프로젝트에서 다음 순서로 실행한다. Alertmanager와 장애 릴레이는 내부망에 배치한다. 앱 서버를 중단해도 릴레이·Prometheus·Alertmanager·PostgreSQL은 계속 실행된다.

1. 위의 토큰과 비밀번호 파일에 더해 32자 이상 임의 문자열을 담은 별도 파일을 준비한다. `SHAREROOM_INCIDENT_ALERT_TOKEN_FILE`에 파일 경로를 지정한다.
2. 검증용 JAR를 만든 뒤 `docker compose -p shareroom-alerts-drill -f ops/metrics/compose.yaml -f ops/metrics/compose.alerts.yaml up -d`를 실행한다.
3. `node ops/metrics/verify-alerts.mjs shareroom-alerts-drill timeline.json`을 실행한다. 합성 발송을 만들고 앱을 중단한 뒤 재시작한다. Grafana의 인증된 데이터 소스에서 규칙을 확인하고, 두 장애의 탐지·복구 시각과 이력을 JSON에 남긴다. 이미 장애 기록이 있는 프로젝트는 새 이름으로 시작한다.
4. 같은 두 Compose 파일과 프로젝트 이름으로 `stop`을 실행한다. 리허설 기록은 볼륨에 남는다.

| 신호 | 최초 임계값 | 복구 판단 |
| --- | --- | --- |
| 발송 적체 | 대기 중인 발송의 최장 지연이 300초 이상이고 앱 수집이 정상인 상태가 2분 지속 | 30초 유지 구간 뒤 Alertmanager가 resolved를 전달한다. 릴레이는 모든 앱이 수집되고 각 앱의 다섯 큐가 유효하며 최장 지연이 300초 미만일 때에만 복구한다. |
| 앱 중단 | 격리·일반 환경은 60초 간격으로 연속 3회 실패. 파일럿 기본값은 콜드 스타트 여유를 위해 연속 5회 실패 | `/actuator/health`의 `200 UP`을 연속 2회 확인한다. |

리허설의 담당자 통지는 합성 GitHub 수신기에 보내 검증한다. 실제 환경에서 지정 담당자가 받은 시각과 장애 상세를 연 시각은 파일럿 운영 인수 때 별도로 기록한다. [Alertmanager 웹훅 설정](https://prometheus.io/docs/alerting/latest/configuration/#webhook_config) · [GitHub 장애 이슈 연동](../../docs/incident-relay.md)

## 파일럿 운영

Render Free에서는 비공개 인바운드가 지원되지 않고 인바운드 요청이 15분 없으면 앱이 절전한다. 15초 간격 상시 수집은 이 절전 동작에 영향을 주므로 Free 파일럿에는 수집기를 새로 붙이지 않는다. 격리 환경은 기존 로컬 Docker를 사용해 추가 클라우드 청구가 없다. 상시 수집이 필요한 운영 환경에서는 앱과 같은 리전의 비공개 수집기와 영속 디스크 비용을 배포 때 함께 확정한다. [Render Free 동작](https://render.com/docs/free) · [Grafana 프로비저닝](https://grafana.com/docs/grafana/latest/administration/provisioning/)
