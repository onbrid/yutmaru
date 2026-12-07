# 윷놀이 DB 설계 · Amazon RDS for MariaDB

개발 인계 개정 4판 · 기본 스키마 V1 + 인증 세션 V2 · 2026-11-23 · 구현 기술 기준 보완 2026-11-28

## 구현 연결 기준

서버 기준은 Java 17/Spring Boot 4.2이며, DB 접근은 MyBatis Spring Boot Starter 4.0 계열과 MariaDB Connector/J 4.0 계열을 사용한다. V1 SQL 적용과 이후 스키마 변경은 Flyway의 MariaDB 지원 `flyway-mysql` 모듈로 관리한다. 경기 판정은 이 DB 계층에 의존하지 않는 순수 Java 모듈에 둔다. 테스트 RDS가 준비되기 전에는 DB 의존성을 비활성화한 로컬 경기와 판정 자동 테스트를 계속 실행한다.


## 데이터 모델

V1은 19개 테이블이며 V2가 `app_session`을 추가한다. 여기에 V3–V11 척사대회·대진·최종 순위 확장이 더해져 **현재 저장소의 마이그레이션 기준은 총 33개 테이블**이다. 아래 기존 컬럼 상세는 V1·V2 기준이다. V3–V11의 전체 컬럼·키·제약은 `server/src/main/resources/db/migration/`의 해당 SQL이 원본 명세이며, 아래 변경 목록은 기능별 추가 범위를 요약한다. 파일이 존재하는 것은 DB 적용을 뜻하지 않는다. 이 문서에서 확인된 공유 RDS 적용 이력은 V1까지이며, V2 이후 버전의 적용 상태는 대상 DB에서 별도 확인해야 한다.

| 버전 | 구현 범위 | 새 테이블 |
|---|---|---|
| V1 | 기본 계정·방·팀·기기·경기·명령·다시보기 | 19개 기본 테이블 |
| V2 | 인증 세션 | `app_session` |
| V3 | 대회 모집, 참가 신청·중복 요청 방지·이벤트 | `tournament`, `tournament_registration`, `tournament_request_dedup`, `tournament_event` |
| V4 | 라운드·참가자 진행 상태·1라운드 대전 요청 | `tournament_round`, `tournament_round_participant`, `tournament_challenge` |
| V5 | 대회 경기 식별 관계 | `tournament_game_identity` |
| V6 | 게임의 공개 UUID와 대회 게임 매핑 보강 | 신규 테이블 없음; 기존 테이블 변경 |
| V7 | 경기 결과 원장 및 대회 경기 연결 보강 | `tournament_match_game` |
| V8 | 토너먼트 대진과 참가 슬롯 | `tournament_bracket_match`, `tournament_bracket_match_slot` |
| V9 | 대회 종료 상태 확장 | 신규 테이블 없음; 상태 제약 변경 |
| V10 | 대진 경기와 공개 게임 식별 관계 | `tournament_bracket_game_identity` |
| V11 | 최종 순위·탈락 사실 | `tournament_final_standing` |

V3–V11을 포함한 관계 요약은 [ERD](윷놀이_ERD.md)의 척사대회 영역을 참고한다. 마이그레이션은 명시적으로 승인된 격리 테스트 DB에서 버전 순서대로 검증하며, 로컬 `local` 프로필은 이를 자동 적용하지 않는다.

### app_user · 회원 프로필

| 컬럼 | 타입 · NULL · 기본값 | 의미 |
|---|---|---|
| id | `BIGINT UNSIGNED NOT NULL AUTO_INCREMENT` | 내부 회원 키 |
| nickname | `VARCHAR(40) NOT NULL` | 자동 생성 후 변경 가능한 표시 이름 |
| created_at | `DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)` | 가입 시각 |

키·조회 인덱스·제약

- `PRIMARY KEY (id)`

### login_identity · 카카오·구글·이메일 로그인 연결

| 컬럼 | 타입 · NULL · 기본값 | 의미 |
|---|---|---|
| provider | `ENUM('KAKAO','GOOGLE','EMAIL') NOT NULL` | 인증 제공자 |
| subject_key | `VARBINARY(320) NOT NULL` | 제공자 고유 ID 또는 정규화한 이메일의 UTF-8 바이트 |
| user_id | `BIGINT UNSIGNED NOT NULL` | 내부 회원 |
| password_hash | `VARCHAR(255) NULL` | 이메일 방식의 비밀번호 해시 |

키·조회 인덱스·제약

- `PRIMARY KEY (provider,subject_key)`
- `FOREIGN KEY (user_id) REFERENCES app_user(id)`
- `CHECK ((provider='EMAIL' AND password_hash IS NOT NULL) OR (provider<>'EMAIL' AND password_hash IS NULL))`

### app_session · 웹 인증 세션 (V2)

| 컬럼 | 타입 · NULL · 기본값 | 의미 |
|---|---|---|
| token_digest | `BINARY(32) NOT NULL` | 원문 세션 토큰의 SHA-256 digest |
| user_id | `BIGINT UNSIGNED NOT NULL` | 세션 회원 |
| created_at | `DATETIME(6) NOT NULL` | 발급 시각(UTC) |
| expires_at | `DATETIME(6) NOT NULL` | 고정 만료 시각(발급 후 7일, UTC) |
| revoked_at | `DATETIME(6) NULL` | 폐기 시각(UTC), 미폐기면 NULL |

키·조회 인덱스·제약

- `PRIMARY KEY (token_digest)`
- `FOREIGN KEY (user_id) REFERENCES app_user(id)`
- `KEY ix_app_session_user_expiry (user_id,expires_at)`
- `CHECK (expires_at > created_at)`
- 원문 bearer 토큰은 저장하지 않는다. 조회 때 만료를 연장하지 않으며, 만료 경계 시각과 같으면 유효하지 않다.

### room · 재대결 동안 유지되는 방

| 컬럼 | 타입 · NULL · 기본값 | 의미 |
|---|---|---|
| id | `BIGINT UNSIGNED NOT NULL AUTO_INCREMENT` | 방 ID |
| host_user_id | `BIGINT UNSIGNED NOT NULL` | 현재 방장 |
| join_code | `VARBINARY(32) NOT NULL` | 입장용 방 코드 |
| mode | `ENUM('SOLO','LOCAL','ONLINE') NOT NULL` | 경기 모드 |
| visibility | `ENUM('PUBLIC','INVITE') NOT NULL DEFAULT 'INVITE'` | 방 노출 범위 |
| status | `ENUM('LOBBY','PLAYING','RESULT','CLOSED') NOT NULL DEFAULT 'LOBBY'` | 방 단계 |
| watch_enabled | `TINYINT UNSIGNED NOT NULL DEFAULT 0` | 실시간 관전 허용 |
| settings_json | `JSON NOT NULL` | 팀 수·정원·규칙·준비 조건·TV·대기 시간 |
| version_no | `BIGINT UNSIGNED NOT NULL DEFAULT 0` | 방 변경 충돌 검사용 버전 |
| created_at | `DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)` | 생성 시각 |

키·조회 인덱스·제약

- `PRIMARY KEY (id)`
- `UNIQUE KEY uq_room_code (join_code)`
- `FOREIGN KEY (host_user_id) REFERENCES app_user(id)`
- `KEY ix_room_list (visibility,status,created_at)`
- `CHECK (watch_enabled IN (0,1))`

### room_team · 방에서 편집하는 팀

| 컬럼 | 타입 · NULL · 기본값 | 의미 |
|---|---|---|
| room_id | `BIGINT UNSIGNED NOT NULL` | 소속 방 |
| team_no | `TINYINT UNSIGNED NOT NULL` | 방 내부 팀 번호 1~4 |
| team_name | `VARCHAR(40) NOT NULL` | 팀 이름 |

키·조회 인덱스·제약

- `PRIMARY KEY (room_id,team_no)`
- `FOREIGN KEY (room_id) REFERENCES room(id)`
- `CHECK (team_no BETWEEN 1 AND 4)`

### room_member · 회원·로컬 이름 참가자·컴퓨터 명단

| 컬럼 | 타입 · NULL · 기본값 | 의미 |
|---|---|---|
| room_id | `BIGINT UNSIGNED NOT NULL` | 방 |
| member_no | `INT UNSIGNED NOT NULL` | 방 안에서 재사용하지 않는 입장 순번 겸 참가자 ID |
| user_id | `BIGINT UNSIGNED NULL` | 계정 선수의 회원 ID |
| kind | `ENUM('ACCOUNT','LOCAL','CPU') NOT NULL` | 참가자 종류 |
| display_name | `VARCHAR(40) NOT NULL` | 대기실 이름 |
| team_no | `TINYINT UNSIGNED NULL` | 선택한 팀 |
| seat_no | `TINYINT UNSIGNED NULL` | 팀 내 개인 순번 |
| ready_flag | `TINYINT UNSIGNED NOT NULL DEFAULT 0` | 준비 여부 |
| left_at | `DATETIME(6) NULL` | 방에서 퇴장한 시각. 일시 단절과 구분 |

키·조회 인덱스·제약

- `PRIMARY KEY (room_id,member_no)`
- `UNIQUE KEY uq_room_user (room_id,user_id)`
- `UNIQUE KEY uq_room_seat (room_id,team_no,seat_no)`
- `UNIQUE KEY uq_team_member (room_id,team_no,member_no)`
- `FOREIGN KEY (room_id) REFERENCES room(id)`
- `FOREIGN KEY (room_id,team_no) REFERENCES room_team(room_id,team_no)`
- `FOREIGN KEY (user_id) REFERENCES app_user(id)`
- `CHECK ((kind='ACCOUNT')=(user_id IS NOT NULL))`
- `CHECK ((team_no IS NULL)=(seat_no IS NULL))`
- `CHECK (seat_no IS NULL OR seat_no BETWEEN 1 AND 8)`
- `CHECK (ready_flag IN (0,1))`

### room_device · 참가자 단말기 및 재접속 임대 상태

| 컬럼 | 타입 · NULL · 기본값 | 의미 |
|---|---|---|
| room_id | `BIGINT UNSIGNED NOT NULL` | 방 |
| device_id | `BINARY(16) NOT NULL` | 서버가 식별하는 단말기 UUID |
| member_no | `INT UNSIGNED NOT NULL` | 단말기 소유 참가자 |
| lease_until | `DATETIME(6) NOT NULL` | 접속 유효 시각 |
| generation | `BIGINT UNSIGNED NOT NULL DEFAULT 1` | 이전 연결의 늦은 종료·입력 구분 |

키·조회 인덱스·제약

- `PRIMARY KEY (room_id,device_id)`
- `UNIQUE KEY uq_member_device (room_id,member_no,device_id)`
- `FOREIGN KEY (room_id,member_no) REFERENCES room_member(room_id,member_no)`
- `KEY ix_device_expiry (lease_until)`

### team_captain · 팀장 지정 및 수락한 기기

| 컬럼 | 타입 · NULL · 기본값 | 의미 |
|---|---|---|
| room_id | `BIGINT UNSIGNED NOT NULL` | 방 |
| team_no | `TINYINT UNSIGNED NOT NULL` | 팀 |
| member_no | `INT UNSIGNED NOT NULL` | 지정 팀장 |
| accepted_device | `BINARY(16) NULL` | 수락 전 NULL |
| accepted_at | `DATETIME(6) NULL` | 수락 시각 |

키·조회 인덱스·제약

- `PRIMARY KEY (room_id,team_no)`
- `FOREIGN KEY (room_id,team_no,member_no) REFERENCES room_member(room_id,team_no,member_no)`
- `FOREIGN KEY (room_id,member_no,accepted_device) REFERENCES room_device(room_id,member_no,device_id)`
- `CHECK ((accepted_at IS NULL)=(accepted_device IS NULL))`

### game_match · 한 판의 메타데이터와 서버 기준 진행 상태

| 컬럼 | 타입 · NULL · 기본값 | 의미 |
|---|---|---|
| id | `BIGINT UNSIGNED NOT NULL AUTO_INCREMENT` | 경기 ID |
| room_id | `BIGINT UNSIGNED NOT NULL` | 원래 방 |
| round_no | `INT UNSIGNED NOT NULL` | 방 안의 재대결 회차 |
| status | `ENUM('ORDERING','ACTIVE','PAUSED','FINISHED','ABORTED') NOT NULL` | 경기 단계 |
| rules_json | `JSON NOT NULL` | 시작 당시 규칙 사본과 규칙 버전 |
| state_json | `JSON NOT NULL` | 현재 차례·개인 순번·남은 결과·대행·복귀 단계 |
| state_version | `BIGINT UNSIGNED NOT NULL DEFAULT 0` | 확정 명령마다 1 증가 |
| last_event_seq | `BIGINT UNSIGNED NOT NULL DEFAULT 0` | 마지막으로 저장된 이벤트 번호 |
| started_at | `DATETIME(6) NOT NULL` | 경기 시간 측정 시작 |
| ended_at | `DATETIME(6) NULL` | 최종 종료 시각 |
| empty_since | `DATETIME(6) NULL` | 마지막 선수 이탈 시각 |
| record_public | `TINYINT UNSIGNED NOT NULL DEFAULT 0` | 경기 기록 공개 목록 게시 여부 |

키·조회 인덱스·제약

- `PRIMARY KEY (id)`
- `UNIQUE KEY uq_room_round (room_id,round_no)`
- `FOREIGN KEY (room_id) REFERENCES room(id)`
- `KEY ix_empty (status,empty_since)`
- `KEY ix_public_record (record_public,ended_at)`
- `CHECK (record_public IN (0,1))`
- `CHECK ((status IN ('FINISHED','ABORTED'))=(ended_at IS NOT NULL))`
- `CHECK (ended_at IS NULL OR ended_at>=started_at)`

### match_team · 경기 시점 팀과 누적 통계

| 컬럼 | 타입 · NULL · 기본값 | 의미 |
|---|---|---|
| match_id | `BIGINT UNSIGNED NOT NULL` | 경기 |
| team_no | `TINYINT UNSIGNED NOT NULL` | 경기 내 팀 |
| name_snapshot | `VARCHAR(40) NOT NULL` | 당시 팀 이름 |
| finish_rank | `TINYINT UNSIGNED NULL` | 확정 순위 |
| capture_count | `INT UNSIGNED NOT NULL DEFAULT 0` | 한 이동에서 1개 이상 잡기에 성공한 이동 횟수 |
| captured_pieces | `INT UNSIGNED NOT NULL DEFAULT 0` | 잡아낸 상대 말의 누적 수 |
| stack_count | `INT UNSIGNED NOT NULL DEFAULT 0` | 업힌 말 묶음을 함께 이동한 횟수 |

키·조회 인덱스·제약

- `PRIMARY KEY (match_id,team_no)`
- `UNIQUE KEY uq_rank (match_id,finish_rank)`
- `FOREIGN KEY (match_id) REFERENCES game_match(id)`
- `CHECK (team_no BETWEEN 1 AND 4)`
- `CHECK (finish_rank IS NULL OR finish_rank BETWEEN 1 AND 4)`

### match_player · 시작 시 개인 명단 사본·개인 기록 열람

| 컬럼 | 타입 · NULL · 기본값 | 의미 |
|---|---|---|
| match_id | `BIGINT UNSIGNED NOT NULL` | 경기 |
| player_no | `INT UNSIGNED NOT NULL` | 방의 참가자 번호를 복사 |
| team_no | `TINYINT UNSIGNED NOT NULL` | 경기 팀 번호 |
| seat_no | `TINYINT UNSIGNED NOT NULL` | 당시 개인 순번 |
| user_id | `BIGINT UNSIGNED NULL` | 회원이면 계정. 공용 이름과 CPU는 NULL |
| name_snapshot | `VARCHAR(40) NOT NULL` | 당시 표시 이름 |
| kind | `ENUM('ACCOUNT','LOCAL','CPU') NOT NULL` | 당시 참가자 유형 |

키·조회 인덱스·제약

- `PRIMARY KEY (match_id,player_no)`
- `UNIQUE KEY uq_match_seat (match_id,team_no,seat_no)`
- `FOREIGN KEY (match_id,team_no) REFERENCES match_team(match_id,team_no)`
- `FOREIGN KEY (user_id) REFERENCES app_user(id)`
- `KEY ix_my_games (user_id,match_id)`
- `CHECK ((kind='ACCOUNT')=(user_id IS NOT NULL))`
- `CHECK (seat_no BETWEEN 1 AND 8)`

### match_piece · 말별 현재 위치와 지나온 길

| 컬럼 | 타입 · NULL · 기본값 | 의미 |
|---|---|---|
| match_id | `BIGINT UNSIGNED NOT NULL` | 경기 |
| team_no | `TINYINT UNSIGNED NOT NULL` | 팀 |
| piece_no | `TINYINT UNSIGNED NOT NULL` | 팀 내 말 번호 |
| location | `ENUM('WAIT','BOARD','DONE') NOT NULL DEFAULT 'WAIT'` | 대기·판 위·완주 |
| node_no | `TINYINT UNSIGNED NULL` | 판 위일 때만 00~28 |
| route_json | `JSON NOT NULL` | 이 말의 인접 칸 이동 이력·배치 기원 |

키·조회 인덱스·제약

- `PRIMARY KEY (match_id,team_no,piece_no)`
- `FOREIGN KEY (match_id,team_no) REFERENCES match_team(match_id,team_no)`
- `KEY ix_board (match_id,team_no,node_no)`
- `CHECK (piece_no BETWEEN 1 AND 4)`
- `CHECK ((location='BOARD')=(node_no IS NOT NULL))`
- `CHECK (node_no IS NULL OR node_no BETWEEN 0 AND 28)`

### match_command · 명령 멱등성 및 확정 응답

| 컬럼 | 타입 · NULL · 기본값 | 의미 |
|---|---|---|
| match_id | `BIGINT UNSIGNED NOT NULL` | 경기 |
| command_id | `VARBINARY(80) NOT NULL` | 클라이언트 재시도 키 |
| request_hash | `BINARY(32) NOT NULL` | 인증 주체·명령 종류·정규화한 입력 해시 |
| version_after | `BIGINT UNSIGNED NOT NULL` | 적용 뒤 경기 버전 |
| reply_json | `JSON NOT NULL` | 동일 요청에 돌려줄 확정 응답 |

키·조회 인덱스·제약

- `PRIMARY KEY (match_id,command_id)`
- `UNIQUE KEY uq_command_version (match_id,version_after)`
- `FOREIGN KEY (match_id) REFERENCES game_match(id)`

### match_event · 재생 가능한 확정 이벤트

| 컬럼 | 타입 · NULL · 기본값 | 의미 |
|---|---|---|
| match_id | `BIGINT UNSIGNED NOT NULL` | 경기 |
| seq_no | `BIGINT UNSIGNED NOT NULL` | 경기 내 단조 증가 번호 |
| command_id | `VARBINARY(80) NOT NULL` | 이벤트를 만든 명령 |
| turn_no | `INT UNSIGNED NOT NULL` | 차례 번호. 순서 추첨은 0 |
| turn_owner | `INT UNSIGNED NULL` | 차례 주인 |
| acted_by | `INT UNSIGNED NULL` | 실제 투척·이동 주체. 시스템 이벤트는 NULL |
| event_type | `VARCHAR(32) NOT NULL` | THROW, MOVE, CAPTURE, STACK, FINISH 등 |
| body_json | `JSON NOT NULL` | 당시 면·결과·인접 경로·말 목록·권한 전이 등 버전 포함 |
| occurred_at | `DATETIME(6) NOT NULL` | 서버 확정 시각 |

키·조회 인덱스·제약

- `PRIMARY KEY (match_id,seq_no)`
- `FOREIGN KEY (match_id,command_id) REFERENCES match_command(match_id,command_id)`
- `FOREIGN KEY (match_id,turn_owner) REFERENCES match_player(match_id,player_no)`
- `FOREIGN KEY (match_id,acted_by) REFERENCES match_player(match_id,player_no)`
- `KEY ix_turn (match_id,turn_no,seq_no)`
- `KEY ix_highlight (match_id,event_type,seq_no)`

### match_pause · 실제 중단 구간

| 컬럼 | 타입 · NULL · 기본값 | 의미 |
|---|---|---|
| match_id | `BIGINT UNSIGNED NOT NULL` | 경기 |
| began_at | `DATETIME(6) NOT NULL` | 중단 시작 |
| ended_at | `DATETIME(6) NULL` | 재개 시각. 중단 중 NULL |

키·조회 인덱스·제약

- `PRIMARY KEY (match_id,began_at)`
- `FOREIGN KEY (match_id) REFERENCES game_match(id)`
- `CHECK (ended_at IS NULL OR ended_at>=began_at)`

### room_request · 다음 판 참가 신청

| 컬럼 | 타입 · NULL · 기본값 | 의미 |
|---|---|---|
| room_id | `BIGINT UNSIGNED NOT NULL` | 신청 대상 방 |
| user_id | `BIGINT UNSIGNED NOT NULL` | 로그인한 신청자 |
| status | `ENUM('PENDING','APPROVED','DECLINED','CANCELLED') NOT NULL` | 신청 상태 |
| requested_at | `DATETIME(6) NOT NULL` | 마지막 신청 시각 |

키·조회 인덱스·제약

- `PRIMARY KEY (room_id,user_id)`
- `FOREIGN KEY (room_id) REFERENCES room(id)`
- `FOREIGN KEY (user_id) REFERENCES app_user(id)`
- `KEY ix_request_list (room_id,status,requested_at)`

### match_queue · 빠른 참가 빈자리 대기

| 컬럼 | 타입 · NULL · 기본값 | 의미 |
|---|---|---|
| user_id | `BIGINT UNSIGNED NOT NULL` | 대기자 |
| queued_at | `DATETIME(6) NOT NULL` | 대기 시작 시각 |

키·조회 인덱스·제약

- `PRIMARY KEY (user_id)`
- `FOREIGN KEY (user_id) REFERENCES app_user(id)`
- `KEY ix_queue_order (queued_at,user_id)`

### room_link · 참가·관전 초대 링크

| 컬럼 | 타입 · NULL · 기본값 | 의미 |
|---|---|---|
| digest | `BINARY(32) NOT NULL` | 링크 토큰 다이제스트 |
| room_id | `BIGINT UNSIGNED NOT NULL` | 방 |
| purpose | `ENUM('JOIN','WATCH') NOT NULL` | 링크 목적 |
| revoked_at | `DATETIME(6) NULL` | 폐기 시각 |

키·조회 인덱스·제약

- `PRIMARY KEY (digest)`
- `FOREIGN KEY (room_id) REFERENCES room(id)`

### tv_pair · TV 일회용 연결 요청 및 읽기 세션

| 컬럼 | 타입 · NULL · 기본값 | 의미 |
|---|---|---|
| id | `BIGINT UNSIGNED NOT NULL AUTO_INCREMENT` | 연결 요청 ID |
| code_digest | `BINARY(32) NULL` | 숫자 코드의 키 기반 해시. 소비·만료 후 NULL |
| qr_digest | `BINARY(32) NULL` | QR용 난수 토큰 해시 |
| expires_at | `DATETIME(6) NOT NULL` | 새 연결 승인 기한 |
| room_id | `BIGINT UNSIGNED NULL` | 승인된 방 |
| paired_at | `DATETIME(6) NULL` | 승인 완료 시각 |
| session_digest | `BINARY(32) NULL` | 승인한 TV의 읽기 세션 식별 해시 |
| revoked_at | `DATETIME(6) NULL` | 표시 연결 해제 시각 |

키·조회 인덱스·제약

- `PRIMARY KEY (id)`
- `UNIQUE KEY uq_tv_code (code_digest)`
- `UNIQUE KEY uq_tv_qr (qr_digest)`
- `UNIQUE KEY uq_tv_session (session_digest)`
- `FOREIGN KEY (room_id) REFERENCES room(id)`
- `KEY ix_pair_expiry (expires_at)`
- `CHECK ((room_id IS NULL)=(paired_at IS NULL))`

### replay_share · 경기 다시 보기 공유 링크

| 컬럼 | 타입 · NULL · 기본값 | 의미 |
|---|---|---|
| digest | `BINARY(32) NOT NULL` | 공유 토큰 해시 |
| match_id | `BIGINT UNSIGNED NOT NULL` | 경기 |
| issued_by | `BIGINT UNSIGNED NOT NULL` | 발행 계정 |
| created_at | `DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)` | 발급 시각 |
| revoked_at | `DATETIME(6) NULL` | 철회 시각 |

키·조회 인덱스·제약

- `PRIMARY KEY (digest)`
- `FOREIGN KEY (match_id) REFERENCES game_match(id)`
- `FOREIGN KEY (issued_by) REFERENCES app_user(id)`

## JSON 계약과 관계형 컬럼의 경계

- room.settings_json에는 schemaVersion, teamLimit, teamCapacity, piecesPerTeam, readyMode, backDoEnabled, emptyBoardBackDo, repeatStartBackDo, throwGesture, tvControllerMode, reconnectSeconds, aiLevel을 둔다. 서버가 모드별 필수 필드와 허용값을 검사하고 시작할 때 rules_json에 복사한다.
- state_json에는 phase, turnNo, activeTeam, turnOwner, thrower, mover, remainingResults, bonusThrows, teamOrder, teamCursors, temporaryMover, authorizationEpoch, reconnectDeadlines, resumePhase, pauseReasons를 저장한다. 혼자 하기와 로컬 팀전의 대표 계정·기록 관리자는 경기 생성 때 rules_json의 ownerUserId에 고정한다. 온라인 기록 공개는 해당 방장의 권한을 확인한다. 성공한 이동 권한은 서버 상태와 세션을 대조한다.
- route_json 예시는 {"v":1,"origin":"NORMAL","path":[5,20,21,22],"startArrival":null}이다. 업힌 말은 같은 팀·같은 판 위 칸으로 조회하고, 각 말의 경로는 유지한다. 대기·완주는 node_no가 NULL이다. 특례 배치·00 도착·연속 후퇴 후의 이력은 판정 엔진에서 갱신한다. 재현에 필요한 이벤트 본문은 schemaVersion을 포함한다.
- 채팅·팀 추천은 팀 전용 실시간 데이터로 전송하며 다시 보기 이벤트에 저장하지 않는다. 예약된 TV 단말은 승인 전에도 자신의 페어링만 조회하도록 TV 브라우저 전용 증빙을 사용한다. 숫자 코드 자체를 TV 세션 자격으로 쓰지 않는다.
- 팀당 인원/말 수, 온라인 선수 로그인, 현재 방장의 회원 자격, 같은 방 동시 활성 경기 한 개, 순위·참가자 열람·링크 발급 권한은 서비스가 관련 방 또는 경기 행을 잠근 뒤 검사한다. 재입장은 방 명단의 같은 계정 행을 재사용한다. 로컬 이름은 등록한 공용 기기의 인증 계정에 매핑해 인가하고 이벤트에는 실제 경기 내 참가자를 남긴다.

## 한 수의 트랜잭션과 복구

1. 인증 후 BEGIN. 단일 경기 행을 SELECT ... FOR UPDATE로 잠근다. 방과 경기 모두 잠그는 작업은 항상 방 → 경기 순으로 잠근다.
2. (match_id, command_id)로 확정 응답을 조회한다. 같은 요청 해시와 적법한 주체의 재시도면 저장된 응답을 반환한다. 같은 키의 다른 입력은 거절한다. 새로운 명령만 expectedVersion, 차례, 현재 권한, 이동 후보를 검사한다.
3. 게임 엔진으로 다음 상태를 계산한다. match_command에 기록하고 match_piece, match_team, game_match 상태와 버전을 갱신한다. 순번을 할당해 match_event 한 건 이상을 넣는다. 이벤트 번호와 상태 버전은 별개다. 명령 하나에서 MOVE와 CAPTURE가 모두 발생할 수 있다.
4. COMMIT 후에만 클라이언트에 알린다. 중간 예외는 전체 ROLLBACK한다. 커밋 후 전송 실패는 마지막 수신 순번 이후 이벤트 재조회로 복구한다. 권한 변경 또는 재접속 후에도 TV에는 공개 상태만 내려준다.
5. 방장이 바뀌는 작업은 방 행 잠금 아래 입장 순번과 접속 임대를 확인한다. 임시 이동 권한 반환은 경기 행 잠금과 권한 세대 갱신으로 처리한다. 관전자와 TV는 전원 이탈 집계에서 제외한다. 재대결 시 기존 경기 명단을 수정하지 않는다.
6. match_pause는 실제 진행 불가 사유 집합이 비어 있다가 처음 생길 때 한 행을 열고 마지막 사유가 해제될 때 닫는다. 경기 종료 시 열린 행도 닫는다. 진행 시간은 전체 시간에서 중단 구간의 합집합을 뺀다. 중단 처리와 복귀가 경합하면 같은 경기 행 잠금으로 순서를 정한다.

## 테스트 RDS 적용·검수 절차

개발용 접속과 운영 접속은 분리한다. 먼저 테스트 엔드포인트에서 SELECT VERSION(), DATABASE(), @@session.time_zone, @@sql_mode 를 기록하고 세션 시간대를 UTC로 설정한다. V1은 C05에서 공유 스키마에 적용·검증했다. V2는 구현 및 격리 MariaDB 검증 이력이 있으며 공유 RDS 적용은 별도 범위 승인 전까지 하지 않는다. V3–V11은 척사대회용 마이그레이션 파일과 격리 검증 코드가 저장소에 있지만, 이 문서는 대상 DB 적용 증거를 갖고 있지 않다. 빈 테스트 스키마에만 승인된 Flyway 목표 버전을 적용하고 기존 스키마에 덮어 적용하지 않는다. MariaDB DDL은 문장 단위 적용이므로 중간 실패 시 빈 시험 스키마를 다시 준비한 후 원인을 수정한다.

| 시험 | 기대 결과 |
|---|---|
| 동일 제공자·subject 중복 가입 또는 같은 팀 순번 중복 | UNIQUE 오류. 다른 제공자의 같은 문자열은 독립적으로 처리 |
| 다른 팀 선수를 팀장으로 지정하거나 다른 선수의 기기로 수락 | 복합 FK 오류 |
| BOARD 위치 NULL 또는 29를 저장 | CHECK 오류. BOARD 0과 WAIT NULL은 허용 |
| 두 세션이 같은 version으로 서로 다른 수를 요청 | 한 명령만 커밋. 다른 세션은 잠금 해제 뒤 최신 버전 확인 후 충돌 응답 |
| 커밋한 명령 재전송 | 같은 응답. 버전·이벤트 순번·잡기 통계 불변 |
| 이벤트 삽입 직전 오류 유도 후 ROLLBACK | 이동·통계·명령·버전 전부 이전 상태 |
| TV만 남고 선수 전원 이탈 뒤 30분 경과 | ABORTED 종료, 중단 시간 반영, 승패 미부여 |
| 새로 접속하고 경기 이벤트를 순서대로 재생 | 기준 스냅샷과 말별 경로·최종 순위·통계 일치 |

접속 정보가 제공되지 않아 실제 RDS 적용, 두 세션 잠금 경합 및 롤백 검수는 후속 실행 대상이다. 본 초안은 DB 생성·운영 배포를 수행하지 않는다.
