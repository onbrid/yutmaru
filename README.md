# 윷놀이 웹 서비스

개발 착수 문서는 [`docs/START_HERE.md`](docs/START_HERE.md), 전체 제품 명세와 단계별 통과 기준은 [`docs/윷놀이_Codex_개발인계서.md`](docs/윷놀이_Codex_개발인계서.md)를 참고합니다. DB 설계와 초기 DDL은 `docs/윷놀이_ERD.md`, `docs/윷놀이_DB_컬럼명세서.md`, `docs/V1__yut_initial_schema.sql`에 있습니다.

## 기술 구성

- 웹: Angular 21 / TypeScript / SVG 윷판. Node.js 20.19 이상(20.x), 22.12 이상(22.x), 또는 24.x.
- 서버와 판정: Java 17 / Spring Boot 4.2.0 / Maven. 판정 엔진은 DB와 Spring 웹 계층에서 분리합니다.
- 데이터 단계: Amazon RDS for MariaDB + MyBatis Spring Boot Starter 4.0.x + MariaDB Connector/J 4.0.x + Flyway `flyway-mysql` 모듈.
- 한 기기 경기는 REST로 구현하고, 온라인·TV 실시간 전달 단계에서 WebSocket을 추가합니다. 보드 그래픽은 SVG/CSS로 구현하며 별도 게임 엔진은 사용하지 않습니다.

DB 라이브러리는 RDS 연동 단계에서 추가합니다. 현재 로컬 판정 및 한 기기 경기는 RDS 정보 없이 개발·검증합니다.

버전 호환 기준: [Angular 버전 호환표](https://angular.dev/reference/versions), [Spring Boot 시스템 요구사항](https://docs.spring.io/spring-boot/system-requirements.html), [MyBatis Spring Boot Starter](https://mybatis.org/spring-boot-starter/mybatis-spring-boot-autoconfigure/), [MariaDB Connector/J](https://mariadb.com/docs/connectors/mariadb-connector-j/about-mariadb-connector-j), [Flyway MariaDB 지원](https://documentation.red-gate.com/flyway/reference/database-driver-reference/mariadb).

## 게임 모드

메인 랜딩 화면에서 **사람과 함께하는 팀전**, **컴퓨터와 대결**, **척사대회**를 선택합니다. 팀전과 컴퓨터 대결은 경기 준비 화면에서 팀·참가자와 윷말 수를 정한 뒤 윷판을 엽니다.

척사대회는 진행자가 대회를 만들고 참가 정원과 규칙을 정한 다음 참가 링크/QR을 공유합니다. 참가자는 각자 링크로 들어와 참가 신청을 하고, 정원이 차면 신청을 받지 않습니다. 진행자가 참가를 확정하고 1라운드를 시작하면 참가자는 대기 풀에서 대전을 신청하고 상대가 수락한 뒤 1:1 경기를 진행합니다. 3승을 얻은 참가자는 2라운드로 진출합니다. 진출 인원 목표 달성 또는 관리자의 종료 요청 뒤에는 이미 승인된 경기를 끝까지 반영하고, 이후 대진표 토너먼트와 부전승, 준결승, 1·2위전 및 3·4위전으로 최종 순위를 정합니다.

척사대회 화면과 기능의 검증 범위는 [척사대회 구현 계획서](docs/척사대회_구현계획서.md)를, DB 테이블 및 마이그레이션 기준은 [DB 컬럼 명세](docs/윷놀이_DB_컬럼명세서.md)를 참고하세요. 로컬 Docker 기본 `local` 프로필은 인메모리 저장을 사용하므로 서버를 재시작하거나 컨테이너를 재생성하면 진행 중인 대회와 경기 상태가 유지되지 않습니다.

## 외부 설정

DB와 OAuth 값은 `.env.example`의 이름을 기준으로 프로젝트 스크립트가 로컬 프로세스 환경에 주입합니다. 실제 비밀번호와 시크릿은 저장소 파일에 기록하지 마세요. 이 프로젝트는 테스트와 운영에서 하나의 MariaDB 스키마를 공유합니다. 앱의 일반 `db` 프로필 시작은 Flyway를 실행하지 않습니다. 스키마 변경은 명시적 Flyway 마이그레이션 명령으로만 적용하며, 현재 공유 RDS 전용 러너는 V1을 대상으로 지정해 이후 버전(V2 포함)을 적용하지 않습니다. 대상 스키마와 권한을 확인한 뒤 해당 명령을 사용해야 합니다.

## 실행 및 검수

저장소 루트의 `.env.example`은 외부 설정의 이름을 보여주는 템플릿입니다. 실제 값은 현재 서버에 DB/OAuth 연동을 구성하는 단계에서 환경변수로 주입합니다. 이 파일을 Spring이 자동으로 읽지는 않습니다.

### 로컬 Docker 실행

Docker Desktop을 실행한 뒤 저장소 루트에서 프런트엔드와 인메모리 Spring 서버를 빌드하고 시작합니다. RDS와 OAuth 키는 사용하지 않습니다.

```powershell
.\start-local-lan.ps1
docker compose ps
```

스크립트가 기본 경로가 있는 네트워크 어댑터의 IPv4 주소를 찾아 Docker 사이트를 시작하고, 이 주소를 모바일 초대 링크와 QR 코드에 사용합니다. PC와 모바일 기기를 같은 Wi-Fi/LAN에 연결한 뒤 스크립트가 출력한 주소로 PC에서 접속하세요. 다른 어댑터를 써야 하면 `-Address 192.168.0.61`처럼 지정하고, 포트는 `-Port 8089`로 바꿀 수 있습니다. 링크를 열 수 없다면 Windows 방화벽이 해당 포트를 허용하는지 확인하세요. 실행 스크립트는 방화벽 규칙을 수정하지 않습니다.

Mock 체험은 `http://localhost:8088/`, 서버 API 경기는 `http://localhost:8088/?api=server`에서도 열 수 있습니다. 초대용 LAN 주소를 전달하려면 `docker compose up` 대신 위 스크립트로 시작해야 합니다. `docker compose logs -f`로 로그를 보고 `docker compose down`으로 종료합니다. `.dockerignore`에서 `.env`, 인증서/키 파일 및 빌드 산출물을 제외합니다.

```powershell
# 서버 판정 및 API 테스트
cd server
mvn test
```

터미널 1에서 Spring API 서버를 실행합니다.

```powershell
cd server
mvn spring-boot:run
```

터미널 2에서 Angular 개발 서버를 실행합니다. 기본 접속은 Mock 모드이며, 서버 연동 검수는 안내 URL을 사용합니다. Angular 개발 서버는 `/api` 요청을 `http://localhost:8080`으로 전달합니다.

```powershell
cd frontend
npm ci
npm start
```

브라우저에서 `http://localhost:4200/`을 열면 Mock 모드, `http://localhost:4200/?api=server`를 열면 같은 개발 서버 포트를 통해 Spring API에 연결됩니다. RDS 적용, OAuth 로그인, 온라인 동기화와 실기기 검수는 각각 필요한 접속 정보와 테스트 환경이 준비된 뒤 수행합니다.

### A12 브라우저 종단 검수

Spring API와 Angular 개발 서버를 각각 실행한 상태에서 새 터미널을 열고 아래 명령을 실행합니다. 검수기는 설치된 Chrome/Chromium/Edge를 별도 임시 프로필로 실행하고, 서버 모드 화면의 팀 설정·던지기·결과·이동 컨트롤을 클릭해 두 팀에 말 2개인 경기를 끝까지 진행합니다. 승자 패널, 승리 팀 `2 / 2 완주`, 두 팀의 진행률 표시를 확인한 뒤 임시 브라우저 프로필을 정리합니다. API를 직접 호출해 경기를 시뮬레이션하지 않습니다.

```powershell
cd frontend
npm run test:e2e:a12
```

필수 조건: Java/Spring API `http://localhost:8080`, Angular dev server `http://localhost:4200`, 설치된 Chromium 계열 브라우저, Node.js 22.12 이상(내장 WebSocket 지원). 서버는 검수기가 자동 실행하지 않습니다. 포트가 다르면 `A12_ANGULAR_URL` 및 `A12_API_URL`로 주소를 바꿀 수 있고, 브라우저 실행 파일을 자동으로 찾지 못하면 `CHROME_PATH`를 지정합니다. 필수 서버에 연결되지 않거나 경기 화면에서 오류가 나면 원인과 화면 상태를 출력하며 비정상 종료합니다.

2026-11-24 검수 결과: 서버 자동 테스트 10건 통과(16개 윷 조합, 145개 이동표, 2팀 경기 완료 포함), Angular 21 production build 통과. 이 Codex Windows 셸에서는 Maven/Node shim이 `cmd.exe` 실행을 거부해 설치된 Java 17·Maven Java launcher와 Node 22.12 Angular CLI 직접 실행으로 검수했습니다.

## 외부 모바일 참가

셀룰러 데이터망으로 접속하려면 `.env`의 `YUTMARU_PUBLIC_BASE_URL`에 외부에서 접근 가능한 공인 IP 또는 도메인을 지정합니다. 방화벽과 라우터에서 `YUTMARU_WEB_PORT`를 PC의 같은 포트로 전달하고, ISP가 포트를 차단하지 않는지도 확인해야 합니다. HTTPS는 TLS를 처리하는 역방향 프록시를 통해 프런트엔드에 연결한 뒤 `https://도메인`을 지정하세요. QR은 이 주소의 동일 출처 `/api`를 사용하므로 별도 모바일 API 주소나 CORS 설정은 필요하지 않습니다. 공인 주소 설정만으로 외부 라우팅과 방화벽이 자동 구성되지는 않습니다.
