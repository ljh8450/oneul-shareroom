# 팀 구독 인수와 결제 대조

## 판매 조건

월간 팀 플랜은 전체 회차 조회, 팀 자료 검색, 버전 및 변경 이력을 제공한다. 사용 지표 동의는 팀의 기존 설정을 따른다. 월 14,900원은 코호트에 제안한 금액이며 Stripe는 이번 연동에 사용한 공급자다. 운영 인수 시 수납 담당자가 팀별 첫 수납일·금액, 다음 달 갱신일·금액, 결제 결정권자가 합의한 범위·가격·공급자를 현장 기록표에 연결한다. 저장소에서 확인한 실제 구매 및 갱신 증빙은 아직 없다.

## Stripe 테스트 계정 설정

1. 테스트 계정에서 원화 월 정액 Price 한 개를 만들고 Customer Portal에서 결제수단 변경과 구독 취소를 허용한다. 한 팀에 한 요금과 수량 1을 사용한다. 이 계약에는 할인, 세금 가산, 중도 요금제 변경 및 일할 청구가 없다.
2. 검증 서버에 `SHAREROOM_PUBLIC_ORIGIN`, `SHAREROOM_STRIPE_KEY`, `SHAREROOM_STRIPE_WEBHOOK_SECRET`, `SHAREROOM_STRIPE_PRICE`를 설정한다. `SHAREROOM_STRIPE_MODE`의 기본값은 `test`, `SHAREROOM_BILLING_AMOUNT_KRW`의 기본값은 `14900`이다. 공급자 설정이 없으면 신청 가능한 플랜 목록이 비어 있다. 모드별 DB를 분리하고 운영 전환은 수납·갱신 및 합의 근거를 확인한 뒤 진행한다.
3. HTTPS의 `POST /api/billing/events`에 API 버전 `2024-06-20`의 원본 스냅샷 이벤트를 연결한다. `invoice.paid`, `invoice.payment_failed`, `checkout.session.expired`, `customer.subscription.updated`, `customer.subscription.deleted`를 구독한다. 서버는 `Stripe-Signature`와 원문, 주문에 고정한 팀·가격 및 모드를 대조한다. [Stripe Checkout](https://docs.stripe.com/api/checkout/sessions/create) · [청구서 객체](https://docs.stripe.com/api/invoices/object?api-version=2024-06-20) · [서명과 재전송](https://docs.stripe.com/events/manage-webhook-endpoints)
4. 테스트 팀장이 팀 화면에서 결제를 시작하고 테스트 결제수단으로 완료한다. 팀으로 돌아와 구독 상태와 이용 범위를 확인한다. 테스트 계정에서 다음 청구 실패와 재결제 성공을 만들어 기간과 상태를 확인한다. 포털에서 취소를 예약하고 실제 종료 이벤트까지 확인한다. 결제된 기간까지 이용할 수 있고 기간 종료 뒤 무료 범위가 적용된다. 다른 팀·일반 멤버 계정에서도 접근을 확인한다.
5. 같은 승인 이벤트를 다시 전송해 결제 이력과 권한 변경 건수를 확인한다. 지급 실패로 HTTP 5xx가 나온 경우 DB 상태를 복구한 뒤 공급자 대시보드에서 동일 이벤트를 재전송한다. 잘못된 서명은 401, 주문과 일치하지 않는 팀·플랜·금액은 400이다. 무관한 이벤트나 이미 처리한 전송에는 204를 반환한다.

## 운영 대조

팀장은 팀 구독 화면에서 최근 이벤트 30건을 볼 수 있다. 운영자는 Stripe 이벤트의 청구서·구독 ID와 아래 조회의 `provider_object`, `event_id`를 대조한다. 같은 이벤트의 기록과 권한 변경은 한 트랜잭션으로 저장된다. 공급자에는 성공 청구가 있고 DB에는 해당 이벤트가 없으면 공급자의 전송 응답과 재전송 결과를 확인한다.

```sql
SELECT o.team_id, o.plan_key, o.currency, o.amount_minor, o.status,
       o.paid_until, e.event_id, e.kind, e.provider_object, e.outcome,
       e.occurred_at, c.before_state, c.after_state,
       effective.plan AS effective_plan, effective.valid_until
FROM billing_orders o
JOIN effective_team_entitlements effective ON effective.team_id = o.team_id
LEFT JOIN billing_events e ON e.order_id = o.id
LEFT JOIN team_entitlement_changes c ON c.billing_event_id = e.event_id
WHERE o.team_id = :team_id
ORDER BY e.occurred_at DESC, e.received_at DESC;
```

## 2026년 12월 14일 테스트 인수

테스트 통화는 KRW, 월 14,900원, 수량 1이다. 실제 수납이나 판매 개시는 하지 않았다. 테스트 식별자, 개인 정보, 키, 결제 URL과 서명 원문은 이 문서와 캡처에서 제외한다.

| 환경 | 실행과 관측 |
| --- | --- |
| Stripe 임시 샌드박스 | 테스트 Checkout에서 가상 카드로 결제했다. 세션 complete, paid, 구독 active, 청구서 14,900원, 팀·주문·가격이 일치했다. 복귀 주소는 로컬 QA 페이지였다. |
| Stripe 정기 청구 | 별도 합성 구독의 짧은 체험 기간 종료 후 subscription_cycle 청구서를 확정했다. 테스트 거절 후 open, 미납 14,900원, 같은 청구서 재결제 후 paid, 잔액 0원이었다. invoice.payment_failed와 invoice.paid를 확인했다. |
| Stripe 구독 관리 | 포털 세션 생성과 API 취소 예약 후 종료를 확인했다. 테스트 구독 세 건 모두 canceled, 사용하지 않은 세션 expired, 별도 실험의 일할 조정과 미사용 청구는 void 처리했다. 테스트 시계 생성 권한이 없어 한 달 경과를 재현하지 않았다. |
| 격리 Spring·PostgreSQL·Chrome | 모의 공급자와 로컬 서명 이벤트로 일반 멤버 거절, 중복·역순 전송, 서명·버전·모드·금액 오류, 저장 실패 후 재전송, 취소 뒤 이용 기간 보존을 확인했다. 만료 뒤 운영자 역할로 수동 갱신하고 팀장 화면과 한국 시각을 대조했다. |

재현할 때 팀 브라우저 테스트에서 SHAREROOM_BILLING_BROWSER_SMOKE와 SHAREROOM_ENTITLEMENTS_BROWSER_SMOKE를 1로 설정한다. 샌드박스는 [Stripe 공식 테스트 결제수단](https://docs.stripe.com/testing)과 [체험 기간](https://docs.stripe.com/billing/subscriptions/trials)을 사용한다.

운영 연결은 보류한다. 이 샌드박스의 기본 이벤트 버전은 2026-11-18.endive였다. 2024-06-20으로 조회한 청구서와 구독의 필드를 확인했지만 API 조회 버전을 바꾸어도 이벤트 버전은 따로 설정해야 한다. 위 3번대로 [웹훅 목적지](https://docs.stripe.com/webhooks)를 고정하고 Stripe가 서명한 이벤트가 검증 서버에 직접 도착해 권한까지 연결되는 과정은 별도 인수 대상이다. 한국 사업자의 실제 수납 가능 여부와 판매 조건도 별도로 확인한다.
