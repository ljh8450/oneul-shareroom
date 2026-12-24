# AI 자료·피드백 조회 재현

[#289](https://github.com/ljh8450/oneul-shareroom/issues/289)에서 팀의 피드백 정리 작업 한 건을 대상으로 선택 자료의 순서와 열람 범위, SQL 실행 횟수를 확인한다. 기준 코드는 `93fd167`이다.

## 실행

JDK 25와 Docker, PostgreSQL 17.12 이미지가 필요하다. 서비스 설정과 API 키가 없는 로컬 환경에서 저장소 루트를 기준으로 실행한다.

```sh
cd backend
./gradlew --console=plain --info test --tests '*AiSourceBatchTest' --tests '*AiReliabilityTest'
```

전용 시험은 Testcontainers의 빈 데이터베이스에서 작업자를 끄고 합성 자료 30개와 동일 회차의 피드백 100개를 역순으로 선택한다. 실제 전송은 생략하고 호출 원장과 완료 처리에 합성 결과를 입력한다. 첫 실행은 Gradle 의존성과 Docker 이미지를 받을 수 있다.

## 측정 범위

`AiSourceBatchTest.fullJobPreservesEveryReferenceCheckAndItsOrder`에서 이전의 ID별 두 SELECT를 같은 행에 여섯 번 실행한다. 이어서 실제 작업 제출부터 완료까지 진행한다. 각 구간 시작 때 해당 컨테이너의 `pg_stat_statements`를 초기화하고 두 종류의 SELECT만 합산한다. 표준 출력에서 `AI_SOURCE_SQL`을 찾으면 된다.

| 처리 구간 | 자료·피드백 확인 횟수 | 기존 SQL | 변경 SQL |
| --- | ---: | ---: | ---: |
| 제출 스냅샷과 생성 응답 | 2 | 260 | 4 |
| 선점 시 권한 확인과 입력 준비 | 2 | 260 | 4 |
| 전송 직전 | 1 | 130 | 2 |
| 결과 처리 | 1 | 130 | 2 |
| 합계 | 6 | 780 | 12 |

2026년 12월 25일 로컬 JDK 25와 PostgreSQL 17.12에서 `AiSourceBatchTest` 6건과 `AiReliabilityTest` 20건이 통과했다. 표준 출력은 `AI_SOURCE_SQL materials=30 feedback=100 passes=6 before=780 after=12`로 두 종류의 참조 SQL 실행 횟수가 98.46% 줄었다.

입력이 없으면 해당 종류의 조회를 건너뛴다. 누락된 항목 하나라도 있으면 남은 자료만으로 계속 진행할 수 없다. 중복 ID, 개수 상한, 팀·회차 불일치, 비공개 전환, 열람 이력 범위 변경, 피드백 버전 변경과 팀 탈퇴를 별도로 검사한다. 첨부 내용과 이전 회차 결정은 기존 처리 순서를 유지한다.

이 비교는 해당 참조 SQL의 실행 수만 다룬다. 원문 행 수와 크기, 앱 전체 SQL, 전송 바이트, 응답 속도 및 100명 동시 처리 성능은 측정 대상에서 제외했다. 일일 외부 AI 30회 제한, 전사 후 생성에 필요한 두 번의 호출, 대기열과 동의 정책은 그대로다.
