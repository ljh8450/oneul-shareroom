# 검색 유입과 서비스 성과

[공개 소개](https://oneul-shareroom-guide.dev-miniberry.workers.dev/) · [하루 계획](https://oneul-shareroom-guide.dev-miniberry.workers.dev/daily) · [스터디](https://oneul-shareroom-guide.dev-miniberry.workers.dev/study) · [앱](https://oneul-shareroom.onrender.com/) · [마스터 화면](https://oneul-shareroom.onrender.com/operations)

## 공개 문서

소개와 가이드의 원본은 frontend/public에 있다. 저장소 루트에서 Node 24로 `node scripts/build-public-site.mjs`를 실행하면 public-site에 소개·가이드·아이콘·스타일·유입 분류와 운영 도메인 전용 분석 스크립트, 404·robots·sitemap만 만든다. 별도 미리보기 주소는 첫 인수로 지정한다. Cloudflare Workers 정적 자산 프로젝트에만 `wrangler deploy --config ops/public-site/wrangler.jsonc`로 배포한다. 감시 작업자와 별개다. 미리보기 전용 주소를 운영 대표 URL로 배포하지 않는다.

배포 후 /, /daily, /study는 200, 미등록 주소는 404이며 JavaScript 없이 제목·설명·기능·시작 링크가 있어야 한다. 공개 URL과 canonical, og:url, 구조화 데이터 URL, [사이트맵](https://oneul-shareroom-guide.dev-miniberry.workers.dev/sitemap.xml)을 대조한다. 공개 문서 robots는 전체 수집을 허용한다. 앱의 팀과 개인 경로는 HTTP noindex와 기존 데이터 접근 제어를 사용한다. 앱에 복제된 가이드는 소개 사이트의 URL이 대표 주소이다.

Google Search Console URL 접두어 속성과 Bing, 네이버 소유 확인 후 공개 사이트맵을 제출한다. Google과 AI 검색 노출 시점은 검색엔진이 결정한다. 사이트맵은 공개 URL만 포함한다.

## 지표 정의

마스터가 서비스 운영 → 서비스 성과에서 확인한다. /api/operator/performance?days=7 은 오늘·7일·30일 중 일별 수치, 가입 전환과 유입 조회 범위만 바꾼다. 앱 서버의 한국 날짜 기준으로 오늘은 잠정치다. 초기 30일에는 도입 후 표본만 보여 준다.

* DAU·WAU·MAU는 각각 오늘, 오늘 포함 최근 7일과 30일의 중복 없는 계정 수다. 일정·할 일 생성과 수정, 오늘 할 일 상태 변경, 회고 저장, 준비 담기, 회차 마무리 성공만 집계한다. 로그인·조회·오류와 생성 요청의 기존 결과 재전송은 제외한다. 7일 중 2일 이상 쓴 계정도 별도 표시한다. 팀별 합의에 따른 기존 사용 사건이나 계정별 행동 내역은 반환하지 않는다.
* 유입은 홈·오늘·초대에 대한 성공한 브라우저 문서 요청 건수다. 새로고침과 비회원 방문을 포함한다. 로그인 복귀, 대표적인 로봇, DNT·GPC 요청을 제외한다. Sec-Fetch-Dest가 없는 클라이언트는 집계되지 않는다. 초대, 허용된 utm_source, 이전 호스트 순으로 분류한다. 캠페인 표시는 조작할 수 있고 누락된 출처는 직접 방문에 포함된다. 공개 가이드만 읽고 떠난 경우, 검색 노출, 검색어, AI 답변 인용, 고유 방문자나 가입 전환율은 이 수치로 추정하지 않는다.
* 가입 전환율은 선택 기간 비로그인 앱 진입 세션 중 30분 안에 Google 로그인으로 새 계정을 만든 비율이다. 새로고침하면 기존 30분 구간을 유지한다. 기존 회원 로그인은 분모에만 포함하고, 자정을 넘긴 가입은 진입일에 반영한다. 로그인이 끝나면 세션에서 시각을 지운다. 쿠키 차단, 다른 브라우저, 직접 OAuth 진입은 연결되지 않을 수 있다.
* 리텐션은 서울 기준 어제까지 28일 중 가입 후 정확히 1·7·30일째를 맞은 가입자 중 해당 날짜에 주요 활동을 한 계정 비율이다. 각 행은 가입일 범위가 다르다. 활동 수집 시작 전 가입과 탈퇴 계정은 제외한다. 첫 관찰일이 끝나지 않으면 관찰 중, 완료된 구간의 가입자가 0명이면 대상 없음으로 표시한다.
* GA4는 공개 가이드에서 선택 동의한 경우에만 page_view와 planner_start를 기록한다. 유입 분류를 사용하고 앱에는 Google 태그를 싣지 않는다. 시작 클릭은 실제 가입과 다르다. 마스터 화면 링크는 GA4 속성에 접근 권한이 있어야 열린다. 가이드 하단에서 거부하거나 철회할 수 있다.
* 분석 테이블은 계정별 활동일, 채널별 유입과 일별 세션·가입 합계만 기록한다. 원문, URL, IP를 보관하지 않는다. 계정을 삭제하면 활동일도 삭제한다. 매시간 17분에 30일 범위 이전 기록을 지운다. 집계 실패는 서비스 저장에 영향을 주지 않는다. 현재 인스턴스에서 발생한 마지막 수집 오류는 재기동 전까지 표시한다.
* V41은 V40 다음에 적용한다. V40 앱으로 되돌려도 집계 테이블은 유지한다. Flyway 버전은 정수 변환 없이 installed_rank 순서로 확인한다.
* V39는 기존 업무 테이블에 열을 추가하지 않는다. 복구 시 이전 앱을 재배포하고 V39 데이터는 유지한다. 기존 Flyway에서 미래 버전을 허용하는 설정인지 사전 확인한다. 정적 자산은 직전 정상 버전의 원본으로 재생성해 재배포한다.

## 유입 경로별 성과

[검은망고용 앱 링크](https://oneul-shareroom.onrender.com/?utm_source=blackmango&utm_medium=referral&utm_campaign=open_beta)를 사용한다. 공개 가이드에 같은 쿼리를 붙여도 경로 분류가 유지된다. 출처가 전달된 mangomarket.ai.kr 하위 도메인도 분류한다. 검은망고로 데이터를 보내지 않는다. 외부 캠페인 표시는 임의로 작성할 수 있으므로 정산 근거로 쓰지 않는다.

* V42 이후에 기록한 채널별 고유 브라우저 수와 비로그인 세션 수, 신규 가입 수를 오늘·7일·30일 단위로 조회한다. 가입 전환율의 분모는 기존 30분 비로그인 세션이다. 첫 진입 경로는 같은 세션에서 고정하며 자정을 넘겨 가입한 경우 진입일에 반영한다. 채널별 방문은 로그인 상태와 무관하며 여러 경로를 방문하면 각 경로에서 한 번씩 센다. 쿠키 차단·삭제, 다른 기기와 브라우저는 중복 측정될 수 있다.
* 임의의 방문 쿠키 sr_visitor는 앱 호스트 전용으로 30일간 유지한다. 서버는 해시와 채널, 날짜만 30일분 저장한다. 사용자가 DNT 또는 GPC로 추적을 거부하면 쿠키를 발급하거나 방문과 가입 경로를 집계하지 않는다. 방문 해시를 계정에 연결하지 않는다.
* 가입 경로별 리텐션은 가입한 실제 서울 날짜 기준이다. 동일한 4주 관찰 구간을 유지하며 계정별 가입일과 경로는 가입일 포함 최대 59일분 보관한다. 탈퇴하면 경로 매핑을 즉시 삭제한다. 가입자 합계는 익명 집계로 유지한다. 경로 파악이 불가능한 가입은 경로별 리텐션에서 제외한다.
* V41에서는 BLACKMANGO 분류를 읽을 수 없다. 롤백이 필요하면 채널 열거형에 BLACKMANGO를 포함한 호환 버전을 사용한다. 별도 DB 삭제나 과거 채널 재분류는 하지 않는다.

## 검증

백엔드에서 Gradle test의 PerformanceTrackingTest, ServiceRolesIntegrationTest, ShareroomApplicationTest, OidcSessionIntegrationTest의 plansManualTasks 및 countsSignup, linksRepeatedSignIns, ApiTrafficTest와 OperatorOverviewTest를 실행한다. PostgreSQL 17 테스트 컨테이너가 필요하다. 프런트엔드 빌드 후 저장소 루트에서 `node scripts/performance-smoke.mjs <playwright-core의 index.mjs 절대경로> <결과 경로>`로 합성 계정 권한, 기간 변경, 오류 후 재시도, 모바일 폭과 ChatGPT 유입 전달을 점검한다. 공개 사이트를 빌드한 뒤 같은 인수로 scripts/guide-analytics-smoke.mjs를 실행해 외부 전송 없이 동의·철회와 이벤트를 확인한다.
