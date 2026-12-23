# 백업과 구독에 쓰는 로컬 접속 파일

[백업 실행기](archive.py)와 [구독 실행기](subscribe.py)는 접속 전에 [서비스 정의](connection_policy.py)를 검사한다. A 보관용과 B 구독 설치용으로 **서로 다른 서비스 파일과 패스파일**을 준비한다. Git 저장소와 백업 폴더 밖의 비공개 경로를 사용한다. 실행 중에는 파일을 변경하지 않는다. Linux는 디렉터리 0700과 파일 0600을 사용하고 Windows는 실행 계정 외의 일반 사용자에게 접근을 허용하지 않는다.

## 접속별 허용 값

| 단말에서 접속하는 대상 | 직접 연결의 사용자 | 세션 풀러의 사용자 |
| --- | --- | --- |
| 백업 원본 A | `sr_archive` | `sr_archive.<A 참조>` |
| 구독을 설치할 B | `shareroom_migration` 또는 별도 승인한 `postgres` | 동일 역할 뒤에 `.<B 참조>` 추가 |

- Supabase 연결 화면에서 프로젝트 참조와 호스트를 대조한다. 참조는 영문 소문자와 숫자 20자다. 직접 호스트는 `db.<참조>.supabase.co` 형식이다. 공유 세션 풀러는 `aws-0-ap-northeast-2.pooler.supabase.com` 같은 AWS 호스트를 허용한다. 두 방식 모두 포트는 5432, DB는 `postgres`다. 트랜잭션 풀러는 허용하지 않는다.
- 구독에 입력하는 원본 A는 직접 호스트여야 한다. B와 프로젝트 참조가 같으면 중단한다. **B 서버가 A에 연결하는 복제 경로는 직접 연결만 사용한다.** 단말에서 B에 접속할 때의 TLS 신뢰와 별도로 B 서버가 A 인증서를 검증할 수 있어야 한다. [설치 순서와 승인 조건](README.md#설치-순서)을 먼저 확인한다.

## 서비스 파일

[PostgreSQL 17 서비스 파일](https://www.postgresql.org/docs/17/libpq-pgservice.html)의 접속 옵션은 같은 이름의 환경 변수보다 우선한다. 따라서 실제로 선택할 파일을 먼저 검사한다. [서버 인증서 검증](https://www.postgresql.org/docs/17/libpq-ssl.html)과 [Supabase 접속 방식](https://supabase.com/docs/guides/database/connecting-to-postgres)을 함께 확인한다.

아래 예시의 `<A 참조>`를 실제 프로젝트 참조로 교체하고 `PGSERVICEFILE`에는 파일의 절대 경로를 지정한다. 보관 시 `PGSERVICE`는 첫 줄의 대괄호를 뺀 `archive-a`다. 구독 설치 시 B 전용 파일을 지정하고 실행기에 해당 서비스 이름을 입력한다. 비밀번호는 별도 `PGPASSFILE`에서 관리한다. 복제 전용 역할의 비밀번호는 구독 실행기에만 직접 입력한다.

```ini
[archive-a]
host=db.<A 참조>.supabase.co
port=5432
dbname=postgres
user=sr_archive
sslmode=verify-full
sslrootcert=system
gssencmode=disable
require_auth=scram-sha-256
connect_timeout=10
```

- ASCII로 작성한다. 첫 줄에 서비스 하나만 선언하고 각 줄에는 공백 없이 `키=값`을 쓴다. 서비스명은 영문자·숫자·점·밑줄·하이픈 1~80자다. 빈 줄은 허용한다. 주석, 중복 키, 예시 외의 키, 여러 호스트, 비밀번호와 패스파일 경로는 거절한다. 한 줄은 최대 512자, 전체는 최대 8,192바이트다.
- 마지막 세 줄은 선택 사항이다. 지정한다면 각각 `disable`, `scram-sha-256`, 1~10초만 허용한다. 나머지 항목은 필수다.
- 시스템 신뢰 저장소가 대상 인증서를 신뢰할 때만 `sslrootcert=system`을 사용한다. 전용 CA가 필요하면 출처를 확인한 인증서 파일의 절대 경로를 넣는다. 로컬 디스크에 있는 저장소 밖의 일반 파일을 사용한다. 검증 실패 시 호스트와 신뢰 체계를 확인하고 TLS 검증을 유지한다.

검사는 파일 구문, 접속 대상 형식, 역할 이름, TLS 설정과 CA 파일 경로를 확인한다. 실제 프로젝트 소유권, DB 권한, 인증서의 유효성, 원격 로그 처리와 복제 성공은 [운영 사전 점검](preflight.md)과 연결 시험에서 따로 확인한다. 설정을 직접 출력하거나 패스파일을 첨부하지 않는다.
