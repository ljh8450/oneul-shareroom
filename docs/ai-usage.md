# AI 호출 집계 대조

운영 → AI 호출 통계에서 서울 날짜를 선택한다. 화면의 시작 시각을 포함하고 종료 시각을 제외한 UTC 구간을 공급자의 같은 프로젝트와 대조한다. 자정이 지나 완료되어도 호출 예약 시각으로 집계한다. UTC 하루 단위만 제공될 때는 서울 하루와 경계가 다르므로 동일 기간으로 합산하기 전에는 차이를 오류로 판정하지 않는다.

- 시도는 기존 일일 한도 차감 단위다. 전사에 이어 초안을 만들면 두 건이다. 한도 차단과 호출 전 동의 철회는 세지 않는다.
- 성공은 공급자 JSON 응답을 수신한 횟수다. 초안의 스키마 검증이나 사용자의 적용 여부는 별도다. 전송·응답 실패는 실패로, 종료 상태를 기록하지 못한 건은 결과 미확인으로 남는다.
- [생성](https://developers.openai.com/api/reference/resources/chat/subresources/completions/methods/create)의 입력·출력 토큰, [전사](https://developers.openai.com/api/reference/resources/audio/subresources/transcriptions/methods/create)의 토큰 또는 초 단위를 응답에 포함된 범위에서 더한다. 누락은 0으로 환산하지 않는다. 미제공 횟수는 세 값이 모두 비어 있는 호출이다. V32 이전에는 상세 기록이 없어 기존 횟수만 보인다.
- [공급자 사용량과 비용](https://help.openai.com/en/articles/10478918-reviewing-api-usage-and-costs)은 별도로 조회한다. UTC 구간, 모델, 호출 종류, 공급자 갱신 시각과 금액을 함께 기록한다. 전송 오류와 집계 지연은 시간차를 두고 재조회한다. 운영 화면에는 실제 청구액을 추정해 표시하지 않는다.

원장에는 계정, 작업 원문, 음성, API 키와 공급자 응답 본문을 저장하지 않는다. 마스터와 통계 열람자만 집계에 접근한다.
