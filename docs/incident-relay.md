# GitHub 장애 이슈 연동

문의함의 **GitHub 이슈 만들기**에서 장애 유형, 구성 요소와 영향 범위를 검토한 뒤 등록을 요청한다. 팀별 문의 운영 권한으로 자기 범위의 연결 상태를 읽는다. 서비스 장애 목록, 재시도, 재대조와 복구 확인은 `incident_operators`에 등록한 계정이 맡는다. 운영 권한 회수는 해당 행에 `revoked_at`을 기록한다.

## 별도 실행 프로세스

Spring 앱의 Flyway 마이그레이션 적용을 확인한다. 같은 실행 JAR를 앱과 별도 프로세스에서 아래처럼 시작한다. 감시 호스트에서는 공개 헬스 URL을 읽고, 운영 기록을 저장하는 PostgreSQL에는 최소 운영 권한과 별도 접속 설정으로 연결한다.

```powershell
java '-Dloader.main=com.oneul.shareroom.incident.IncidentRelay' -cp '.\backend\build\libs\oneul-shareroom-backend-0.1.0-SNAPSHOT.jar' org.springframework.boot.loader.launch.PropertiesLauncher
```

| 환경 변수 | 설정 |
| --- | --- |
| `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME`, `SPRING_DATASOURCE_PASSWORD` | 운영 기록이 있는 PostgreSQL 접속 설정 |
| `SHAREROOM_INCIDENT_ENVIRONMENT` | `LOCAL`, `PILOT`, `PRODUCTION` 중 하나. 같은 환경의 앱과 감시에 같은 값을 사용한다. 기본값은 `LOCAL`이다. |
| `SHAREROOM_INCIDENT_HEALTH_URL`, `SHAREROOM_INCIDENT_MONITOR_STATE` | 감시 대상 HTTPS 헬스 주소와 지속 저장소의 상태 파일 경로. 로컬 감시에서는 HTTP도 사용할 수 있다. |
| `SHAREROOM_INCIDENT_HEALTH_INTERVAL_SECONDS`, `SHAREROOM_INCIDENT_FAILURE_SAMPLES`, `SHAREROOM_INCIDENT_RECOVERY_SAMPLES` | 초 단위 간격, 연속 실패 수와 연속 회복 수. 간격은 60초, 회복은 연속 2회다. 실패 기준은 연속 3회이며 `PILOT`은 기본 5회다. |
| `SHAREROOM_INCIDENT_GITHUB_REPOSITORY` | GitHub App을 설치한 지정 `owner/repository` |
| `SHAREROOM_INCIDENT_GITHUB_APP_ID`, `SHAREROOM_INCIDENT_GITHUB_INSTALLATION_ID`, `SHAREROOM_INCIDENT_GITHUB_KEY_FILE` | App ID, 설치 ID와 해당 프로세스에서만 읽을 수 있는 PEM 파일 경로 |

| `SHAREROOM_INCIDENT_GITHUB_ASSIGNEE` | 기존 이슈 릴레이가 최초 등록 시 지정할 담당자 GitHub 로그인. 지정 저장소의 할당 가능 계정을 사용한다. 응답에서 할당이 확인되지 않으면 링크와 함께 `GITHUB_ASSIGNEE_NOT_APPLIED`를 표시한다. |
| `SHAREROOM_INCIDENT_ALERT_TOKEN_FILE`, `SHAREROOM_INCIDENT_PROMETHEUS_URL` | Alertmanager 수신 설정. 공유 Bearer 토큰 파일과 내부 Prometheus의 origin을 지정한다. 릴레이는 유효한 최신 수집에서 적체 해소를 확인한다. |
| `SHAREROOM_INCIDENT_ALERT_BIND`, `SHAREROOM_INCIDENT_ALERT_PORT` | 기본은 `127.0.0.1:8081`이다. 별도 호스트 연결은 비공개 네트워크와 TLS 종단을 사용한다. |

헬스 주소를 설정하면 웹 중단·복구를 감시한다. Alertmanager 토큰 파일을 설정하면 푸시 적체 경보를 받는다. 저장소를 설정하면 기존 이슈 릴레이가 등록을 처리하며, 지정 담당자가 있으면 새 이슈에 할당한다. 실제 담당자 수신은 계정에서 확인한다. 앱 HTTP가 중단돼도 DB와 GitHub가 가동 중이면 등록을 계속한다. DB도 중단되면 상태 파일에 관측을 보존하고 연결이 돌아온 뒤 순서대로 반영한다. 환경별 상태 파일은 한 프로세스가 잠금으로 소유한다.

GitHub App은 지정 저장소에 설치하고 Issues 쓰기 권한을 부여한다. 릴레이는 매번 지정 저장소로 범위를 좁혀 설치 토큰을 받는다. 운영자가 볼 진단 코드와 GitHub에 등록할 항목은 서로 독립적이다. GitHub 본문에는 환경, 장애 유형, 구성 요소, 영향 범위, 탐지 시각과 무작위 추적 키만 들어간다. [설치 토큰 인증](https://docs.github.com/en/apps/creating-github-apps/authenticating-with-a-github-app/authenticating-as-a-github-app-installation)

## 등록과 복구 확인

- 같은 환경·장애 유형·구성 요소는 복구 전까지 같은 기록을 사용한다. 등록 응답이 없으면 지정 저장소의 이슈에서 추적 키를 대조한다. 일치하지 않으면 운영 화면에서 **등록 결과 다시 대조**를 사용할 수 있다.
- 호출 제한은 `Retry-After` 또는 한도 복구 시각을 적용한다. 권한 거절은 조치 후 **이슈 등록 재시도**로 다시 예약한다. [GitHub 호출 제한 처리](https://docs.github.com/en/rest/using-the-rest-api/best-practices-for-using-the-rest-api#handle-rate-limit-errors-appropriately)
- 감시가 복구되면 장애 기록에 복구 시각을 남긴다. 수동 문의에서 시작한 장애는 담당자가 복구를 확인한다. 기존 GitHub 링크와 조치 이력은 계속 조회된다.
- 파일럿 시작 전 환경별 담당자와 대체 담당자, 헬스 확인과 장애 해제 기준을 정한다. 격리 대상에서 연속 실패·회복을 주입해 탐지와 복구까지 걸린 시간, 오탐 건수, GitHub 등록 건수를 기록한다.

## 리허설 기록

운영 화면에서 **서비스 장애** 또는 **운영 요약 → 진행 중 장애**를 연다. 발송 적체는 `DELIVERY_DELAY/PUSH`, 앱 중단은 `UNAVAILABLE/WEB`으로 표시된다. 종료한 건의 탐지·복구 시각과 조치 이력은 장애 목록 상세에서 조회한다.

수신 리허설에는 지정 담당자의 모의 수신 시각과 실제 수신 시각을 구분한다. 적체와 중단 별로 최초 탐지, 상세 확인, 복구를 기록하고, 콜드 스타트가 연속 실패 임계값을 넘겼는지도 확인한다. [격리 환경 실행 순서](../ops/metrics/README.md#발송-적체-경보와-복구-리허설)
