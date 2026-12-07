# 오늘 조회와 예약 공지 기준선

2026-12-07. 원격 main `1764063414326a6001a4fed52d4899a1f99ee0cd`, Flyway V28, PostgreSQL 17.12, Java 25, Windows, 로컬 Docker, Hikari 최대 연결 4개. 두 합성 계정의 미계획 할 일은 각각 100개와 10,000개다. 입력은 순번과 계정 규모로 정한 작업 ID, 고정 시작 시각, 80자 메모로 재생성한다. 운영 집계는 미실행이다. 제공된 운영 집계의 기간과 표본 수는 확인되지 않았다.

| 측정 | 100개 계정 | 10,000개 계정 |
| --- | ---: | ---: |
| 미계획 SQL 실행 시간 3회 (ms) | 0.112 / 0.104 / 0.102 | 4.637 / 4.434 / 4.299 |
| 반환 행 / 최상위 shared hit / 정렬 메모리 | 100 / 5 / 39 kB | 10,000 / 215 / 1,869 kB |
| 로그인 GET /api/today p95 3회 (ms) | 30.473 / 31.207 / 43.978 | 98.273 / 72.633 / 70.088 |
| 평균 본문 크기 (UTF-8 bytes) | 25,225 | 2,529,027 |
| HTTP 오류 / 표본 | 0 / 60 | 0 / 60 |

![세 차례의 HTTP p95 측정값](today-p95.svg)

SQL은 예열 1회 뒤 3회 측정했다. HTTP는 실제 Spring HTTP 서버에 모의 OIDC로 로그인하고 같은 세션에서 계정별 3회 예열한 뒤 20건씩 3회 순차 요청했다. p95는 오름차순 19번째 값이며 본문 수신까지 포함한다. 이 부하는 동시 사용자 급증 시의 처리량을 측정하지 않는다. [실행 계획 원문](today-plan.txt) · [HTTP와 공지 원문](http-notice.txt)

예약 공지는 회차마다 한 팀에 동시에 도래한 20건을 만들고 실제 공지 발행 트랜잭션을 한 건씩 호출했다. 예약 시각부터 수신함 레코드에 지정된 생성 시각까지의 p95는 103.998 / 95.496 / 99.846 ms였다. 스케줄러의 폴링 간격, 커밋 이후의 기기 수신 시간은 측정 범위 밖이다.

## 재현

Docker가 실행 중이고 PostgreSQL 17.12 이미지를 사용할 수 있는 환경에서 저장소 루트의 PowerShell로 실행한다. JDK 25가 필요하다.

```powershell
.\docs\reliability\measure-today.ps1
$env:SHAREROOM_BASELINE = '1'
$env:SPRING_DATASOURCE_HIKARI_MAXIMUMPOOLSIZE = '4'
Set-Location backend
.\gradlew.bat test --tests '*measureReliabilityBaseline' --rerun
Select-String -Path build/test-results/test/TEST-com.oneul.shareroom.auth.OidcSessionIntegrationTest.xml -Pattern '^BASELINE '
```

## 후속 비교 기록지

| 조건 | 기록할 값 |
| --- | --- |
| 가설과 채택 기준 | 사용자 영향, 예상 병목, 성공 지표, 허용 회귀, 판단선의 근거 |
| 입력 출처 | 합성 시드 또는 승인된 운영 집계의 출처·기간·표본 수, 분포와 누락 범위 |
| 환경 | SHA, 스키마, DB·JVM, 연결 풀, 자원, 동시 사용자 수, 예열과 표본 수 |
| 측정 | 같은 입력의 현행 및 대안 1·2·3 각각의 SQL 행·버퍼, HTTP p95·오류율·크기, 작업 대기, 반복 편차 |
| 판정 | 채택 대안과 근거, 포기한 대안의 비용, 원자료, 운영 재검증 결과 또는 미실행 사유 |

후속 조회 개선은 응답 크기와 지연을 함께 비교한다. 페이지를 모두 읽었을 때 누락·중복이 없는지도 같은 입력으로 확인한다.
