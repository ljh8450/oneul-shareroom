# AI 공급자 비밀 파일 연결

서버 시작 시 SHAREROOM_AI_API_KEY_FILE에 지정한 절대 경로에서 한 줄의 자격 증명을 읽는다. Render Secret Files를 사용할 경우 파일 이름을 oneul-openai로 설정하고 환경 변수에는 /etc/secrets/oneul-openai 경로만 쓴다. 앱 소스, 빌드 인자, 브라우저 설정, CI 로그에는 키를 넣지 않는다.

1. 전용 프로젝트에서 서버용 서비스 계정을 만든 뒤 프로젝트 API Keys에서 생성과 전사에 필요한 권한을 확인한다. [프로젝트 관리](https://help.openai.com/en/articles/9186755-managing-projects-in-the-api-platform)
2. 격리 서버만 읽을 수 있는 저장소에 키를 주입한다. 파일은 최대 4096바이트이며 내부 공백이나 여러 줄을 허용하지 않는다. 파일을 교체한 뒤 서버를 재시작한다.
3. 합성 메모와 음성만 사용해 초안 검토 및 전사를 확인한다. 같은 UTC 구간에 지정한 프로젝트에 기록되는지 확인한다. [사용량 대조](https://help.openai.com/en/articles/10478918-reviewing-api-usage-and-costs)
4. 파일 경로가 지정된 경우 읽기 실패나 빈 파일이면 호출을 중단한다. 401과 403은 공급자 응답 본문을 버리고 설정 오류로 처리한다. 권한을 복구하고 같은 작업 다시 시도를 선택한다.
5. 운영 전환 전 기존 환경 변수 방식은 파일 경로가 비어 있을 때만 사용한다. 전환 시 기존 키를 환경 변수에서 제외하고 직전 정상 비밀은 복구용 보관소에 유지한다. 문제가 생기면 이전 파일과 서버 버전을 복원하고 다시 확인한다. 기존 키 폐기는 사용처와 소유자를 확인한 뒤 별도로 결정한다.

## 합성값으로 배포 전 점검

실제 자격 증명이 없는 격리 환경에서만 SHAREROOM_AI_API_KEY에 oneul-synthetic-131-no-credential을 설정한다. 프론트에서 npm run build -- --sourcemap, Android에서 assembleDebug, 루트에서 docker build -t oneul-qa . 및 docker save -o image.tar oneul-qa를 실행한다. 빌드와 서버의 표준 출력 및 오류는 별도 파일에 모은다.

    python scripts/check-ai-artifacts.py frontend/dist android/build/outputs/apk/debug/ShareroomAndroid-debug.apk image.tar docker.log android.log run.log

직접 만든 단일 이미지와 신뢰하는 파일만 검사한다. 검사기 자체를 입력하면 종료 코드 1이어야 한다. 합성값과 모의 오류 문자열의 노출 여부만 판별한다. AI 브라우저 검증은 격리한 Chrome에서 요청, 설정 오류 응답, 서비스 워커의 Cache Storage가 비어 있는지 확인한다.

운영에서는 Render의 빌드와 실행 단계별 비밀 접근 범위, 배포 권한, 서버 프로세스 계정을 확인한다. 빌드에서 비밀에 접근할 수 있으면 전환을 보류한다. 이전 설정으로 복구한 후에는 헬스 체크와 합성 요청의 성공을 모두 확인한다. 시간대와 프로젝트별 사용량, 폐기 승인자와 무효화 여부만 기록한다.
