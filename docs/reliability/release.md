# 배포 전환과 복귀 검사

계획 18 · E24 · [#218](https://github.com/ljh8450/oneul-shareroom/issues/218). [파일럿 설정](../../backend/src/main/resources/application-pilot.properties)에서 Flyway 자동 실행이 꺼져 있다. 앱을 전환하기 전에 이관과 권한 검사가 모두 끝나야 한다.

## 조합별 판단

| 대상 | V46 DB | V47 DB | V48 DB |
| --- | --- | --- | --- |
| 78254ae의 응원 저장·채팅 알림 조회·통계 SQL | 가능 | 가능 | 가능 |
| 응원 반응 기능 | 보류 | 가능 | 가능 |
| 친구 요청·수락 알림 | 보류 | 보류 | 가능 |
| 78254ae 정적 웹 | 기존 범위 | 반응 미표시 | **복귀 보류** |
| b05c385와 현재 웹·서버 일괄 배포 | 보류 | 보류 | 사전 검사 후 전환 후보 |

V47은 중간 스키마다. V47 전용 배포본은 가정하지 않았다. V46 웹 [Interactions.tsx](https://github.com/ljh8450/oneul-shareroom/blob/78254ae/frontend/src/features/notice/Interactions.tsx)는 `FRIEND_REQUEST`·`FRIEND_ACCEPTED`의 이름과 이동 경로를 모른다. 구 서버는 새로운 종류도 그대로 반환한다. V48 DB에서 구 웹을 배포하려면 먼저 호환 처리를 추가해야 한다. 직전 [b05c385 웹](https://github.com/ljh8450/oneul-shareroom/blob/b05c385/frontend/src/features/notice/Interactions.tsx)은 두 종류를 처리한다.

## 다음 배포 때 확인할 순서

1. 현재 앱과 복귀 후보의 커밋, 활성 프로필, 기대 DB 버전, 변경 SQL·권한과 외부 작업자를 적는다. 새 테이블·트리거·필수 열이 있으면 [실행 계약](../../ops/release/check-runtime.sql)에 추가한다. 해당 버전의 조회·쓰기·선점 검사를 [ReleaseCompatibilityTest](../../backend/src/test/java/com/oneul/shareroom/release/ReleaseCompatibilityTest.java)에 추가한다.
2. 빈 DB와 기존 자료의 격리 복원본에서 각각 이관을 시험한다. 이관 담당자가 아래 이력 검사를 실행해 선택된 스키마, 목표 버전, `main_history=true`, `failed=0`을 확인한다. 이 저장소에는 V19 파일이 없다. 파일럿처럼 번호 체계가 다르면 자동 판단을 중단하고 각각의 이력을 대조한다. 이 검사는 파일 체크섬 검증을 대신하지 않는다. 해당 릴리스의 Flyway 검증과 반복 이관 결과도 확인한다.
3. 실제 앱과 동일한 역할·검색 경로에서 실행 검사를 따로 실행한다. V46은 `base_46`, V47은 `reactions_47`, V48은 `notifications_48`까지 모두 참이어야 한다. `missing`에는 후속 버전의 항목도 표시된다. V48에서는 빈 문자열이어야 한다. 이력과 실행 검사의 스키마가 다르거나, 오류·결측·미지원 버전이면 전환을 보류한다.
4. 구버전과 호환되는 확장부터 적용한다. 구 앱은 새 이벤트 종류를 이해하는지 확인한다. 권한 검사와 복구 지점 확인 후 새 앱·작업자를 전환한다. 저장·세션 재사용·발송 결과·통계 증가를 확인한다. 백그라운드 쿼리 실패와 적체도 점검한다.
5. 이상 시 새 요청 유입과 새 작업자 선점을 멈추고 진행 중인 요청 키와 현재 발송 상태를 대조한다. 기존 작업자의 2분 임대가 남은 행과 결과 불명 행을 임의로 대기 상태로 돌리지 않는다. 호환 가능한 앱·웹·작업자 조합으로 복귀하고 새 트리거의 요청·수락·종료 처리와 통계 증가를 다시 확인한다. 자동 스키마 하향은 수행하지 않는다.

다음 명령은 저장소 루트에서 실행한다. 연결 서비스는 운영자가 승인한 읽기 전용 점검 환경에서 사전에 설정한다. 두 SQL은 각각 조회 한 문장으로 구성된다. `psql` 종료 코드와 결과 열을 모두 확인해야 한다. SQL이 거짓을 반환해도 프로세스는 정상 종료할 수 있다.

```sh
PGSERVICE=release_history_reader psql -X -v ON_ERROR_STOP=1 -f ops/release/check-history.sql
PGSERVICE=release_app_role psql -X -v ON_ERROR_STOP=1 -f ops/release/check-runtime.sql
cd backend
./gradlew --offline test --tests '*ReleaseCompatibilityTest'
```

## 격리 시험 결과

2026-12-22 KST 재검증 결과 두 시험 모두 통과했다. 실패 0건, 건너뜀 0건이다. 아래는 JUnit XML 표준 출력에서 추출한 단계별 결과다.

```text
RELEASE schema=fresh version=48 base=true reactions=true notifications=true
RELEASE schema=upgraded version=46 base=true reactions=false notifications=false
RELEASE schema=upgraded version=47 base=true reactions=true notifications=false
RELEASE schema=upgraded version=48 base=true reactions=true notifications=true
```

- 빈 DB에서 통계 쓰기·계정 삭제 이력 조회·친구 알림 함수 실행 권한을 각각 회수하거나 트리거를 비활성화하면 실행 검사가 전환 보류를 반환했다. 권한과 트리거 복구 후 저장과 조회가 통과했다. 두 SQL 모두 읽기 전용 트랜잭션에서 실행했다.
- 기존 DB에서 세션 1개를 재사용했다. V46→V47→V48→구 SQL 복귀 동안 응원 7건과 반응 2건이 보존됐고 통계는 1→2→3→4로 증가했다. 미결 친구 요청의 소급 발송은 0건이었다. 복귀 뒤 신규 요청은 수신자, 수락은 발신자에게 대기 1건씩 생겼고 관계 종료 시 정리됐다.
- 같은 요청 키로 동시에 들어온 두 번째 쓰기는 첫 트랜잭션의 커밋을 기다리고 기존 결과 1건을 읽었다. 구 작업자의 임대 중 신규 전송 0건, 교체한 이벤트에 과거 응답 반영 0건, 새 작업자의 모의 공급자 접수 1건을 확인했다. 응답 유실 행은 구 작업자가 다시 선점하지 않았다.

## 격리 시험에서 발견한 누락

- 이력 수를 마지막 번호와 단순 비교하면 빈 DB에서도 실패했다. 저장소의 V19 공백과 반복 이관을 분리해 매 버전별 파일 검증과 번호 집합 검사를 함께 적용했다.
- 최소 권한 역할에서 기기 저장 시 `active_push_owner` 트리거의 `account_deletion_ledger` 조회 권한이 빠져 실패했다. 회원 추가 시에는 `ai_member_change`가 팀 명단 버전과 AI 작업을 함께 갱신한다. 실행 검사에 이 간접 의존성과 트리거 실행 권한을 포함했다. 운영 DB에서의 권한 누락 여부는 확인하지 않았다.

## 검증의 한계

검사는 격리 PostgreSQL 17.12와 Java 25에서 이전 SQL 계약을 재현한다. 현재 작업자는 실제 구현에 메모리 모의 전송기를 연결한다. 세션은 Spring Session JDBC의 합성 OIDC 주체를 다시 읽는다. 실제 두 버전 웹·서버 바이너리 동시 기동, 브라우저 쿠키, 운영 계정·권한·행 보안 정책과 실기기 수신은 별도 인수 대상이다. 두 SQL은 전환 전 점검용이며 배포 파이프라인에 자동 연결하지 않았다.
