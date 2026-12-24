# PC가 꺼진 동안 보존할 복원 사본

[운영 검증 #226](https://github.com/ljh8450/oneul-shareroom/issues/226) · [구현 #254](https://github.com/ljh8450/oneul-shareroom/issues/254)

A는 읽기 전용 원본이다. 서울 B의 [Cron과 pg_net](https://supabase.com/docs/guides/functions/schedule-functions)이 매분 같은 프로젝트의 Edge Function을 호출한다. 데이터와 신규 키를 다루는 주체는 이 함수 한 개다. B에 다른 함수 배포 권한을 가진 사람도 프로젝트 비밀에 접근할 수 있어 배포자를 제한한다. 운영 트래픽은 계속 A로 보낸다.

```mermaid
sequenceDiagram
    participant B as B 예약
    participant E as B Edge Function
    participant A as A 읽기 전용
    participant S as B 암호화 저장소
    B->>E: 1분마다 단기 서명
    E->>S: 중복과 예산 검사 후 예약
    E->>A: 한 시점에 전체 검산
    A-->>E: 전체 지문과 변경된 표
    E->>S: 암호문 검산 후 시점과 함께 커밋
```

## 보호 범위

- [플랫폼 JWT 검사](https://supabase.com/docs/guides/functions/auth)를 이 함수에서만 끈다. 공개 경로로 들어오는 POST는 42초 범위의 HMAC을 검증한 뒤에만 DB에 연결한다. B에서 중복·과거 시각을 거절한다. 큐에는 키와 DB 암호가 남지 않는다. 유효한 요청을 먼저 재전송해도 대상, SQL, 데이터를 지정할 수 없다. 잘못된 호출도 함수 호출량에 영향을 줄 수 있어 외부 호출 급증을 별도로 감시한다.
- A와 B 모두 TLS 호스트 검증을 켠 세션 풀러를 쓴다. 전용 역할은 연결 1개로 제한한다. 기존 PC의 계정·키·사본, 초기 격리본과 분리한다. A의 V48 영속 표 117개와 시퀀스 13개만 보존한다. 휘발 표 3개는 복원 시 비운다. Supabase Auth와 Storage 객체, 외부 발송 결과는 별도로 대조해야 한다.
- A의 반복 읽기 트랜잭션에서 행 해시를 정렬해 검산한다. 같은 행이 여러 개 있어도 개수를 반영한다. 무변경이면 지문만 확인하고, 변경 시 해당 표를 복사한다. 큰 AI 작업 표는 UUID 해시로 64개 그룹으로 나눠 바뀐 그룹만 전송한다. 마지막 행을 지우면 빈 그룹을 기록한다. 복원할 때는 그룹을 합쳐 원본 표 지문으로 대조한다. 이 형식은 처음 설치하는 버전 2 전용이다. 시퀀스는 MVCC 대상에서 빠져 승격 전에 다시 정렬한다. 열 정의와 Flyway 이력 변경 시 중단한다. 트리거·제약 등은 신뢰한 별도 스키마로 복원할 때 확인한다.
- 각 표는 압축 후 AES-256-GCM으로 암호화한다. 이전 목록과 복원 키에 묶인 HMAC, 각 조각 및 전체 목록의 해시, 만료와 선점 상태를 확인한 뒤 B 트랜잭션 하나로 갱신한다. 전체 사본을 과거 상태로 되돌리는 위험은 별도 보관한 최종 시각과 비교한다. 최신 한 벌만 보관하므로 논리 삭제·오염도 따라간다. 독립 보관하는 일별 백업과 삭제·철회 원장을 유지한다. PC 전원이 꺼진 동안 로컬 백업 작업은 정지한다.

## 설치 순서

관리형 프로젝트의 관리자가 이미 `pg_read_all_data`를 상속하면 새 표의 암호문도 읽을 수 있다. 설치가 부여하는 관리자 권한은 새 스키마의 사용과 상태 표 조회뿐이다. 기존 전역 권한은 변경하지 않는다. 설치와 활성화에서 실제 테이블·열 권한 목록을 대조하고, 암호문 표의 추가 읽기 부여나 관리자 쓰기, 동기화 역할의 기존 저장소 접근은 거절한다. 프로젝트 전체 관리자나 함수 배포 권한자가 비밀까지 접근할 수 있는 위험은 별도 관리한다.

초기 실행을 다시 시작할 때는 실패 단계와 커밋된 객체를 먼저 대조한다. 원본 읽기 역할이 이미 존재하면 로그인 차단 상태·역할 속성·읽기 범위·소유자 부여 여부를 검증한다. 이미 통과한 원본 권한 부여를 실행하지 않고 대기 저장소가 생성되지 않았을 때만 해당 단계부터 이어간다. 부분 설치된 저장소를 삭제하거나 교체하지 않는다.

1. `bash ops/standby/test-cloud.sh`로 합성 PG17 세 대와 Deno를 검증한다. 컨테이너 실행 중 외부 네트워크는 차단한다. pg_cron, pg_net, Vault는 대역을 사용한다. 실제 함수 기동과 예약 실행은 아래에서 따로 확인한다.
2. 두 프로젝트·리전·무료 플랜·사용량·잔여 디스크와 기존 객체 이름을 확인한다. 각 SQL은 명시적 트랜잭션에서 실행한다. A의 관리자가 `cloud-reader.sql`, 이관 소유자가 `cloud-reader-grant.sql`, B의 관리자가 `cloud-store.sql`을 실행한다. 예상과 다르면 중단하고 새 역할은 로그인 불가로 유지한다.
3. 전용 암호 두 개, 암호화 키, 무결성 키, 호출 키를 각각 독립 난수 32바이트의 소문자 16진수로 만든다. 관리 암호와 토큰은 저장하지 않는다. 복원용 키 사본은 B 밖의 보호된 위치에 보관한다. 전용 로그인은 SCRAM으로 설정한다. B의 [함수 비밀](https://supabase.com/docs/guides/functions/secrets) `ONEUL_CLOUD_CONFIG`에는 원본과 대상 참조 a/b, 풀러 ah/bh, 전용 암호 ap/bp, encryption, pin, 검증한 V48 열·이력 지문 shape/history를 JSON으로 둔다. `ONEUL_CLOUD_TICK`과 B Vault의 `oneul_cloud_tick`에는 동일한 전용 호출 키만 넣는다. 비밀은 명령 인자·쿼리 본문·로그에 적지 않는다.
4. B에서 pg_cron, pg_net, supabase_vault, pgcrypto를 확인한다. 검증한 B 참조만 `PROJECT_REF`에 치환하고 `cloud-cron.sql`과 `cloud-renew.sql`을 한 트랜잭션에서 실행한다. 예약은 꺼진 상태다. B에 `oneul-cloud-sync` 하나만 배포한다. 무서명 401과 상태 불변을 확인한다.
5. B에서 트랜잭션 범위 설정 `sr.cloud_seconds`와 `sr.cloud_bytes`에 최초 기간과 누적 한도를 넣고 `cloud-arm.sql`을 실행한다. 예시 기간은 86400초, 최초 누적 한도는 64 MiB다. 한 번 `SELECT sr_cloud_clock.dispatch()`를 실행하고 커밋한다. 큐 등록과 HTTP 204만으로 성공 처리하지 않는다. 최신 원본 시각, 표·시퀀스 및 실제 재복원을 확인한다.
6. 검증 직후 수동으로 한 번 더 호출해 최신 상태를 확인하고 `cloud-start.sql`로 1분 예약을 켠다. 예약 성공과 비용 여유를 확인한 뒤에만 `sr.cloud_daily_bytes`를 24~40 MiB 범위의 바이트 수로 지정해 `cloud-continuous.sql`로 24시간 단위 자동 갱신을 허용한다. 예시 32 MiB는 33554432다. 잔여 한도는 이월하지 않는다. 0은 다음 갱신을 중단한다. 미승인 상태는 자동 만료된다.

## 비용과 중단 조건

분당 1회면 30일 43,200회다. [무료 한도](https://supabase.com/pricing)는 조직 전체의 다른 함수와 전송량을 합쳐 검토한다. [함수 제한](https://supabase.com/docs/guides/functions/limits)과 실제 DB 부하도 확인한다. 최초 예약은 8 MiB, 최초 COPY 상한은 6 MiB다. 이후 매분 기본 16 KiB를 먼저 확보하므로 1,440회의 기본액은 22.5 MiB다. 하루 32 MiB를 31번 배정하면 약 1.04 GB다. 내부 예상치는 공급자 집계와 별도로 추적한다. [조직 전체 전송량](https://supabase.com/docs/guides/platform/manage-your-usage/egress)에는 다른 서비스도 포함된다.

### 변경이 몰릴 때의 예산 관리

1. A의 표별 지문 117개를 이름의 ASCII 순으로 정렬해 32바이트씩 이어 붙인 뒤 Base64로 전송한다. B의 암호화 목록도 Base64로 읽는다. 계산에 쓰는 원본 지문과 V2 저장 형식, 복원 키 및 권한은 유지한다.
2. 변경 시 96 KiB를 추가로 확보한 뒤 목록을 받는다. 시퀀스만 바뀌면 표 전송분을 예약하지 않는다. 표가 바뀌면 일반 256 KiB, AI 작업 포함 시 1 MiB를 더 확보한다. 값과 행 개수, 열 수로 PG 응답 비용을 추산해 예약분을 넘을 큰 묶음은 행을 읽기 전에 거절한다.
3. 작은 변경은 성공한 커밋에서만 기본액 외에 지문·목록의 길이, COPY 원문, 행별 메시지·열 정보 및 여유 8 KiB를 계산해 미사용분을 돌려준다. AI 작업, 4개 표 초과, COPY 16 KiB 초과는 추가 고정액 96 KiB 이상을 유지한다. 실패한 예약은 환급하지 않는다. 갱신 시점이나 총한도가 달라지면 이전 작업의 정산을 막는다.
4. B의 기존 갱신 함수에는 [경계 처리](cloud-renew-guard.sql)를 한 트랜잭션으로 한 번 적용한다. 자동 갱신이 켜진 상태에서 만료까지 최대 4초 남으면 기존 만료 시각까지 기다린 뒤 조건을 재검사한다. 현재 할당을 일찍 교체하지 않는다. 대기가 더 길거나 작업이 오래 걸리면 여전히 만료를 넘길 수 있다. 적용 전후 본문 해시와 실행 권한을 검증한다. 원복은 같은 파일 직전 같은 트랜잭션에서 `SET LOCAL sr.renew_guard='restore'`를 실행한다. 함수 코드는 직전 정상 배포본으로 되돌릴 수 있다. 예약을 다시 만들거나 잔액을 초기화하지 않는다.
5. [읽기 전용 잔액 조회](cloud-budget.sql)를 현재 분 저장 또는 계획 대기 확인 후 실행한다. `covered`는 남은 기본액과 AI 최대 한 건의 추가 예약 여유만 의미한다. `ai-risk`, `normal-risk`, `base-risk` 순서로 여유가 줄어든다. `ticksLeft`는 만료 전 분 경계 수의 상한이다. 갱신 직전 대기한 한 건은 다음 창에 배정될 수 있다. 실제 저장 공백은 [24시간 조회](cloud-audit.sql)에서 따로 확인한다.
6. 같은 창에서 완료된 두 표본의 `used` 차이에서 저장 횟수 차이 × 16,384를 빼면 기본액 외 차감량을 얻는다. 실패분도 포함된다. 각 표본이 완전한지 확인하고 중간에 정책이 바뀌었거나 갱신 횟수가 건너뛰면 비교를 보류한다. 32 MiB 자동 갱신 후 연속한 두 창의 `budget` 차이는 앞 창의 전체 차감량이다. 갱신마다 누적 사용량에 같은 32 MiB를 더하는 성질을 쓴다. 최초 64 MiB 구간에는 이 공식을 쓰지 않는다.

### 변경이 집중될 때의 저장 간격

외부 경보를 먼저 조정하고 기존 예약이 정상인 B에서 [적응형 예약](cloud-pacing.sql)을 `BEGIN`과 `COMMIT` 사이에 한 번 적용한다. 권한과 원본 함수 본문 해시가 다르면 중단한다. 직전 버전 복귀는 같은 파일 직전 같은 트랜잭션에서 `SET LOCAL sr.pace_guard='restore'`를 실행한다. 이후 실제 매분 저장을 확인하고 경고를 기존 주기 1분과 유예 1분으로 되돌린다.

- Cron은 매분 관측한다. 직전 저장이 HTTP 204, 성공 시각, 요청 시각와 일치하고 사본 나이가 150초 미만인 경우에만 연속 두 번까지 발송을 기다린다. 대기 중에는 기존 사본과 HTTP 기록을 유지하고 성공 신호를 보내지 않는다. 실패나 관측 공백 뒤에는 기존 중지·만료·예산 제한 내에서 다음 분에 재시도한다.
- 만료 전 남은 분(현재 포함)에 대해 보통 변경 한 번에 60 KiB, 큰 AI 변경의 예약 여유 1,163,264바이트를 잡는다. 매분 가능하면 1분, 격분이면 2분, 그 외에는 3분 간격을 쓴다. 직전 변경이 없고 3분 간격 예산이 확보되면 매분 확인한다. 현재 64 MiB 구간과 이후 매일 32 MiB 구간 모두 같은 산식이다. 잔액이나 한도를 늘리지 않는다.
- `pacedAiMargin`은 이후 3분마다 60 KiB를 차감하고 큰 AI 한 번을 예약할 때의 잔액이다. 음수이면 잔여 부하를 재평가한다. `covered`라도 이 값과 실제 공백을 확인한다. `CLOUD_PACED_DAY`는 같은 SQL로 1,440분을 계산한다. 반복된 변경은 같은 표의 마지막 상태에 합쳐진다고 가정한다. 여러 표가 커지거나 한 번에 100 KiB씩 계속 바뀌면 3분마다 보내도 고갈될 수 있다. 대기 구간에 발생하고 사라진 중간 상태는 복원할 수 없다.

`bash ops/standby/test-cloud.sh --service`의 CLOUD_METER는 격리된 PG17 두 대의 응답을 합산한다. 인증과 프로토콜을 포함하며 TLS와 TCP/IP, 요청, 공급자 청구량은 제외한다. CLOUD_DAY는 이 실측 비용으로 분당 한 건씩 1,440분을 계산한다. 112분 단위로 조용한 85분 후 작은 변경 10건이 몰리는 합성 사례와 큰 AI 변경, 과부하를 분리한다. 전체 날짜의 실제 저장 성공을 입증하는 검사는 아니다. CLOUD_RESERVE의 부족 직후 재시도는 시험 실행기가 직접 호출한다. 실제 예약에는 다음 갱신까지 보류하는 조건이 있다.

큰 첨부가 있는 표 변경, CPU 초과, 무료 프로젝트 일시 중지, 네트워크 오류와 예산 고갈은 5분 초과 원인이 된다. DB를 매분 전체 검산하므로 규모가 커지면 분할 또는 변경 로그 방식으로 재설계한다. 반복 실패 5회에서 발송을 보류한다. B 자체 장애는 외부 감시가 필요하다. 다음 읽기 전용 조회에서 120초 경고, 240초 긴급, 300초 초과 시 목표 이탈로 본다. 시각 누락은 미확인이다. 원본 시각과 이전 사본의 최장 공백을 외부로 기록한다. 예약 실행 이력은 해당 작업에 한해 보존 기간을 정하고 디스크 증가율을 확인한다.

```sql
SELECT c.outcome,c.last_tick,c.queued,c.last_failure,c.windows,s.runs,s.changed,s.reason,
       s.failures,s.last_ok,s.expires,s.budget-s.used AS remaining,
       extract(epoch FROM clock_timestamp()-s.snapshot) AS age_seconds,
       s.prior_age_ms
FROM sr_cloud_clock.status c JOIN sr_cloud.state s USING(id);
```

장애 시 `cloud-stop.sql`로 해당 job만 정지하고 별도 트랜잭션의 `sr.cloud_seconds=0`과 `cloud-arm.sql`로 쓰기를 차단한다. 유출 의심 시 전용 역할의 로그인을 막고 키를 교체한다. 중단 잠금·연속 실패는 자동 해제하지 않는다. 원인과 마지막 정상 시점 확인, 권한 재검토, 복원 검증 후에만 관리자가 다시 허용한다. 기존 사본은 보존한다.

## 예산 갱신과 72시간 관찰

예약 시작이 확인된 B에서 `cloud-window.sql`을 트랜잭션으로 한 번 적용한다. 설치 시 기존 예약의 이름, 명령, 소유자, 기존 함수 본문 지문을 확인한다. 대상이 다르거나 이미 적용된 경우 중단한다. 설치에 실패하면 트랜잭션 전체를 롤백하고 기존 예약을 확인한다.

변경분 예산 부족이 이미 기록됐거나 실패가 4건 누적된 시점에 최소 호출량과 최대 변경 예약액의 합 1,163,264바이트가 남아 있지 않으면 발송을 보류한다. 승인된 일일 한도가 갱신되면 다시 시도한다. 실제 장애 5회 누적이나 수동 정지 상태는 해제하지 않는다. 보류 중에는 사본이 오래되므로 목표 위반 여부를 확인한다.

서버가 매분 `sr_cloud_clock.samples`에 직전 HTTP 응답과 현재 확인된 저장 시각, 직전 커밋 전 공백, 이번 발송 판단을 남긴다. 원문·헤더·사용자 식별자는 제외한다. UTC 분을 기준으로 4,320칸을 순환해 사용한다. 24시간 창의 각 분에 기록이 있는지와 실제 저장 번호 증가량을 모두 확인한다. 최근 기록이 오래됐거나 관측을 빠뜨린 경우는 인수 보류다. B 자체 장애 감지와 알림 전송에는 외부 관찰자가 필요하다.

```sql
WITH bounds AS (SELECT date_trunc('minute',clock_timestamp()) AS edge),
observations AS (
    SELECT m.* FROM sr_cloud_clock.samples m CROSS JOIN bounds b
    WHERE checked_at>=b.edge-interval '24 hours' AND checked_at<b.edge
)
SELECT count(*) AS minutes_seen, 1440-count(*) AS missing_minutes,
       min(checked_at) AS first_seen, max(checked_at) AS last_seen,
       max(greatest(age_ms,prior_age_ms)) AS worst_ms,
       max(runs)-min(runs) AS commits_between_samples,
       count(*) FILTER (WHERE outcome='paced') AS paced_minutes,
       count(*) FILTER (WHERE outcome NOT IN ('queued','paced')) AS held_or_failed,
       count(*) FILTER (WHERE timed_out OR last_http IS DISTINCT FROM 204) AS transport_unknown_or_failed,
       count(*) FILTER (WHERE level='missing' OR prior_age_ms IS NULL) AS unknown,
       count(*) FILTER (WHERE level='breach' OR prior_age_ms>300000) AS breaches
FROM observations;
```

## 인수 기준

### 서버 관측과 외부 경보

서울 대기 DB에서 해당 분 처리가 끝난 뒤 [읽기 전용 관측 SQL](cloud-audit.sql)을 실행한다. 현재 분을 제외한 1,440분과 현재 분까지 확인한다. `pacedMinutes`는 계획 대기 횟수다. `tailPaced`는 `tailOk`와 잔액 조회의 `complete`가 모두 참일 때만 인정한다. 각 분의 HTTP 결과와 저장 번호는 직전 작업을 나타낸다. `tailOk`는 마지막 분과 조회 시점 사이의 저장이 이어졌는지 확인한다. `maxMs`와 `tailMaxMs` 둘 중 큰 값으로 최신성을 판단한다. `breach`는 300초 초과, `unconfirmed`는 미관측·누락·미확정, `review`는 예산 미갱신·응답 이상·120초 이상 지연 등 검토 사유, `ok`는 서버 관측 통과다. 계획 대기도 기존 120초 내부 관측 기준을 유지하므로 `review`가 나올 수 있다. 갱신 횟수와 갱신 뒤 정상 저장도 확인한다. 진행 중인 호출은 저장이 끝난 뒤 다시 확인한다.

동의한 운영자만 [Healthchecks 무료 플랜](https://healthchecks.io/pricing/)에 두 체크를 둔다. 경고는 OnCalendar `*-*-* *:*:30` UTC와 유예 3분을 사용한다. 분 초반에 도착하면 약 3분 30초 뒤 경고한다. 도착 시각에 따라 약 3~4분 사이에서 달라진다. 긴급은 기존 Simple 1분과 유예 3분을 유지한다. [상태 변경](https://healthchecks.io/docs/configuring_checks/) 시 본인 이메일로 장애·복구를 알리고 반복 알림을 끈다. 실제 발송에는 수신처의 처리 지연이 더해진다. 별도 시험 체크에서 성공 신호를 한 번 전송한 뒤 신호를 끊고 장애 1회, 다시 보내 복구 1회를 확인한다. 실제 사본 예약은 중단하지 않는다.

B의 [Edge 비밀 저장소](https://supabase.com/docs/guides/functions/secrets)에 두 체크의 개별 UUID만 경고,긴급 순서로 쉼표 하나로 이어 `ONEUL_CLOUD_CHECKS`에 보관한다. URL·관리 키·공백은 넣지 않는다. 미설정 시 전송하지 않는다. 요청은 저장 성공 후에만 각 [고정 목적지](https://healthchecks.io/docs/http_api/)로 본문 없이 1회 보낸다. 호출 시각과 송신 IP 등 통신 정보가 남는다. 키·경로·응답은 로그에 남기지 않는다. 첫 수신과 연속 갱신을 모두 확인해야 한다. 오류는 별도 경고로 기록하고 이미 확정된 DB 커밋을 재시도하지 않는다. 해제 시 먼저 해당 감시를 일시 중지하고 전용 설정만 제거한다. 체크 주소가 노출되면 해당 체크를 교체한다.

### 실제 앱으로 격리 복구 시험

JDK 25, Docker에서 `JAVA_HOME`을 지정하고 `bash ops/standby/test-cloud.sh --service`를 실행한다. 빌드 이후 네트워크를 분리한 컨테이너에서 합성 사본을 검증하고 실제 Spring 앱을 실행한다. `CLOUD_AUDIT_CHECK`, `CLOUD_WINDOW_CHECK`, `CLOUD_REPLAY`의 `serviceResult`, `CLOUD_SYNC_CHECK`를 확인한다.

운영자가 실제 암호화 사본을 검증할 때에는 지정된 PC의 보호된 경로에서 실제 A 참조 지문·시퀀스만 읽어 시점을 기록한다. 가상 장애 선언 후 원본 접근을 끝낸다. B의 최신 서명 사본과 독립 보관한 스키마로 복원하고, 복원·제약 검사 후에만 `restore_cipher.restore`의 선택 인자 `service`로 `functools.partial(service_trial.run, java=java, jar=jar)`를 넘겨 시험한다. 시험 전용 프로세스는 기존 행이 보이지 않는지 확인하고, 임시 PG17에만 열과 행 수준 보안 정책을 추가한다. 외부 OIDC를 루프백 발급자로 대체하고 작업자와 외부 발송을 끈다. 실제 계정 쿠키나 서비스 비밀을 제공하지 않는다.

가상 장애부터 앱 시험 진입까지의 경과 시간에 `firstWriteSeconds`와 `firstReadSeconds`를 각각 더한다. 재시작은 같은 JVM 안에서 Spring 컨텍스트를 닫았다가 새로 만드는 과정이다. 로그인·쓰기·재조회·재시작 후 같은 요청의 중복 방지와 정리를 구분한다. 직전 사본 나이와 원본 참조 지문 일치를 함께 기록한다. 운영 장애 탐지·실제 인증사·네트워크 전환·마지막 사용자 쓰기·역이관은 별도 검증 대상이다.

### 복구 목표 판정

버전 2의 암호문은 원본 조회 열을 전부 담는다. 서명과 암호문·평문 크기를 먼저 검산한다. V48에서 PostgreSQL이 다시 계산하는 저장 생성 열은 `reminder_jobs.ready_at`과 `chat_attachments.byte_count`다. 두 열만 COPY 입력에서 제외하고 IDENTITY와 다른 열은 유지한다. 생성 열이 있는 행의 열 개수나 줄 끝이 다르면 복원을 중단한다. 재계산 후에는 생성 열까지 포함한 전체 행 지문을 원본과 비교한다. 스키마가 바뀌면 이 위치와 기준 서명을 함께 재검증한다.

`cloud_restore.read_cloud`에 독립 보관한 최소 허용 시각을 밀리초로 전하고 `restore_cipher.restore`에 별도 검증한 일별 백업의 스키마와 함께 넘긴다. 빈 PG17에 복원해 시퀀스, 모든 행, 무결성 제약과 휘발 표를 확인한다. 원격에서 받은 SQL은 실행하지 않는다. 인증된 최신 사본도 바로 앱에 연결할 수 없다. PC 미접속 중 예약을 최소 24시간 관찰하고 각 구간에서 이전 시각과 현재 시각의 최대 공백을 검토한다. 장애 인지, 단일 쓰기 차단, 복원 및 서비스 연결, 로그인·저장·재조회, 철회·삭제 반영과 복귀까지 승인된 훈련에서 확인해야 복구 30분과 유실 5분 목표를 판정한다. 운영 무중단 조건에서는 격리 훈련만 수행한다.
