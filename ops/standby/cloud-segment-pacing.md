# 분할 저장용 선택 정책 (#268)

서울 B에서 `cloud-pacing.sql`을 이미 설치한 PostgreSQL 17을 대상으로 한다. 파일 추가만으로 운영 설정은 바뀌지 않는다. 원본 A, 함수 실행 권한, 알림 수신처, 월간 요금제와 하루 32 MiB 예산은 그대로 둔다.

## 동작과 복원

- 매분 상태를 확인한다. 직전 저장 성공과 HTTP 204를 확인한 뒤, 변경이 없고 남은 2분 간격 조회 비용과 AI 예약 1회분을 감당할 수 있으면 다음 호출을 2분 뒤에 보낸다. 변경이 있거나 이 잔액 기준에 미달하면 3분 뒤에 보낸다.
- 의도한 대기는 `paced`로만 남긴다. 사본 시점, 사용액, 요청 번호와 성공 시각은 갱신하지 않는다. 응답 누락, 지연, 직전 실패 등 기존 예외 처리는 유지한다. 중지·기한 만료·예산 부족은 기존 차단 조건이 우선한다.
- 적용 전 B와 V4 복원 검증 결과를 확인한다. B 관리자 연결에서 명시적 트랜잭션 하나로 `cloud-segment-pacing.sql`을 실행한다. 함수 본문이나 소유자, 권한이 예상과 다르거나 재적용이면 실패하므로 롤백하고 실제 버전을 확인한다. 적용 후에는 기존 표본에서 매분 기록과 다음 성공을 확인한다.
- 호출 간격을 이전 1~3분 정책으로 되돌릴 때는 새 트랜잭션 안에서 `SET LOCAL sr.segment_pace_guard='restore'` 후 같은 파일을 실행한다. V4 사본과 복원 코드는 유지한다. V4를 읽지 못하는 구버전 작업자로 변경하면 다음 저장이 실패한다.

## 로컬 재현

저장소 루트에서 `bash ops/standby/test-cloud.sh`로 전체 격리 검사를 실행한다. 시계 검사만 실행하려면 `ops/standby`에서 PostgreSQL 17 실행 파일 디렉터리를 인자로 넘긴다. Python의 psycopg와 cryptography가 필요하다. 테스트는 임시 로컬 DB와 모의 HTTP 큐를 사용한다.

```sh
python3 -B - /usr/lib/postgresql/17/bin <<'PY'
import sys, tempfile
from pathlib import Path
import cloud_lab, test_cloud_cron
with tempfile.TemporaryDirectory() as root:
    with cloud_lab.lab(Path(sys.argv[1]), Path(root)) as (_, b, _):
        print(test_cloud_cron.test(b))
PY
```

`test_cloud_pacing.py`는 두 정책의 실제 함수를 가상 시계로 실행해 임계값·예외·경보와 원복을 검사한다. `test_segment_day.py`는 아래 조건에서 분 단위로 두 예산 구간과 다음 성공까지 계산한다. 각 간격 결정을 두 SQL 파일의 실제 조건식과 대조한다.

- 매일 갱신 후 0분, 630분, 1,260분에 시작해 180분 동안 메시지와 쓰기 요청을 각각 14,400건 적재한다고 가정한다. 대기 중 새 입력은 모두 합산한다.
- 가정한 차감액은 유휴 16,384 B, 변경 시 16,384 + 98,304 + 26,000 + 430 × 쌍 수 B다. 일반 변경은 실제 차감 전에 376,832 B를 확보해야 한다. AI 1회 예약 기준은 1,163,264 B다.
- 아래는 합성 비용 모형의 결과다. 이전 정책의 거절 시각은 마지막 180분에 사용이 몰린 경우다. 선택 정책의 최대 사용량은 각 입력별 세 시작 시각과 두 구간 중 최댓값이다.

| 5분 동안의 입력 | 이전 정책의 첫 예약 거절 | 선택 정책 하루 최대 | 32 MiB 중 남은 양 |
| --- | ---: | ---: | ---: |
| 매분 80건 | 갱신 후 1,389분 | 25,113,904 B | 8,440,528 B |
| 첫 분에 400건 | 갱신 후 1,437분 | 22,168,512 B | 11,385,920 B |
| 첫 두 분에 각 200건 | 갱신 후 1,407분 | 22,292,816 B | 11,261,616 B |

추가로 세 시간 전체가 하루 예산 구간 안에 들어가는 시작 시각을 매분 바꿨다. Python 모형 3,783건 모두 28,800쌍을 반영했고 최장 간격은 180초였다. 매분 80건일 때 최대 25,238,208 B를 써서 8,316,224 B가 남았다. 다른 두 유형은 위 표와 같았다. 다음 코드는 별도 점검용이다.

```python
from test_segment_day import simulate, BASE, EXTRA

def cost(count, minute):
    return BASE + EXTRA + 26000 + 430 * count

for profile in ("smooth", "burst", "split"):
    rows = [simulate(start, cost, profile=profile) for start in range(1261)]
    assert all(not row["held"] and row["applied"] == 28800 for row in rows)
    print(profile, max(row["used"] for row in rows), max(row["maxSlotSeconds"] for row in rows))
```

실제 로컬 전송 측정값으로 비용을 바꿀 때는 `pg_meter.measure`가 반환한 성공 건별 영수증을 메시지 수에 연결한다. 아래 `samples`는 80·160·240·400건으로 측정한 영수증 사전이다.

```python
from test_segment_day import measured, simulate

charge = measured(samples)
for profile in ("smooth", "burst", "split"):
    for start in (0, 630, 1260):
        print(profile, start, simulate(start, charge, profile=profile))
```

중간 크기에는 다음 표본까지의 최대 차감액을 쓴다. 최대 표본 초과, 양쪽 응답 바이트 합계 불일치, 응답량보다 적은 차감액은 거부한다. 측정기가 없으면 표의 가정 비용으로만 평가한다.

기존 `cloud-budget.sql`의 `pacedAiCovered`는 3분마다 60 KiB를 쓸 때 AI 예약이 가능한지를 계산한다. 위 채팅 시나리오의 예산은 별도로 평가하고, 실제 잔액은 `bytesLeft`와 갱신 시각을 함께 확인한다.

이 모형의 정상 최대 저장 슬롯 간격은 180초, 한 번 예약을 놓친 시험은 240초였다. 반복 누락과 최대 차감액을 결합하면 예산 안에서 예약을 거절한다. 실제 일정 지연, 전송·복원 시간, 압축률 편차, 다른 기능의 쓰기와 플랫폼 전체 전송량은 별도 확인이 필요하다. 운영 RPO 5분과 RTO 30분은 실측 전까지 목표로 둔다.
