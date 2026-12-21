# 경계 입력과 사용자 행동의 검증 위치

합성 시드 `20261221` · [실행 명령](checks.md) · [이슈별 상태](README.md). 각 행에는 최초 계획의 기대값과 실제 검증 위치를 연결했다. 파서 시험은 허용 여부까지만 판정한다. 외부 접수는 모의 결과이며 실기기 수신과 구분한다. HTTP 상태와 상태 변화를 함께 검증한 경우는 해당 통합 시험에서 대조할 수 있다.

## 시험 코드

- D · [BoundaryPersistenceTest](../../backend/src/test/java/com/oneul/shareroom/auth/BoundaryPersistenceTest.java)에서 B05·11·12·13·16·24를 PostgreSQL과 HTTP로 재검증한다. 회차·준비·자료 연결, 공지·수신자·발송 대기, 첨부, 요청 키와 AI 작업·호출 행을 거절 직전과 대조한다. 선택 수신자 1·99·100명과 팀 전체 102명(작성자 포함)의 실제 명단을 확인한다. 일반 첨부는 다운로드 원문 바이트까지 비교한다.
- A · [AdmissionAndBoundaryTest](../../backend/src/test/java/com/oneul/shareroom/auth/AdmissionAndBoundaryTest.java)
- O · [OidcSessionIntegrationTest](../../backend/src/test/java/com/oneul/shareroom/auth/OidcSessionIntegrationTest.java)
- M · [MeetingBoundaryTest](../../backend/src/test/java/com/oneul/shareroom/meeting/web/MeetingBoundaryTest.java)
- N · [NoticeBoundaryTest](../../backend/src/test/java/com/oneul/shareroom/notice/web/NoticeBoundaryTest.java)
- I · [AiReliabilityTest](../../backend/src/test/java/com/oneul/shareroom/ai/application/AiReliabilityTest.java)
- P · [ReminderWorkerIntegrationTest](../../backend/src/test/java/com/oneul/shareroom/push/infrastructure/ReminderWorkerIntegrationTest.java)
- S · [ServiceReliabilityTest](../../backend/src/test/java/com/oneul/shareroom/auth/ServiceReliabilityTest.java)
- F · [FailureCollectorDrillTest](../../backend/src/test/java/com/oneul/shareroom/auth/FailureCollectorDrillTest.java)
- R · [IsolatedRecovery](../../backend/src/test/java/com/oneul/shareroom/auth/IsolatedRecovery.java)
- V · [ReleaseCompatibilityTest](../../backend/src/test/java/com/oneul/shareroom/release/ReleaseCompatibilityTest.java)
- Z · [ArchiveDownloadIntegrationTest](../../backend/src/test/java/com/oneul/shareroom/account/web/ArchiveDownloadIntegrationTest.java)
- B · [BillingReliabilityTest](../../backend/src/test/java/com/oneul/shareroom/billing/application/BillingReliabilityTest.java)
- I에는 [입력 파서와 제안·마감 근거](../../backend/src/test/java/com/oneul/shareroom/ai/application/AiEvidenceTest.java)가 포함된다.
- P에는 [작업자와 스케줄러](delivery.md), Chrome에는 [기기 모의](devices.md), [플래너](../../scripts/planner-browser-smoke.mjs), [첨부 복구](../../scripts/attachment-recovery-smoke.mjs), [받아쓰기](../../scripts/voice-flow-smoke.mjs)가 포함된다.

## 경계 36개

| ID | 대상 | 입력 | 판정 기준 | 검증 위치 | 이슈 |
| --- | --- | --- | --- | --- | --- |
| B01 | 개인 제목 | 공백만, 1, 119, 120, 121 코드포인트 | 400, 허용, 허용, 허용, 400. 양끝 공백 제거 후 계산 | A | [#213](https://github.com/ljh8450/oneul-shareroom/issues/213) |
| B02 | 개인 메모 | 누락, null, 빈 문자열, 999, 1000, 1001 | 누락 400, null~1000 허용, 1001은 400. 공백도 센다 | A | [#213](https://github.com/ljh8450/oneul-shareroom/issues/213) |
| B03 | 약속 종료 | 시작을 초 정각으로 고정. 종료 없음, 동일, +999ns, +1µs | null 허용, 동일·999ns는 400, 1µs 허용. 마이크로초 절삭 | A | [#213](https://github.com/ljh8450/oneul-shareroom/issues/213) |
| B04 | 날짜 | 0000-01-01, 2027-02-29, 2028-02-29, 2028-03-01 | 앞 두 건 400, 뒤 두 건 유효. 날이 바뀌어도 날짜 전용 값 유지 | A | [#203](https://github.com/ljh8450/oneul-shareroom/issues/203) |
| B05 | 버전 파서 | 0, 1, 2147483647, 2147483648, 1.5, 문자열 1 | 양의 int 범위 정수만 형식 통과. 현재 버전 불일치는 별도 409 | M·D | [#213](https://github.com/ljh8450/oneul-shareroom/issues/213) |
| B06 | 할 일 목록 limit | 생략, 0, 1, 99, 100, 101 | 기본 20, 0·101은 400, 1~100 허용 | A | [#213](https://github.com/ljh8450/oneul-shareroom/issues/213) |
| B07 | 미계획 첫 페이지 | 0, 19, 20, 21, 41건. 생성 시각 동일. `/api/today?pagedUnplanned=true`와 `/api/today/unplanned` | 첫 페이지 최대 20, 21부터 다음 커서. 끝까지 합산 시 ID 누락·중복 0건. 기본 `/api/today`는 전체 집합과 대조 | A | [#213](https://github.com/ljh8450/oneul-shareroom/issues/213) |
| B08 | 루틴 템플릿 항목 | 0, 1, 39, 40, 41개 | 1~40 허용. 나머지 400, 이전 템플릿 유지 | A | [#213](https://github.com/ljh8450/oneul-shareroom/issues/213) |
| B09 | 팀 이름 | 공백만, 1, 79, 80, 81 코드포인트 | 1~80 허용. 나머지 400 | A | [#213](https://github.com/ljh8450/oneul-shareroom/issues/213) |
| B10 | 미사용 초대 유효 시간 | 발급 후 24시간 −1µs, 정각, +1µs | 직전만 수락, 정각부터 410. 매번 미사용 초대로 초기화 | O | [#203](https://github.com/ljh8450/oneul-shareroom/issues/203) |
| B11 | 회차 생성 준비 | 0, 1, 29, 30, 31개 | 0~30 허용. 31은 400, 회차·준비 부분 생성 없음 | M·D | [#213](https://github.com/ljh8450/oneul-shareroom/issues/213) |
| B12 | 마무리 요약 | 공백만, 1, 3999, 4000, 4001 코드포인트 | 1~4000 허용. 나머지 400, 기존 회차 유지 | M·D | [#213](https://github.com/ljh8450/oneul-shareroom/issues/213) |
| B13 | 연결할 자료 | 0, 29, 30, 31개와 중복 ID 2개 | 0~30개의 고유한 허용 자료만 승인. 개수 초과와 중복 400 | M·D | [#213](https://github.com/ljh8450/oneul-shareroom/issues/213) |
| B14 | 친구·팀 일반 채팅 | 공백만, 1, 1999, 2000, 2001 코드포인트 | 비공백 1~2000 허용. 거절 시 새 메시지·알림 없음 | A·O·Chrome | [#213](https://github.com/ljh8450/oneul-shareroom/issues/213) |
| B15 | 친구·팀 채팅 이력 | 29, 30, 31건 | 29·30건은 끝, 31건은 첫 30건과 이어지는 1건 | O | [#213](https://github.com/ljh8450/oneul-shareroom/issues/213) |
| B16 | 선택 공지 수신자 | SELECTED 0, 1, 99, 100, 101개, 중복 2개. TEAM 0, 1개 | 파서에서 선택은 고유 1~100, 팀 전체는 0만 허용. 수신자 ID를 실제 활성 명단과 대조 | N·D | [#213](https://github.com/ljh8450/oneul-shareroom/issues/213) |
| B17 | 공지 예약 시각 | null, 현재 −1µs, 정각, +1µs | null 즉시, 과거·정각 400, 미래 예약. 앱 시각 고정 | O | [#203](https://github.com/ljh8450/oneul-shareroom/issues/203) |
| B18 | 연속 응원 | 첫 성공 후 3초 −1µs, 정각, +1µs. 각각 새 키 | 같은 발신자·수신팀·대상일 때 직전 409, 정각부터 허용 | O | [#203](https://github.com/ljh8450/oneul-shareroom/issues/203) |
| B19 | 하트 반응 가능 기간 | 응원 발송 30일 −1µs, 정각, +1µs | 본인이 보내지 않은 접근 가능한 응원. 직전만 허용, 이후 404 | O | [#203](https://github.com/ljh8450/oneul-shareroom/issues/203) |
| B20 | 개인 발송 대상 | 활성 기기 한 대. 예정 −1µs, 예정, +1시간 −1µs, +1시간 | 대상 수 0, 1, 1, 0. 각 사례는 전송 이력 없음 | P | [#203](https://github.com/ljh8450/oneul-shareroom/issues/203) |
| B21 | 개인 발송 배치 | 모두 기한 내인 기기별 대상 19, 20, 21건 | 첫 조회 19, 20, 20. 21건은 첫 20건 처리 후 1건 잔여 | P | [#217](https://github.com/ljh8450/oneul-shareroom/issues/217) |
| B22 | 회차 선점 회수 | SENDING 진입 후 30초 −1µs, 정각, +1µs | 정각부터 새 선점 가능. 예전 토큰으로 확정 불가 | P | [#217](https://github.com/ljh8450/oneul-shareroom/issues/217) |
| B23 | 내보내기 유효 시간 | 24시간 −1µs, 정각, +1µs, 별도 사전 회수 | 직전만 유효, 정각부터 EXPIRED. 사전 회수는 REVOKED 우선 | O | [#227](https://github.com/ljh8450/oneul-shareroom/issues/227) |
| B24 | 일반 첨부 .txt | 0, 1, 10485759, 10485760, 10485761 B | 0은 400, 1~10 MiB는 유효한 본문 허용, 초과 413. 전체 요청 11 MiB 미만 유지 | M·D | [#213](https://github.com/ljh8450/oneul-shareroom/issues/213) |
| B25 | AI 직접 메모 | 유일 입력이 공백, 1, 11999, 12000, 12001 코드포인트 | 공백과 초과 400, 나머지 입력 검사 통과. 모의 공급자만 사용 | I·Chrome | [#209](https://github.com/ljh8450/oneul-shareroom/issues/209) |
| B26 | AI 미디어 data URL | 오디오 8000000, 이미지 6000000, 사진 4000000자 각각 N−1, N, N+1 | 접두사 포함 길이 검사에서 N까지 통과. 유형·Base64 검사와 분리해 단위 시험. 통합은 유효 인코딩으로 가능한 가장 가까운 양쪽 크기 | I | [#213](https://github.com/ljh8450/oneul-shareroom/issues/213) |
| B27 | AI 첨부 개수 | 11, 12, 13개, 중복 2개. 합계 10 MiB 이하 | 고유한 12개까지. 초과·중복은 400 | I | [#213](https://github.com/ljh8450/oneul-shareroom/issues/213) |
| B28 | AI 참조 파일 합계 | 10485759, 10485760, 10485761 B. 개별 파일은 한도 이내 | 앞 두 건 크기 통과, 마지막은 413. 두 개 이상 파일로 조합 | I | [#213](https://github.com/ljh8450/oneul-shareroom/issues/213) |
| B29 | AI 전송 한도 | 전체 허용량 30 고정. 사용 28, 29, 30회에서 각각 1회 시도 | 현재 원장은 앞 두 건만 성공, 사용 30회이면 외부 전송 없음. 음성 2단계 접수는 E07의 별도 제안 | I | [#206](https://github.com/ljh8450/oneul-shareroom/issues/206) |
| B30 | AI 실행 중 재선점 | 선점 후 3분 −1µs, 정각, +1µs | 3분까지 재선점 금지. 초과 시에도 미확인 전송은 자동 재시도 금지 | I | [#203](https://github.com/ljh8450/oneul-shareroom/issues/203) |
| B31 | AI 작업 조회 | 생성 30일 −1µs, 정각, +1µs | 직전만 소유자가 조회, 정각부터 조회 제외. 물리 삭제 시각과 분리 | I | [#227](https://github.com/ljh8450/oneul-shareroom/issues/227) |
| B32 | AI 제안 목록 | 29, 30, 31개. 모의 응답의 다른 필드는 유효 | 30개까지 항목 수 검사 통과, 초과는 결과 거절·자동 적용 없음 | I | [#207](https://github.com/ljh8450/oneul-shareroom/issues/207) |
| B33 | AI 작업 목록 | 같은 소유자·같은 범위 안의 최근 작업 49, 50, 51건 | 목록 49, 50, 50건. 과거 한 건의 상세 조회 가능 여부와 분리 | I | [#213](https://github.com/ljh8450/oneul-shareroom/issues/213) |
| B34 | 팀 대화 알림 기한 | 미열람·활성 기기. 발생 후 1일 −1µs, 정각, +1µs | 직전만 발송 후보. 알림함 30일 표시 범위와 분리 | P | [#210](https://github.com/ljh8450/oneul-shareroom/issues/210) |
| B35 | 상호작용 발송 시도 | 대기 시간 경과, attempts 2, 3, 4회 | 앞 두 건만 재선점 가능. 4회째 선점 후 종료는 E13에서 별도 대조 | P | [#211](https://github.com/ljh8450/oneul-shareroom/issues/211) |
| B36 | 화면·서버 길이 | 가 11999개 + 😀 1개. 코드포인트 12000, UTF-16 12001 | 코드포인트 12,000개까지 허용, 초과 시 입력 보존과 안내 | I·Chrome | [#209](https://github.com/ljh8450/oneul-shareroom/issues/209) |

## 사용자 행동과 장애 30개

| ID | 인수 | 시나리오 | 검증 범위 | 이슈 |
| --- | --- | --- | --- | --- |
| E01 | AT-02 | 소유자와 외부인 | O · Chrome 팀 생성과 동시 수락 | [#204](https://github.com/ljh8450/oneul-shareroom/issues/204) |
| E02 | AT-04 | 세션과 계정 교체 | O · Chrome 세션 만료·계정 교체. 만료 직후 모든 기기의 뒤로 가기 조합은 미실행 | [#204](https://github.com/ljh8450/oneul-shareroom/issues/204) |
| E03 | AT-08 | 저장 유실과 재진입 | O · finalize 충돌·롤백. 첨부와 할 일 응답 유실은 Chrome 재진입으로 대조 | [#216](https://github.com/ljh8450/oneul-shareroom/issues/216) |
| E04 | AT-10 | 같은 버전 두 기기 | O · 같은 버전 두 세션 경합과 Chrome 최신 메모 확인. 삭제 재시도 조합은 별도 | [#204](https://github.com/ljh8450/oneul-shareroom/issues/204) |
| E05 | AT-30 | 부분 저장 | A · 할 일 하나에 알림만 거절·재등록·반복. 의도적 동일 제목의 두 번째 작업은 다른 ID | [#216](https://github.com/ljh8450/oneul-shareroom/issues/216) |
| E06 | AT-17 | 자정 루틴 | O · 윤일 자정 −2초·정각·+2초 및 +120초. 두 세션과 작업자, SKIPPED 보존. [별도 JVM 재기동](clocks.md) 후 00시 02분에 최초 보충 확인 | [#203](https://github.com/ljh8450/oneul-shareroom/issues/203) |
| E07 | AT-33 | 음성 마지막 잔여량 | I · 음성 한도와 전사 재사용 | [#206](https://github.com/ljh8450/oneul-shareroom/issues/206) |
| E08 | AT-32 | 서로 다른 업무의 시각 | I · 원문 인용과 시간 대조 | [#207](https://github.com/ljh8450/oneul-shareroom/issues/207) |
| E09 | AT-32 | 첨부와 원문 지시 혼합 | I · 비신뢰 문장과 첨부·음성의 권한 분리 | [#207](https://github.com/ljh8450/oneul-shareroom/issues/207) |
| E10 | AT-33 | 전사 조회와 철회 | I · Chrome 401, 동의 철회와 503 후 재확인 | [#208](https://github.com/ljh8450/oneul-shareroom/issues/208) |
| E11 | AT-11 | 멤버 변경과 재가입 | I·O · 명단 변경과 준비 보존을 독립 시험. 과거 자료의 재가입 노출 정책은 후속 | [#220](https://github.com/ljh8450/oneul-shareroom/issues/220) |
| E12 | AT-13 | 기기별 다른 결과 | P · 공급자 모의 접수까지 검증. 실제 화면 표시는 미실행 | [#211](https://github.com/ljh8450/oneul-shareroom/issues/211) |
| E13 | AT-13 | 처리 중 종료 | P · 중단·만료 후 늦은 시도와 신규 선점 분리 | [#211](https://github.com/ljh8450/oneul-shareroom/issues/211) |
| E14 | AT-24 | 읽음 역순 | P·S · 늦은 읽음은 404, 현재 이벤트의 대기 유지 | [#210](https://github.com/ljh8450/oneul-shareroom/issues/210) |
| E15 | AT-30 | 친구 관계와 이관 | P·O · V47 미결 요청의 소급 발송과 V48 연결 해제 | [#210](https://github.com/ljh8450/oneul-shareroom/issues/210) |
| E16 | AT-37 | 다중 탭 통화 | Chrome · 가상 미디어와 타이머 중단. 두 휴대폰의 음성은 미실행 | [#221](https://github.com/ljh8450/oneul-shareroom/issues/221) |
| E17 | AT-26 | 실시간 구독 편중 | S · 분산·80% 집중, SSE와 시그널링. 실제 미디어 부하와 장치 이동은 미실행 | [#219](https://github.com/ljh8450/oneul-shareroom/issues/219) |
| E18 | AT-25 | 부분 장애 | F · 503 및 모의 버퍼 넘침, 스풀 재연결. 운영 로그 보존은 미검증 | [#212](https://github.com/ljh8450/oneul-shareroom/issues/212) |
| E19 | AT-28 | 백업 경계 | R · 복원 DB와 합성 외부 접수 대조. 운영 복구 목표 미확정 | [#226](https://github.com/ljh8450/oneul-shareroom/issues/226) |
| E20 | AT-29 | 정상 사용과 제한 | A · 두 서버와 계정 경계, 작업 원본과 유료 전송 0건. 실비 대사는 미실행 | [#214](https://github.com/ljh8450/oneul-shareroom/issues/214) |
| E21 | AT-33 | 기기 저장소 | Chrome · 저장 실패·복귀, 같은 계정과 다른 계정 분리 | [#222](https://github.com/ljh8450/oneul-shareroom/issues/222) |
| E22 | AT-28 | 정리와 재시도 | S · 보존 비용 비교와 삭제 롤백, 지연 재시도. 운영 보존 정책은 미확정 | [#227](https://github.com/ljh8450/oneul-shareroom/issues/227) |
| E23 | AT-34 | 이벤트 역순 | B · 지연과 역순 이벤트, 결제사 실거래 미실행 | [#224](https://github.com/ljh8450/oneul-shareroom/issues/224) |
| E24 | AT-12 | 배포 중 복귀 | V · SQL과 작업자 계약. 실제 두 앱 롤링 배포 미실행 | [#218](https://github.com/ljh8450/oneul-shareroom/issues/218) |
| E25 | AT-13 | 전송 지연과 복구 | P · 실제 스케줄러에 지연과 모의 결과 주입 | [#217](https://github.com/ljh8450/oneul-shareroom/issues/217) |
| E26 | AT-24 | 대화방 수 편중 | S · 대화방 수에 따른 바이트·순서·SQL 대조 | [#223](https://github.com/ljh8450/oneul-shareroom/issues/223) |
| E27 | AT-25 | 감시 누락 | 감시기 · 별도 커밋의 오프라인 검증. 당일 운영 알림 미실행 | [#201](https://github.com/ljh8450/oneul-shareroom/issues/201) |
| E28 | AT-28 | 자원 회수 | Z · 4개 ZIP 중 1개 취소. 수신 1바이트는 회수 불가, 이후 다운로드 거절과 임시 파일 0개 | [#215](https://github.com/ljh8450/oneul-shareroom/issues/215) |
| E29 | AT-10 | 커서와 동시 편집 | O · Chrome 최신 목록 21건 대조, ID당 하나 표시 | [#204](https://github.com/ljh8450/oneul-shareroom/issues/204) |
| E30 | AT-33 | 명시적 종료와 취소 | I · 명시적 취소·진행 중 철회·원본 삭제. 기기 밖으로 이미 전송된 바이트는 회수 불가 | [#220](https://github.com/ljh8450/oneul-shareroom/issues/220) |
