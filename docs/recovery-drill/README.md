# 장애 발생 후 사용자가 다시 저장하기까지

## 2026년 12월 14일 재검증

[합성 데이터 훈련 17개 관측 시각(UTC)](2026-12-14.txt) · 아래 재현 명령 8건과 Chrome 내보내기·삭제 흐름 1건을 두 번 실행했다. 최종 9건 모두 통과했다. 운영 DB와 사용자 파일은 사용하지 않았다.

- 한국 시간 04시 23분 08.528초의 쓰기는 복원됐고 08.789초의 후속 쓰기는 복원되지 않았다. 삭제·다운로드 회수 원장 재적용 후 12.906초에 탈퇴 전 세션의 계정·ZIP 조회 401, 새 팀장의 회수된 다운로드 404, 팀 첨부 200 및 바이트 일치를 확인했다. 12.939초에 새 팀장의 저장이 201로 완료됐다.
- 헬스가 200인 상태에서 회차 저장이 500을 반환했다. 사용자가 받은 요청 번호로 운영자가 사건을 조회했다. 최초 실패 약 1.31초 뒤 같은 사용자의 재저장이 201을 반환했다.
- 별도 실험에서 알림 대기열, 미발송 예약 1회 처리, 결과 불명 시 재발송 방지, AI 동의 철회 후 지연 응답 폐기, 세 번 장애와 두 번 정상 후 감시기 재시작을 확인했다.
- 이 시간은 격리 실험 관측값이다. 운영 백업 주기와 복구 소요 시간, 실제 경보 수신은 측정하지 않았다.

## 2026년 12월 7일 최초 훈련

2026년 12월 7일 격리된 PostgreSQL 17.12와 실제 Spring 서버, 모의 OIDC·AI·푸시 공급자로 8개 테스트를 실행했다. 아래 시각은 한국 시간이다. 시나리오별로 독립된 DB·서버를 사용했다. [UTC 관측 원문](timeline.txt)

| 시나리오 | 사용자·운영자가 본 결과 | 복구 관측 |
| --- | --- | --- |
| 회차 저장만 실패 | 05:23:44.342 헬스 200, 저장 500과 요청 번호. 44.997 운영자 전용 조회에서 같은 사건 확인 | 05:23:46.003 사용자 재저장 201. 실패 관측 후 1.66초 |
| 발송 정지·적체 | 05:23:41.379 사용자 공지 202. 41.438 운영자 목록에서 그 발송 ID가 QUEUED | 별도 복원 실험에서 05:23:56.863 미발송 예약 1개를 테스트 공급자가 1회 접수. 다른 발송 유형·독립 DB이므로 두 시각의 차이를 복구 시간으로 사용할 수 없다 |
| AI 제공자가 응답 대기 | 05:23:41.087 사용자 화면용 API와 운영 DB에서 RUNNING 확인 | 41.132 동의 철회 뒤 도착한 결과 폐기. 별도 실패 시나리오에서 같은 작업 ID로 재시도 후 REVIEW 확인 |
| 앱 중단 | 05:23:56.926 격리 서버를 종료하고 실제 HTTP 연결 실패 확인. 서비스 정지 중 앱 내 안내와 대시보드가 함께 중단된다 | 독립 감시기에서 세 번째 503을 관측하고, 정상 응답 두 번 뒤 재시작한 감시기가 탐지·복구 이벤트를 순서대로 반영했다. 간격을 압축한 제어 실험이다 |

## 백업에서 복원되는 마지막 쓰기

- 05:23:34.644에 확인한 팀은 복원 DB에 존재했다. 덤프 후 05:23:34.905에 확인한 팀은 없었다. 두 쓰기로 복구 경계를 확인했다. 운영 RPO와 백업 주기는 별도 측정 대상이다.
- 별도 DB에 pg_restore를 마친 후 삭제·다운로드 권한 회수 원장을 재적용했다. 두 번째 적용도 같은 결과였으며, 삭제 계정의 세션과 푸시 권한은 해제됐다. 기존 팀 자료와 다음 팀장 권한은 유지됐다.
- 05:23:36.894에 원장과 복구 경계를 확인했다. 복원 DB에 연결한 새 서버에서 생존 사용자의 기존 세션으로 새 팀을 생성해 05:23:39.416에 HTTP 201을 확인했다.
- 푸시는 발송 작업자가 멈춰 있었고 접수된 적이 없는 건을 별도 덤프로 검증했다. 전송 결과가 불명확한 공지는 자동 재전송하지 않는 회귀 테스트도 통과했다. 백업 이후 공급자가 이미 접수한 발송의 중복 방지에는 별도의 접수 이력 대조가 필요하다.

## 운영 검수에 남은 항목

| 대상 | 검수 화면과 기대 결과 | 상태 |
| --- | --- | --- |
| 실제 담당자 | 파일럿에서 보낸 시험 경보가 지정된 담당 채널에 도착하고 담당자가 해당 사건을 열 수 있다 | 미실행 |
| 실제 기기 | 동의한 계정의 대상 기기에서 시험 푸시가 한 번 표시된다 | 미실행 |
| AI 지연 | 운영 DB에서는 작업 ID와 상태만으로 대기 건을 식별했다. 운영자 발송 목록은 알림 건을 제공한다. AI 적체·최장 대기시간에 대한 전용 대시보드와 경보는 후속 범위다 | DB 확인 통과, 전용 대시보드 미제공 |

![요청 번호로 회차 저장 실패를 찾은 운영 화면](../meeting-failures/68-operator-lookup.png)

## 재현

backend에서 SHAREROOM_RECOVERY_DRILL=1을 설정하고 아래 테스트를 실행한다. Docker에서 Testcontainers를 사용할 수 있어야 한다. JUnit XML의 RECOVERY_DRILL 행에서 실행별 시각을 확인한다.

```powershell
$env:SHAREROOM_RECOVERY_DRILL='1'
.\gradlew.bat test --tests '*recoversKnownUnsentWorkFromAnIsolatedDump' --tests '*protectsDataArchivesAndReappliesErasureAndLinkRevocationAfterRestoringABackup' --tests '*meetingWriteFailureCanBeTracedAndRecoveredWithoutExposingOtherAccounts' --tests '*seesQueuedPushOnTheScopedOperatorDashboard' --tests '*aiRevocationDiscardsAProviderResponseAlreadyInFlight' --tests '*aiFailedJobKeepsOriginalAndRetriesWithSameId' --tests '*samplesAnUnavailableHttpServiceAndPersistsItsEventsAcrossMonitorRestart' --tests '*recordsUncertainNoticeDeliveryWithoutSendingAgain'
```
