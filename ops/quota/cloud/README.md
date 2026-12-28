# PC 없이 전송량 점검하기

[이슈 #328](https://github.com/ljh8450/oneul-shareroom/issues/328) · [기존 대시보드 판정기](../README.md)

소유자 한 명의 비공개 Google Apps Script에서 15분마다 관리 API만 읽는다. 운영 서비스, 로그인, DB 쿼리, 백업 트리거와 무관하다. Google MailApp으로 본인 한 명에게 한 번의 실행에서 최대 한 통을 보낸다. 선택적으로 독립적인 Healthchecks.io에 실행 신호를 보낸다. 외부 설정과 검증을 마치기 전에는 동작하지 않는다.

## 판단 기준

|경로|대상과 갱신|제약|
|---|---|---|
|[Render](https://render.com/docs/service-metrics#outbound-bandwidth)|[대역폭 API](https://api-docs.render.com/reference/get-bandwidth)에서 지정한 서비스별 직전 한 시간의 총량을 십진 바이트로 환산한다. 같은 시간과 하위 분류는 더하지 않는다. UTC 월 경계를 가정한다.|Hobby 보존 7일, 게시 지연 약 60분이다. 최근 24시간을 다시 계산한다. 초기 기준시각과 청구 집계 지연, 다른 서비스, 새 서비스와 정정으로 오차가 생긴다. [워크스페이스 Billing](https://render.com/docs/outbound-bandwidth)과 [기본 알림](https://render.com/docs/free#tracking-usage)을 유지한다.|
|Supabase|[구독](https://supabase.com/docs/reference/api/v2-get-organization-billing-subscription)의 실제 주기로 [조직 사용량](https://supabase.com/docs/reference/api/v2-get-organization-usage-meter)의 egress 중 uncached만 합산한다. 프로젝트 필터를 넣지 않는다.|Alpha 응답 형식과 권한은 변경될 수 있다. 완료된 UTC 시간까지만 조회한다. 주기가 정각에 시작하지 않으면 첫 시간의 이전 주기 일부까지 포함하는 보수적 상한으로 표시한다. 응답의 집계 구간이 같아도 데이터가 늦게 반영될 수 있다. [별도 캐시 한도](https://supabase.com/docs/guides/platform/manage-your-usage/egress)는 이 경보에 포함하지 않는다.|

- 한도는 각각 5 GB, 내부 목표는 4.5 GB다. 70·80·85·90·100%에서 주의·경고·긴급·위험·소진으로 올라간다. 최근 18~36시간 중 하루에 가장 가까운 구간으로 하루 145 MB 초과와 주기 말 소진을 예측한다. 1~18시간 내 가장 최근 비교점으로 단기 급증을 확인한다. 48시간 내 주기 중 소진 예상이면 긴급 이상이다.
- 같은 결과는 반복 통지하지 않는다. 새로운 사유와 단계 상승, 위험 완화, 주기 변경, 조회 복구를 알린다. 자료 누락 시 마지막 유효값을 보존하고 45분간 새로 읽지 못하면 장애를 알린다. 첫 집계 대기 시간은 예외다. 새로 들어온 자료가 실제로 최근 활동까지 반영했는지 API만으로 확인할 수 없다.
- Render에서 여러 서비스를 선택하면 일부 서비스가 시각별 값을 반환하지 않을 수 있다. 정상 응답의 단위와 서비스가 맞고 최소 한 곳의 최신 자료가 있을 때만 관측된 값을 합산한다. 누락을 0으로 확정하지 않는다. 부분 합계 전환과 해소를 알리고, 해당 상태가 이어지는 동안 요약에 누락 규모를 표시한다. 최근 24시간의 지연분은 다시 합산한다. 그 이전에 고정된 누락은 이번 주기 동안 남을 수 있다. 전체가 비거나 앞서 더했던 서비스의 누적분이 사라지면 조회 실패로 처리한다.
- 발송 실패 때에는 최근 알림을 저장해 재시도한다. 전송 성공과 대기열 삭제 사이에 중단되면 중복 메일이 가능하다. 장기 장애 시 최근 6개와 공급자별 최종 이벤트만 유지한다. 트리거 자체가 멈추거나 발송을 끝내지 못하면 별도 실행 신호가 끊긴다. 한 공급자의 API 장애는 별도 메일로 처리하며 다른 공급자의 점검은 계속한다.
- 급격한 사용 증가, 갱신 지연, 인증 만료, 무료 서비스의 장애와 실행 지연으로 사전 알림이 늦을 수 있다. 자동 과금 차단 기능은 없다. Render 결제 수단과 초과 사용 정책은 별도로 관리한다.

## 로컬 검증과 패키징

저장소 루트에서 Node.js 22 이상과 Python 3.11 이상을 사용한다. 메일과 관리 API 호출은 모의 객체로 대체한다.

```sh
python -B -m unittest discover -s ops/quota -v
node --test ops/quota/cloud/*.test.cjs
node ops/quota/cloud/replay.cjs
node ops/quota/cloud/bundle.cjs Code.gs
```

마지막 명령은 새 파일 경로만 받는다. 시험한 네 파일을 한 파일로 조립한다. 배포 파일에 키나 개인 설정을 추가하지 않는다. 31일 재생은 실제 두 판정기를 같은 합성 시계로 실행한다. PC 24시간 중단과 3.1 GB 단발 증가를 분리한다. 수신 지연과 스케줄 오차는 모형에 포함하지 않는다.

## 최초 연결

1. 본인 계정으로 [독립형 스크립트](https://script.google.com/home)를 만들고 기본 코드 전체를 생성한 파일로 대체한다. 편집 권한을 공유하거나 웹앱으로 배포하지 않는다. 저장소의 워크플로우는 검증만 수행한다.
2. [Render 전용 키](https://render.com/docs/api-keys)는 대상 워크스페이스에서 모든 선택을 지운 뒤 **Read resource logs, metrics, events, and export settings** 하나만 선택한다. 묶음 권한에는 로그 읽기도 있으나 코드는 대역폭만 조회한다. [Supabase 토큰](https://supabase.com/docs/guides/platform/personal-access-tokens)은 대상 조직 한 곳의 **Organization Billing And Invoices → Read only** 하나만 선택한다. 필요한 권한만 부여할 수 없거나 API가 거부되면 연결을 보류한다. 발급 시 만료일을 기록하고 만료 전에 교체한다.
3. 별도 [Healthchecks.io](https://healthchecks.io/docs/) 항목 한 개에 15분 주기와 30분 유예, 본인 메일만 지정한다. 기존 백업 항목과 주소를 공유하지 않는다. 외부로 나가는 내용은 호출 주소에 포함된 해당 항목의 UUID, 요청 시간과 송신 측 네트워크 정보다. 사용량이나 인증 헤더는 보내지 않는다.
4. **프로젝트 설정 → 스크립트 속성**에 아래 값을 등록한다. 소유자가 직접 입력한다. 최초 미리보기에서 비밀값 세 개를 해당 사용자의 속성으로 옮기고 스크립트 속성에서 지운다. [PropertiesService](https://developers.google.com/apps-script/guides/properties)는 전용 비밀 저장소 수준의 격리를 제공하지 않는다. 다른 편집자가 코드를 변경하면 값을 읽을 수 있다. 프로젝트와 실행 권한을 공유하지 않는다.

|이름|설정|
|---|---|
|ALERT_TO|본인 메일 주소 한 개|
|RENDER_IDS|허용한 서비스 ID를 쉼표로 연결한다. 공유 한도를 점검할 때는 대상 목록을 바꾸거나 서비스를 추가할 때마다 재검토한다.|
|RENDER_BASE_AT, RENDER_BASE_BYTES|월 시작 후 7일을 넘겼거나 장기 중단 시 필요하다. 최근 7일 내 마지막으로 반영된 시간의 종료 시각을 UTC 정각 ISO 문자열로, 그 시점까지 Billing 누적치를 십진 바이트 정수로 기록한다. 추정 시각과 반올림에 따른 오차를 적는다. 이 시각 이후부터 지정한 서비스만 더한다. 새 달에는 자동으로 월초부터 집계한다.|
|SUPABASE_ORG|대상 조직의 slug|
|RENDER_KEY, SUPABASE_TOKEN|각각 위의 읽기 키와 토큰|
|HEALTHCHECK_ID|전용 UUID 또는 해당 hc-ping.com HTTPS 주소. 독립 감시를 제외할 때에만 HEALTHCHECK_MODE를 disabled로 설정하고 ID를 생략한다.|

## 인수와 복구

1. 소유자가 `previewQuota`를 실행하고 외부 요청, 메일 발송, 트리거 관리 권한을 확인한다. 메일함 읽기 권한은 사용하지 않는다. 첫 실행과 오류 때에도 키가 사용자 속성으로 이동할 수 있다. 실행 기록에서 양쪽의 기간과 사용량을 같은 시각대의 Billing 및 Usage와 한 번 대조한다. 불일치가 설명되지 않거나 미확인이면 중단한다.
2. 30분 내 `startQuota`를 실행하면 미리보기 결과로 최초 시험 메일을 보낸다. 신호 전송에 성공하면 15분 예약 하나를 만든다. 시험 메일 수신과 전용 항목 정상 여부를 확인한다. PC·브라우저 없이 두 번 실행된 뒤 `quotaStatus`와 실행 내역에서 예약 한 개, 실행 시각과 새 관측을 확인한다. 그 전까지 기존 점검 예약을 유지한다.
3. `HTTP_401`, `HTTP_403`은 키·만료·권한을 확인한다. `RENDER_BASE_REQUIRED`는 초기값 갱신, `RENDER_GAP`은 대상과 시간 누락, `SUPABASE_PLAN` 및 `SUPABASE_USAGE`는 구독·단위·API 변경을 확인한다. 미발송 대기열은 같은 수신자와 범위에서 먼저 보내야 한다. `stopQuota`로 해당 예약만 정지한 뒤 설정을 수정하고 미리보기부터 다시 시작한다. 발송 중인 메일이나 과거 실행 이력은 취소되지 않는다.
4. 철수 시 전용 Healthchecks 항목을 일시 정지하고 `stopQuota` 후 예약이 없는지 확인한다. 전용 키 두 개를 폐기하고 소유자 전용 스크립트를 정리한다. 기존 대시보드 점검과 DB 복구 경보는 별개다.

[Apps Script 개인 계정 한도](https://developers.google.com/apps-script/guides/services/quotas) 기준 하루 96회, 서비스 3개와 Supabase 2회 및 실행 신호 1회라면 하루 약 576회 요청이다. 20,000회 URL 요청, 총 트리거 90분, 메일 수신자 100명 한도는 같은 계정의 다른 스크립트와 함께 점검한다. [Healthchecks 무료 범위](https://healthchecks.io/pricing/) 내에 항목 한 개가 남아 있어야 한다. 한도 변경 시 자동 유료 전환이나 추가 자원 생성은 하지 않는다.
