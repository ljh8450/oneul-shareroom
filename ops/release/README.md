# 운영 웹 자동 배포

Render의 기존 oneul-shareroom 웹은 GitHub main의 검사 통과 후 배포한다. 운영 Dockerfile의 입력과 이관 확인 파일에 변경이 있을 때 PR 검사와 같은 검사를 병합 커밋에서도 실행한다. 문서만 변경한 경우 이 워크플로의 push 검사는 실행하지 않는다. Render는 검사 결과가 없는 커밋을 자동 배포하지 않는다. [자동 배포 설정](https://render.com/docs/deploys#integrating-with-ci)

## DB 변경이 있는 경우

운영 앱의 자동 Flyway 실행은 꺼져 있다. `production-migrations.tree`는 운영에서 검증한 모든 이관 파일의 Git 트리 ID이다. 최초 기준은 V49이다. 웹 자동 배포 검사에는 운영 비밀번호가 필요하지 않으며, 현재 운영 DB를 직접 조회하거나 변경하지 않는다.

1. 기존 버전과의 동시 사용, 원본 보존과 복귀, [사본 전환 및 복원](../standby/cloud-sync.md)을 별도로 확인한다.
2. 승인된 운영 이관 절차로 스키마를 반영하고 이력, 런타임 권한과 복원 가능성을 검증한다.
3. 검증한 커밋에서 `git rev-parse HEAD:backend/src/main/resources/db/migration`으로 출력한 값을 확인 파일에 반영해 PR로 병합한다. 이관 작업이 끝나기 전에 확인 파일을 먼저 갱신하지 않는다.

검사가 실패하면 원인을 수정하고 다시 검사한다. 웹의 이전 빌드로 복귀해도 DB 이관과 새 쓰기 기록은 유지된다. 배포 후에는 Render 커밋과 live 상태, /actuator/health와 익명 API 거절, 실제 운영 화면을 점검한다.
