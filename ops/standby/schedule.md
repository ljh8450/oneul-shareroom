# 로컬 백업 예약과 상태 판정

[#226](https://github.com/ljh8450/oneul-shareroom/issues/226) · [독립 보관 준비와 수동 검사](archive.md) · [예약 도구](schedule.py)

한 호스트의 한 실행 계정에서 매분 `run`을 호출한다. 전체는 UTC 날짜별 한 번, 계정 탈퇴·내보내기 철회 두 원장은 기본 5분 구간마다 한 번 시도한다. 구간 경계는 UTC 자정부터 계산한다. 5분 이상이고 하루를 나누어떨어지게 하는 정수 분으로 원장 주기를 바꿀 수 있다. 중단 중 놓친 구간은 따라잡지 않는다. PC 절전·종료, WSL 중지, 시계 오차, 앞선 작업 지연과 실패로 공백이 생길 수 있다. 목표 유실 5분 충족은 별도 복구 훈련으로 판정한다.

## 처음 준비할 때

1. [보관 도구](archive.md)의 Python 3.12, PostgreSQL 17, age, 전용 읽기 역할과 파일 권한을 준비한다. 서비스 파일과 비밀번호 파일, 설정, 공개키, 상태, 전체·원장 보관 디렉터리를 저장소 밖에 둔다. 복호화 개인키는 별도 복구 장비에만 둔다. 경로는 절대 경로를 사용하고 상태·전체·원장 디렉터리는 각각 따로 만든다. Linux 파일은 0600, 폴더는 0700을 사용한다. Windows의 경우 상위 폴더와 상속 권한도 먼저 확인한다.
2. 이번 달 A·B 사용량, 서비스·복제·재시도 예상량과 안전 여유를 제외하고 백업 전용으로 배정할 수 있는 바이트를 정한다. `month`는 현재 UTC 월, `allocated_bytes`는 이 도구에 배정한 월 총액이다. 남은 예산을 같은 달의 총액에 중복해 더하지 않는다. 매달 다시 검토하고 설정을 갱신한다. 사본이 커지면 개별 상한과 주기를 함께 검토한다.
3. 아래 값은 합성 예시다. Windows에서는 각 경로를 `D:/private/config/recipient.txt` 같은 로컬 경로로 바꾼다. 월이나 필수 양의 정수 한도가 없으면 실행하지 않는다.

```json
{
  "state_dir": "/srv/oneul/state",
  "full_store": "/mnt/independent/full",
  "ledger_store": "/mnt/independent/ledger",
  "recipient_file": "/srv/oneul/config/recipient.txt",
  "month": "2026-12",
  "allocated_bytes": 2000000000,
  "full_max_bytes": 16777216,
  "ledger_max_bytes": 32768,
  "ledger_minutes": 5
}
```

두 작업이 함께 예정되면 원장부터 처리한다. 각 시도 전에 개별 암호문 상한의 두 배를 월 배정량에서 차감해 상태에 저장한다. 잔액이 모자라면 해당 작업을 건너뛰고 실패로 알린다. 실패·중단 후에도 차감분은 유지한다. 하루 계획액은 `2 × (전체 상한 + 원장 상한 × 1440 ÷ 원장 주기)`다. 2배는 여유를 둔 예산 기준이다. **DB의 실제 송신량은 이 도구로 제한할 수 없다.** 압축 전 데이터, TLS, 조회 비용, 중단 시점과 월 경계에 걸친 작업으로 차이가 난다. 공급자의 실제 잔량과 별도 저장 여유를 대조하고 불확실하면 예약을 중지한다. 자동 삭제는 없다.

### 전송 예산과 사본 확인

V48의 일별 전체 전송량이 커질 때는 [날짜별 변경분 읽기와 독립 복원 시험](daily-segments.md)을 참고한다. 선택 설정 `segments`를 추가한 경우에만 일별 전체 작업에서 변경된 부분을 전송한다. 이때 `full_max_bytes`는 COPY 전 예측 상한, `segments.max_snapshot_bytes`는 로컬 암호화 묶음의 크기 상한으로 적용한다. 기존 월 예약액 산식과 별도 원장 처리는 유지한다.

이미 가동 중이면 [분할 전환 사전 점검과 원복](segment-preflight.md)을 먼저 수행한다. `status`는 마지막 관찰 시각을 기록한다. DB 접속과 상태 변경 없이 이행 가능 여부만 조사할 때는 `segment_preflight.py check`를 사용한다.

작은 원장도 접속과 목록 조회가 필요하다. 선택 항목 `ledger_reserve_bytes`에 양의 정수를 지정하면 원장 시도마다 이 값과 암호문 상한의 2배 중 큰 값을 예약한다. 일 계획액은 `2 × full_max_bytes + max(2 × ledger_max_bytes, ledger_reserve_bytes) × 1440 / ledger_minutes`다. 기존 설정은 그대로 동작한다. 첫날과 마지막 날의 UTC 날짜를 모두 포함해 계산한다. 실제 송신량과 무관한 내부 차감 규칙이므로 공급자 사용량도 대조한다.

각 실행에서 마지막 사본들의 암호문과 검산 파일을 대조한다. 파일 누락은 `missing`, 불일치는 `invalid`다. 새 사본 검산 실패는 `failed`로 기록하고 직전 성공 시각을 유지한다. 검산 파일까지 교체되는 상황과 복호화 가능 여부는 판단할 수 없다. 개인키를 예약 설정에 넣지 않는다. 첫 실행 후와 주기적인 별도 점검에서 [독립 검사](archive.md)를 수행한다.

### Windows 작업 스케줄러

1. 사용자 전용 폴더에 설정과 승인한 도구를 두고 정해진 실행 파일 경로를 사용한다. 작업 인수·로그에 접속 정보나 키를 넣지 않는다. 초기화는 한 번만 수행하고 남은 예산으로 첫 원장과 전체 사본을 모두 만들 수 있는지 확인한다.
2. 일반 사용자, 로그인한 동안만 실행, 중복 인스턴스 무시, 실행 시간 제한, 절전 해제 안 함으로 설정한다. 자동 실행에 관리자 권한을 주지 않는다. 로그인 시와 반복 트리거를 사용하고 지난 구간을 일괄 재시도하지 않는다. 로그아웃·절전·네트워크 단절은 보호 공백이다.
3. 마지막 실행 시각·종료 코드와 `status`를 함께 본다. `invalid`, 누락, 예산 부족이나 반복 실패가 나타나면 작업을 비활성화하고 보존 사본과 실행 상태를 점검한다. 라이브 프로세스를 확인하기 전에 잠금을 지우거나 상태를 초기화하지 않는다. 조치 후 기존 상태를 유지한 채 재개한다.
4. UTC 월이 바뀌면 사용량 주기와 여유를 다시 검토하고 설정의 월·총액을 명시적으로 변경한다. 일정만으로 복제 지연이나 서비스 복구 목표를 판정하지 않는다.

## 실행

Ubuntu·WSL에서 아래와 같은 전용 실행 파일을 프로젝트 밖에 두고 실행 계정만 읽고 실행할 수 있게 한다. 실제 마운트와 도구 경로는 현장 설정으로 바꾼다. 마운트 확인 실패 시 로컬 경로로 대신 쓰지 않는다.

```sh
#!/bin/sh
set -eu
umask 077
mountpoint -q /mnt/independent
export PATH=/usr/lib/postgresql/17/bin:/usr/local/bin:/usr/bin:/bin
export PGSERVICE=fixture
export PGSERVICEFILE=/srv/oneul/config/pg_service.conf
export PGPASSFILE=/srv/oneul/config/pgpass
exec /usr/bin/python3.12 -B /opt/oneul/ops/standby/schedule.py "$1" --config /srv/oneul/config/schedule.json
```

처음 한 번 `/srv/oneul/backup init`을 실행한다. 이전에 예약 도구로 성공한 사본이 없어 종료 코드 2가 예상된다. `/srv/oneul/backup status`로 상태를 읽는다. `init`과 `status`는 DB에 접속하지 않는다. 운영 일정과 예산을 확인하고 승인받은 후 전용 계정의 crontab에서 아래처럼 호출할 수 있다. 결과는 로컬에서만 확인하고 원격 메일 발송을 비활성화한다.

```cron
MAILTO=""
* * * * * /srv/oneul/backup run >> /srv/oneul/state/ticks.log 2>&1
```

Windows 작업 스케줄러에서는 전용 계정과 보안 설정을 유지하고 매분 새 호출, 기존 인스턴스 실행 중 새 실행 금지, 누락 실행 일괄 재시도 금지를 사용한다. [Windows 예시](archive.md#windows-로컬-보관)대로 신뢰할 수 있는 실행 경로와 세 가지 PG 환경 변수를 준비한 래퍼 안에서 다음과 같이 호출한다. 절대 경로의 Python을 지정하고 호출 결과를 그대로 반환한다. 최초 한 번만 `init`, 점검에는 `status`를 사용한다.

```powershell
& 'C:/tools/Python312/python.exe' -B 'C:/oneul/ops/standby/schedule.py' run --config 'D:/private/config/schedule.json'
exit $LASTEXITCODE
```

## 관찰과 장애 대응

- `before`와 `after`의 `ageSeconds`는 최근 성공한 예약 시도의 시작부터 지난 초다. 수동 생성 사본은 별도로 확인한다. 최근 묶음의 암호문이나 검산 파일이 없으면 `missing`, 비어 있거나 검산이 다르면 `invalid`, 정상 검산 후 경과 시간이 주기를 초과하면 `stale`이다. 정상 0, 누락·손상·오래됨 2, 시도 실패 1을 반환한다. 외부 감시에서 비영 종료와 호출 기록의 중단을 함께 확인한다. `recent`도 복호화·복원 검사를 대신하지 않는다.
- `lastAttempt`가 `budget`, `failed`, `unknown`이면 예산, 도구 실패, 실행 결과 불명을 구분해 조사한다. `remainingReservedBudgetBytes`는 이 도구의 미배정 잔액이다. 시도 전에 의도를 저장해 같은 구간에서 반복하지 않는다. 실패 후 다음 구간부터 시도한다. `status`도 관찰 시각을 기록한다. 시계 역전은 `clock-reversed`, 이전 월 설정은 `review-month`로 중지한다.
- 상태 디렉터리와 보관 위치의 `.archive-running`이 남으면 실제 프로세스·게시 여부부터 대조한다. 백업 실패를 해소하려고 상태 파일을 초기화하지 않는다. 상태 유실·손상, Windows 전원 장애 뒤에는 중복 시도와 예산 누락을 막기 위해 실제 사본과 월 사용량을 대조한 뒤 재개한다. 동일 원본을 여러 호스트나 별도 상태 디렉터리에서 실행하면 중복을 막을 수 없다.
- `python -B ops/standby/test_schedule.py`는 합성 시계와 모의 게시로 구간, 예산, 중단, 중첩, 시계 역전, 파일 누락을 확인한다. 실제 예약 등록, 운영 접속과 복구 인수는 포함하지 않는다.
