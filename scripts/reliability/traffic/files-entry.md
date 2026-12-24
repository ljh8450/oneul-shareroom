# 오늘·회의 첫 화면의 첨부 목록 조회

[#291](https://github.com/ljh8450/oneul-shareroom/issues/291) · [100명 HTTP 재생 조건](session-wire.md)

첨부 패널과 AI 패널이 같은 화면에서 동시에 요청한 첫 페이지를 [한 번만 조회한다](../../../frontend/src/features/meeting/attachmentEntry.ts). 계정, 팀, 회차, 멤버십 또는 작업 화면 갱신 시 [새 조회 함수를 만든다](../../../frontend/src/features/meeting/useFileEntry.ts). 한 패널이 닫혀도 다른 쪽 조회는 계속한다. 둘 다 취소하면 전송도 중단한다. 다음 페이지, 새로고침, 재시도, 나중에 열린 패널에는 새 요청을 보낸다. 파일명과 내용을 별도로 저장하지 않는다.

## 로컬 검증

2026년 12월 25일 KST에 Windows Chrome에서 배포용 번들을 1280×850으로 열었다. 모든 HTTP 요청을 가로채 합성 응답을 돌려줬다. 기준 번들은 `1416221`이며 `5d816db`와 프런트엔드 소스가 동일하다.

| 화면 | 기존 첫 목록 GET | 변경 후 첫 목록 GET | 후속 동작 확인 |
| --- | ---: | ---: | --- |
| 오늘 | 2 | 1 | 다음 페이지, 철회, 업로드 뒤 각각 1회 조회. DELETE·POST 각각 1회 |
| 회의 | 2 | 1 | 403 응답 뒤 두 패널에서 파일명 제거. 권한 복귀 뒤 1회 재조회 |

503 뒤 다시 시도해 두 패널에서 목록 복원과 오류 제거를 확인했다. 앞 계정의 응답을 지연한 채 계정을 바꿔 새 계정 파일만 표시되는지 확인했다. 응답 대기 중 화면을 390px로 줄이면 첨부 패널은 그대로 응답을 받고, 다시 넓히면 AI 패널이 한 번 새로 조회했다. 브라우저 5개 시나리오와 Node 단위 시험 5개가 모두 통과했다.

같은 두 패널을 동시에 여는 100명이라면 해당 목록 요청을 200회에서 100회로 줄인다. 이 수치는 요청 건수 기준이다. 전체 화면 지연, DB 전송량과 월 한도는 별도 측정이 필요하다.

## 재현

Node 24와 Chrome, Playwright Core가 필요하다. 기준·변경 두 작업 트리의 `frontend`에서 각각 잠금 파일로 의존성을 설치하고 `npm run build`를 실행한다. 아래 명령은 변경 트리의 루트에서 실행한다. 기준 경로와 Playwright Core 경로는 설치 위치에 맞춘다.

```powershell
$env:SHAREROOM_PLAYWRIGHT_MODULE = '../issue-07-browser/node_modules/playwright-core/index.mjs'
node --test scripts/reliability/traffic/files-entry.test.mjs
node scripts/reliability/traffic/files-entry-smoke.mjs ../burst-capacity/frontend/dist --previous
node scripts/reliability/traffic/files-entry-smoke.mjs frontend/dist
```
