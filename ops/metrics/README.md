# 비공개 운영 지표

`metrics` 프로필을 켜면 Spring Actuator가 Prometheus 텍스트를 제공한다. 수집에는 서비스 전용 Bearer 토큰이 필요하다. 일반 앱의 세션과 공개 헬스 주소는 기존 경로를 사용한다. Grafana의 관리자도 독립 자격 증명으로 로그인한다.

| 지표 | 단위와 집계 | 출처 및 해석 |
| --- | --- | --- |
| HTTP 5xx | 경로 그룹별 최근 5분의 요청 수 | Spring MVC의 `http.server.requests` 누적 카운터에서 HTTP 500~599를 집계한다. 새 시계열에는 차이를 계산할 샘플 두 개가 필요하다. 수집 요청은 그래프에서 제외한다. |
| HTTP p95 | 경로 그룹별 최근 5분의 응답시간, 초 | Micrometer 히스토그램 버킷에 `histogram_quantile`을 적용한다. 요청 수가 적은 구간은 표본과 함께 해석한다. |
| DB 풀 대기 | 요청 스레드 수, 수집 시점 | HikariCP의 연결 취득 대기 게이지다. |
| 푸시 적체·최장 지연 | 작업 수와 초, 30초 간격 DB 스냅샷 | 회차 알림의 처리 가능 예약·만료된 리스, 기기별 개인 알림의 재시도 가능 건, 공지 게시 대기, 기기 발송 대기를 각각 집계한다. 각 큐의 최장 지연은 원래 예약 또는 대기 시각을 기준으로 한다. DB 집계에 실패하면 해당 스냅샷을 결측으로 제공한다. |
| AI 완료 결과 | 결과별 최근 5분의 작업 수 | 워커가 완료 상태로 반영한 작업을 프로세스 누적 카운터에 기록한다. 정상, 한도 도달, 공급자 미설정, 실패를 구분한다. 공급자 전송 전 권한 회수, 취소, 집계 기간의 상태를 커버하는 감사 로그 용도로는 별도 기록을 사용한다. |

HTTP 라벨은 고정된 경로 그룹·메서드·상태 코드로 제한한다. 그 밖의 지표는 풀, 작업 큐, 고정 결과 코드만 사용한다. 사용자의 주소, 요청 원문, 인증 헤더와 개인·팀 ID는 라벨에 포함되지 않는다.

## 격리 환경에서 실행

1. 저장소의 `backend`에서 Gradle Wrapper로 `bootJar`를 만든다. Windows에서는 `gradlew.bat bootJar`를 사용한다.
2. 소스 밖의 로컬 파일 두 개에 각각 생성한 임의 수집 토큰과 Grafana 비밀번호를 한 줄로 저장한다. 파일 경로를 `SHAREROOM_METRICS_TOKEN_FILE`, `SHAREROOM_GRAFANA_PASSWORD_FILE`에 지정한다.
3. 저장소 루트에서 `docker compose -f ops/metrics/compose.yaml up -d`를 실행한다. `http://127.0.0.1:13000`에서 Grafana에 로그인하고 **오늘, 공유함 운영 지표** 대시보드를 연다.
4. 부하 전후를 비교하려면 이전 테스트의 5분 집계가 남아 있지 않은 새 Compose 프로젝트에서 `node ops/metrics/verify.mjs`를 실행한다. Compose에 `-p`를 지정했다면 스크립트 첫 번째 인자에도 같은 프로젝트 이름을 넘긴다. 스크립트는 해당 프로젝트의 PostgreSQL을 잠시 일시 정지했다가 재개한다.
5. 종료할 때는 같은 Compose 파일에 `down`을 사용한다. 지표 및 Grafana 볼륨은 기본으로 보존된다.

Prometheus와 PostgreSQL은 Compose 내부망에 있고 호스트 포트를 게시하지 않는다. Grafana와 시험 앱의 포트는 Windows 호스트의 루프백에만 공개한다. Prometheus는 15초마다 수집하고 TSDB 데이터를 로컬 볼륨에 7일간 보존한다. 파일럿 트래픽은 수집하지 않는다.

## 파일럿 운영

Render Free에서는 비공개 인바운드가 지원되지 않고 인바운드 요청이 15분 없으면 앱이 절전한다. 15초 간격 상시 수집은 이 절전 동작에 영향을 주므로 Free 파일럿에는 수집기를 새로 붙이지 않는다. 격리 환경은 기존 로컬 Docker를 사용해 추가 클라우드 청구가 없다. 상시 수집이 필요한 운영 환경에서는 앱과 같은 리전의 비공개 수집기와 영속 디스크 비용을 배포 때 함께 확정한다. [Render Free 동작](https://render.com/docs/free) · [Grafana 프로비저닝](https://grafana.com/docs/grafana/latest/administration/provisioning/)
