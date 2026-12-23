# 독립 암호화 백업과 오프라인 검사

[#226](https://github.com/ljh8450/oneul-shareroom/issues/226) · [내부 복구 목표와 판정](../../docs/reliability/recovery.md#내부-복구-목표와-판정) · [실행 도구](archive.py)

원본 A와 대기 B가 함께 손상돼도 남는 복구 지점을 보관한다. 두 프로젝트·코드 저장소와 장애 범위가 다른 저장소를 준비한다. 백업 담당자는 쓰기와 새 묶음 게시 권한만 사용하고, 이전 사본 삭제 제한·보존 기간과 독립 접근 감사는 저장소에서 관리한다. 이 도구는 복제나 장애 전환, 자동 예약, 보존 기한 정리를 수행하지 않는다.

## 준비

### 원본 읽기 역할

승인 후 관리자가 전용 역할 `sr_archive`를 NOLOGIN으로 만들고 앱 스키마의 USAGE만 부여한다. 이관·권한 변경이 없는 시간에 표와 시퀀스 소유자로 [권한 설정](backup-reader.sql)을 실행한다. 스크립트는 V48의 표 120개와 시퀀스 14개의 이름·종류·영속성 목록을 [사본 검사](archive.py)와 같은 기준으로 대조한다. 로그인이 가능하거나, 앱 쓰기·재부여·V32 사고 동기화 권한이 있거나, 소유자가 다르면 중단한다. 검증한 객체에만 SELECT를 요청하고 트랜잭션 안에서 객체 식별자와 유효 SELECT 권한을 확인한다. 오류가 나면 연결을 종료하고 변경 원인을 확인한다.

다른 스키마, 뷰와 함수 권한, 역할을 맡을 수 있는 사용자와 기본 권한, 동시 DDL은 별도 검토가 필요하다. 성공 후에도 관리자가 비밀번호 설정과 로그인 허용을 별도로 수행한다. 비밀값을 SQL 편집기나 셸 명령행에 적지 않는다. V48 이후에는 백업 대상 검토와 합성 복원 시험을 다시 진행한다.

### 실행 환경

- 먼저 [접속 파일 규칙](connection-policy.md)에 따라 원본 A의 읽기 전용 서비스 하나를 준비한다. 아래 명령에서 `fixture`는 서비스 이름의 예다. 검증·복원 장비에도 같은 릴리스의 `archive.py`와 [목록 원본](layout.sql)을 함께 둔다. 생성 장비에는 `connection_policy.py`도 필요하다.
- Linux 또는 Windows, Python 3.12, PostgreSQL 17 클라이언트와 `age`를 사용한다. 명령 검색 경로에는 신뢰하는 도구만 둔다. 원본에 읽기 전용 역할을 준비하고 SSL 인증서를 검증하는 전용 libpq 서비스와 비밀번호 파일을 지정한다. 트랜잭션 풀러보다 세션이 유지되는 연결을 사용한다. 비밀번호나 연결 문자열을 명령 인자에 넣지 않는다.
- 경로는 모두 저장소 밖의 절대 경로다. 보관 디렉터리는 미리 만들고 실행 계정 소유 0700으로 제한한다. 같은 디렉터리 내 이름 변경과 디렉터리 동기화가 지원되는 파일시스템을 사용한다. 외부 마운트가 빠졌을 때 로컬 경로로 대체되지 않도록 시작 전에 마운트와 독립 저장 위치를 확인한다.
- 별도 복구 장비에서 `age-keygen`으로 기본 키 한 쌍을 만들고 공개키 지문을 독립 경로로 확인한다. 백업 장비에는 공개키 한 줄만 전달한다. 개인키 파일과 비밀번호 파일은 실행 계정 소유 0600으로 제한한다. 개인키는 보관 디렉터리 밖에서 별도로 보호한다. 키를 교체해도 기존 묶음의 복구에 필요한 키를 유지한다. 암호문, 검산값, 키, 접속 파일과 검사 원문을 저장소나 CI 산출물로 공개하지 않는다.

Linux와 WSL 2에서는 리눅스 파일 권한과 동기화가 지원되는 외부 저장소를 먼저 연결한다. WSL의 일반 Windows 공유 폴더는 권한 동작이 다를 수 있다. 아래 예시는 `/mnt/independent`가 별도 저장소의 실제 마운트이고 하위 디렉터리가 미리 준비된 경우다. WSL 가상 디스크 안의 다른 폴더만으로는 호스트 장애에 대비할 수 없다.

```sh
set -eu
umask 077
mountpoint -q /mnt/independent
store=/mnt/independent/snapshots
ledger_store=/mnt/independent/ledgers
service="$HOME/.config/oneul/pg_service.conf"
passfile="$HOME/.config/oneul/pgpass"
pub="$HOME/.config/oneul/recipient.txt"
```

## Windows 로컬 보관

Windows에서는 WSL 없이 Windows PowerShell 5.1과 NTFS의 로컬 절대 경로를 사용한다. 기본 X25519 및 age 1.4의 새 기본 키 형식을 지원한다. 생성과 복구 장비에서 같은 키를 읽을 수 있는 버전을 검증한다. 백업 PC의 별도 비공개 폴더에 서비스 파일·비밀번호 파일·공개키를 두고, 보관 위치는 전체·원장용으로 나눈다. 복호화 개인키는 복구 PC의 별도 비공개 폴더에 둔다. 공개 동기화 경로나 다른 사용자가 상위 폴더를 교체할 수 있는 위치를 피한다. PC에만 둔 사본은 해당 PC의 분실·손상까지 견디지 못한다.

각 전용 폴더의 보안 고급 설정에서 소유자와 적용 대상을 확인한다. 실행 사용자, SYSTEM, 로컬 Administrators 이외의 권한 허용 항목은 상속된 항목까지 거절한다. Everyone과 Users 등 넓은 그룹의 권한은 전용 폴더에서 상속되지 않도록 준비한다. 신뢰한 권한만 새 하위 폴더·파일에도 그대로 적용해야 한다. 도구는 ACL을 수정하지 않는다. 입력 파일과 바로 위 디렉터리, 보관 디렉터리, 생성 묶음과 검사 파일을 확인한다. UNC, 장치 경로, 재분석 지점과 여러 하드 링크가 있는 파일도 거절한다. 경로 점검과 파일 사용 사이에 상위 경로를 바꿀 수 있는 계정까지 통제하지는 못한다.

신뢰하는 실행 파일 디렉터리만 담은 `PATH`에서 `pg_dump.exe`, `pg_restore.exe`, `age.exe`를 찾는다. 자식 프로세스에는 이 경로와 시스템 경로·로캘만 기본 전달한다. DB 설정은 덤프에만 전달하고 ACL 검사는 해당 경로만 추가로 받는다. 인증서와 서비스 파일은 사용자 프로필 기본값에 의존하지 않도록 절대 경로를 사용한다. 아래 값은 합성 시험 예시다.

```powershell
$env:PGSERVICE = 'fixture'
$env:PGSERVICEFILE = 'D:/private/config/pg_service.conf'
$env:PGPASSFILE = 'D:/private/config/pgpass'
python -B ops/standby/archive.py create --store D:/private/full --recipient-file D:/private/config/recipient.txt --max-bytes 16777216
python -B ops/standby/archive.py create --ledgers-only --store D:/private/ledger --recipient-file D:/private/config/recipient.txt --max-bytes 16777216
```

검사는 아래 Linux 예제의 같은 인자로 복구 PC에서 실행한다. Windows에서도 각 파일을 동기화한 뒤 같은 디렉터리 내에서 이름을 바꿔 게시한다. Windows 표준 라이브러리로 디렉터리 자체를 동기화하지 못하므로 전원 장애 후 최신 묶음의 존속은 보장하지 않는다. 재시작 후 보관 이력과 실제 묶음을 대조하고 다시 검사한다.

## 생성

환경 변수에는 경로·서비스 이름만 지정한다. 아래 용량은 16 MiB 합성 시험 예시다. 실제 잔여 전송량과 저장 공간에 맞춰 실행별 상한을 정한다.

```sh
PGSERVICE=fixture PGSERVICEFILE="$service" PGPASSFILE="$passfile" \
  python3 -B ops/standby/archive.py create --store "$store" \
  --recipient-file "$pub" --max-bytes 16777216

PGSERVICE=fixture PGSERVICEFILE="$service" PGPASSFILE="$passfile" \
  python3 -B ops/standby/archive.py create --ledgers-only --store "$ledger_store" \
  --recipient-file "$pub" --max-bytes 16777216
```

첫 명령은 전용 스키마 전체를, 두 번째 명령은 탈퇴·내보내기 철회 원장의 데이터만 `ledgers-<UTC 시작 시각>-<무작위 값>/`에 보관한다. `pg_dump` 17의 도움말에서 `--no-unlogged-table-data` 지원을 확인하고 양쪽에 적용한다. 원장 모드는 `--strict-names --data-only`와 스키마까지 명시한 `-t` 두 개를 사용한다. 원본의 두 테이블은 [V21](../../backend/src/main/resources/db/migration/V21__add_account_data_requests.sql)에서 정의한다. 원장에도 민감한 정보가 있으므로 전체 사본과 같은 보호가 필요하다. 사본 이후에도 탈퇴·철회가 생길 수 있어 원장은 별도 주기로 보관하고 최신 성공 시각과 누락 구간을 함께 기록한다.

`pg_dump`의 커스텀 아카이브를 파이프로 `age`에 넘긴다. 평문 덤프 파일을 만들지 않는다. 암호문 쓰기가 상한을 넘거나 어느 도구든 실패하면 임시 파일만 정리한다. 상한은 게시할 암호문 크기에 적용한다. DB에서 이미 읽은 데이터, 네트워크 부가 비용, 실패한 시도의 송신량과 월 누계는 별도로 집계한다. 서비스 중인 A와 B의 전송량을 각각 확인한 뒤 다음 실행 가능 여부를 정한다. 전송량이 불명확하면 반복 실행하지 않는다.

검산값과 암호문을 같은 임시 디렉터리에서 동기화한 후 `backup-<UTC 시작 시각>-<무작위 값>/`으로 한 번에 게시한다. `archive.age`와 `SHA256SUMS`만 들어 있다. 이미 게시한 묶음은 덮어쓰거나 지우지 않는다. 같은 보관 위치에 쓰는 두 번째 작업은 `busy`로 종료한다. 같은 원본에서 다른 경로로 동시에 실행하는 경우에는 별도 스케줄러에서 중첩을 차단한다. 강제 종료나 전원 장애 후에는 실행 중인 프로세스와 임시 파일을 확인하고 잠금 해제 여부를 담당자가 결정한다. 게시 후 디렉터리 동기화 실패 시에는 이미 보이는 묶음을 검사하고 새 실행을 결정한다.

## 검사와 복원 경계

복구 장비에서 신뢰할 수 있는 시점의 묶음을 선택하고 보관 위치를 읽기 전용으로 연결한다. `bundle`과 `ledger_bundle`은 검토한 전체·원장 묶음의 절대 경로로, `key`는 보관 위치 밖의 복구 전용 개인키 파일로 지정한다.

```sh
python3 -B ops/standby/archive.py verify --bundle "$bundle" --identity "$key"
python3 -B ops/standby/archive.py verify --ledgers-only --bundle "$ledger_bundle" --identity "$key"
```

1. 암호문 SHA-256을 확인한 뒤 복호화한 스트림에서 `pg_restore --list`로 전용 스키마와 V48 객체를 대조한다. 영속 표 116개와 Flyway 이력에는 정의와 데이터가 각각 필요하다. 비영속 표 3개는 정의만 있어야 한다. 시퀀스 정의 14개 중 영속 13개에만 복원값이 있어야 한다. 이름별로 누락·중복·혼입을 거절한다. 원장 모드는 `shareroom_pilot.account_deletion_ledger`와 `shareroom_pilot.data_export_revocations`의 `TABLE DATA`가 각 하나씩만 있어야 한다. 목록 조회가 먼저 종료돼도 마지막 암호화 블록까지 읽는다. 별도 복호화에서 `pg_restore --file=/dev/null`로 데이터까지 파싱한다. DB 대상이나 원본 접속 설정은 전달하지 않는다. 원문과 테이블 목록은 출력하지 않는다.
2. 성공하면 `action`, `status=ok`, 암호문 `bytes`, `productionAcceptance=unassessed`만 출력한다. 오류는 비영 종료다. 검산값은 전송 손상 확인에 사용한다. 공개키만 가진 제삼자도 유효한 새 묶음을 만들 수 있으므로 독립 보관 이력·생성 시각·접근 감사로 출처와 최신성을 대조한다.
3. 백업은 `shareroom_pilot`만 대상으로 한다. `public`, 외부 스키마의 함수·확장 의존성, 대형 객체, 역할·권한 및 unlogged 테이블의 데이터는 별도로 점검한다. 필요한 객체의 조회 권한과 RLS에 따른 누락 여부를 확인한다. 소유권과 권한은 복원 대상에서 다시 검토한다. 커스텀 형식을 실제 복원할 때도 `--no-owner --no-privileges`를 적용한다.
4. 별도 승인된 빈 복원 환경에서만 실제 복구를 진행한다. 외부 발송과 작업자를 끄고, 사후 원장 데이터는 별도의 빈 대조용 테이블에 읽어 들인다. 전체 사본에 이미 있는 행과의 충돌을 확인하고 탈퇴·철회를 반영한 뒤 다시 적용해도 결과가 같은지 확인한다. 사후 내역 공백이나 불일치가 있으면 전환을 보류한다. 공급자 접수 원장은 두 원장 묶음에 포함되지 않으므로 따로 확보한다. 기존 세션 차단, 계정별 자료 접근, 인증된 새 저장과 재조회, 이미 접수한 작업의 중복 방지를 검증한다. 내부 목표인 복구 30분과 유실 5분은 독립 복구 지점과 실제 전환 시간으로 판정한다. 이 도구의 성공만으로 목표 충족을 판정할 수 없다.

## 격리 복원 직후 함수 실행 권한

네트워크와 외부 작업자를 차단한 일회용 PostgreSQL 17에서만 진행한다. 원본과 대기 DB는 대상에서 제외한다. 빈 `archive_restore`에 다른 역할과 멤버십이 없는 전용 `restore_owner NOLOGIN`을 만들고 이 DB에만 CREATE를 허용한다. 검증한 전체 사본을 관리 연결에서 `pg_restore --role=restore_owner --no-owner --no-privileges --exit-on-error --single-transaction`으로 복원한다. 출처가 불확실한 덤프는 실행하지 않는다.

ACL을 생략하면 V32의 SECURITY DEFINER 함수에 기본 PUBLIC 실행 권한이 생길 수 있다. 스키마 USAGE와 함수 실행 권한을 따로 확인한다. **격리 서버의 로컬 소켓**에서 아래처럼 실행한다.

```sh
psql -X -w -v ON_ERROR_STOP=1 -h /var/run/postgresql -U postgres -d archive_restore \
    -c 'SET ROLE restore_owner' -f ops/standby/restore-privileges.sql
```

DB 이름과 역할 검사는 네트워크 격리를 대신하지 않는다. 스크립트는 소유자, 표 수, 함수 서명·반환형·고정 검색 경로를 확인하고 PUBLIC 실행 권한을 회수한다. 소유자 외 직접 실행 권한이 남으면 트랜잭션을 취소하므로 연결을 계속 차단하고 원인을 조사한다. 재실행할 수 있다. 운영 역할을 부여하지 않는다. 전체 함수 본문, 다른 객체와 기본 권한, 역할 상속, RLS, 앱별 허용·거절은 전환 전에 별도로 검증한다.

구조 비교는 원본과 복원본의 정의 차이를 종류별로 기록한다. 같은 버전의 빈 DB에 이관문을 적용한 뒤 같은 도구와 옵션으로 다시 덤프·복원해 대조한다. 원본과 신규 설치본, 복원본과 대조 복원본이 각각 일치해도 정의 문자열의 차이와 동작 검증 결과는 분리해 기록한다. 설명되지 않는 차이 또는 필수 동작 미검증 시 전환을 보류한다.

## 회귀 확인

이 검사는 V48용이다. 이전 릴리스의 사본은 보존하고 당시 목록과 일치하는 도구로 별도 복원한다. 이름 대조만으로는 데이터 행의 완전성, Flyway 이력의 내용, 함수·트리거·제약 등 DDL의 일치 여부를 알 수 없다. 새 대상 복원, 이력과 지문 대조, 애플리케이션 검증이 필요하다.

`bash ops/standby/drill.sh --archive`는 내부망의 합성 DB에서 전용 읽기 역할로 전체·원장 사본을 생성한다. Flyway 이력은 이름만 같은 시험용 표이고, 서비스 파일 검사는 이 내부망에 한해 시험용 검사로 대체한다. 네트워크를 끊은 뒤 전체 사본을 복원하고, 정상 키와 검산값이 있지만 업무 표의 데이터가 누락된 사본도 거절하는지 확인한다. 실제 접속 설정의 허용·거절 사례는 `python3 -B ops/standby/test_connection_policy.py`에서 별도로 시험한다.

`python3 -B ops/standby/test_archive.py`는 외부 프로그램 대신 로컬 합성 스트림으로 실행한다. 전체·원장 모드 바꿔치기, 원장 누락·중복·다른 테이블 혼입, 중복 실행, 기존 사본 보존, 용량 초과, 도구 실패, 잘못된 스키마, 검산 손상, 목록 뒤 인증 실패와 데이터 손상을 검사한다. 실제 도구 확인에는 격리 PostgreSQL 17에서 합성 테이블을 만들고 임시 수신 키로 두 모드의 생성·검사를 수행한다. 실제 사용자 자료나 운영 자격 증명을 시험에 사용하지 않는다.
