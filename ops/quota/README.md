# 무료 전송량 사전 점검

[클라우드 경보 설치와 복구](cloud/README.md)에서 PC 없이 관리 API를 조회하는 경로와 인수 기준을 확인한다. 아래는 기존 대시보드 대조 절차다.

[#278](https://github.com/ljh8450/oneul-shareroom/issues/278) · [Render 웹 운영 기준](../../docs/reliability/render-bandwidth.md) · [대기 DB 내부 예산](../standby/cloud-sync.md)

기간별 전체 사용량을 로컬에서 판정한다. Python 3.11 이상 표준 라이브러리만 사용한다. `watch.py`에는 네트워크 호출, 인증, 유료 설정 변경과 메시지 전송 기능이 없다. 실행하는 쪽에서 공식 화면의 수치를 넣고 결과를 전달한다. 이 프로젝트에서는 별도 Codex 예약이 대시보드를 읽고 채팅에 결과를 알린다. PC가 꺼져 있거나 로그인이 만료되면 지연될 수 있다. 가동 중인 DB 동기화와 외부 장애 경보는 이 도구에 의존하지 않는다.

## 집계 대상

| 입력 | 사용할 값 | 합산하지 않는 항목 |
|---|---|---|
| render | [Render](https://render.com/docs/outbound-bandwidth) My Workspace의 Monthly Included Usage → Included Bandwidth | 서비스별 시간 합계, DB 요청·HTTP 하위 분류 |
| supabase | [Supabase](https://supabase.com/docs/guides/platform/manage-your-usage/egress) 무료 조직의 Usage → Current billing cycle → All projects → Egress | Cached Egress, 개별 프로젝트 합계, 함수 호출 수, 로그 GB |

플랜·포함량이 바뀌면 먼저 기준을 검토한다. 5 GB를 5,000,000,000 B로 고정했다. 서울 B의 32 MiB는 저장 허용 여부를 정하는 내부 수치다. 두 공급자 사용량에 더하거나 실제 전송량으로 대체할 수 없다. 원본의 DB 응답, PC 백업과 복구용 다운로드도 별도로 살핀다.

## 실행과 판정

프로젝트 루트의 격리 시험은 `python -B -m unittest discover -s ops/quota -v`로 실행한다. 운영용 상태에는 시험 관측을 넣지 않는다. 동일한 로컬 SQLite 파일에 공급자와 관측 시각별로 사용량을 보관한다. 작업 트리 밖의 개인 경로를 사용하고 그 파일을 커밋하거나 공유하지 않는다.

```powershell
# 공식 화면을 방금 읽은 값만 사용한다. 날짜는 YYYY-MM-DD, 종료일은 다음 주기 시작일이다.
python -I -B ops/quota/watch.py render --state $state --start $first --end $next --gb $amount
python -I -B ops/quota/watch.py supabase --state $state --start $first --end $next --gb $amount
# 로그인이 풀리거나 수치를 확인하지 못한 공급자에만 실행한다.
python -I -B ops/quota/watch.py supabase --state $state --missing
```

- 표시된 결제 주기의 날짜 경계를 UTC 자정으로 근사한다. Render는 달력 월, Supabase는 해당 조직 화면의 기간을 쓴다. 경계에서는 표시된 기간과 갱신을 다시 확인한다. 원본의 표시 정밀도와 공급자 집계 지연이 있다.
- 기본 관측 시각은 실행 시각이다. 별도로 지정할 때만 시간대가 있는 `--observed`를 쓴다. 2시간 초과, 미래 시각, 같은 시각의 다른 값, 과거로의 변경, 주기 중 감소, 겹치는 주기는 기존 유효 기록을 갱신하지 않는다. 36시간 넘게 관측이 비면 공백을 표시하고 최신 값부터 새로 비교한다.
- 70%는 주의, 85%는 긴급, 100%는 소진이다. 18~36시간 전 중 24시간에 가장 가까운 표본과 비교한 하루 환산 증가량이 145 MB를 넘거나 해당 속도로 주기 종료까지 소진되면 주의다. 주기 안에 48시간 이내 소진이 예상되면 긴급이다. 1~18시간의 최근 표본으로도 단기 급증을 검사한다. 이를 월 전체로 확대하지 않는다.
- 첫 관측으로는 증가율을 알 수 없다. 소진 예정 시각은 추세가 유지된다는 가정의 근삿값이다. 갱신 후에는 이전 주기를 합산하지 않는다. 월 갱신으로 서비스가 자동 복구됐다고 판단하지 않는다.
- 출력의 `notify`가 없으면 동일한 상태를 반복 통보하지 않는다. 새 위험, 회복, 새 주기, 관측 불가와 관측 재개를 구분한다. 종료 코드 2는 관측이나 입력 오류다. `fault`가 있으면 기존 `level`이 normal이어도 정상 판정을 보류한다. `data-restored`는 관측 재개만 뜻한다. 상태 저장 시점과 채팅 전달 시점이 다르므로 알림을 보장하지 않는다.
- 운영 부하를 유발하는 요청 없이 잔량, 공급자 범위, 다음 갱신일과 추세를 대조한다. 임계치를 넘으면 작업별 내역과 실제 사용량을 먼저 확인한다. 결제 등록, 플랜 변경, 자동 백업 중단, 운영 부하 시험을 수행하지 않는다.
