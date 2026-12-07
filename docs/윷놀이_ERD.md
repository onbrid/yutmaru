# 윷놀이 물리 ERD

복합키와 제약식 전체는 컬럼 명세 및 V1 SQL/V2 마이그레이션에 수록한다. 실선은 실제 FK 관계다. 임시 관전자는 선수 테이블에 만들지 않는다.

## 회원·대기실·팀장 단말기

```mermaid
erDiagram
    direction TB
    app_user ||--o{ login_identity : "user_id"
    app_user ||--o{ app_session : "user_id"
    app_user ||--o{ room : "host_user_id"
    room ||--o{ room_team : "room_id"
    room ||--o{ room_member : "room_id"
    room_team |o--o{ room_member : "room_id,team_no"
    app_user |o--o{ room_member : "user_id"
    room_member ||--o{ room_device : "room_id,member_no"
    room_member ||--o{ team_captain : "room_id,team_no,member_no"
    room_device |o--o{ team_captain : "room_id,member_no,accepted_device"
```

## 경기·말·명령·다시 보기

```mermaid
erDiagram
    direction TB
    room ||--o{ game_match : "room_id"
    game_match ||--o{ match_team : "match_id"
    match_team ||--o{ match_player : "match_id,team_no"
    app_user |o--o{ match_player : "user_id"
    match_team ||--o{ match_piece : "match_id,team_no"
    game_match ||--o{ match_command : "match_id"
    match_command ||--o{ match_event : "match_id,command_id"
    match_player |o--o{ match_event : "match_id,turn_owner"
    match_player |o--o{ match_event : "match_id,acted_by"
    game_match ||--o{ match_pause : "match_id"
    game_match ||--o{ replay_share : "match_id"
    app_user ||--o{ replay_share : "issued_by"
```

## 초대·TV·다음 판 신청

```mermaid
erDiagram
    direction TB
    room ||--o{ room_request : "room_id"
    app_user ||--o{ room_request : "user_id"
    app_user ||--o| match_queue : "user_id"
    room ||--o{ room_link : "room_id"
    room |o--o{ tv_pair : "room_id"
```

## 척사대회 모집·라운드·대진·순위 (V3–V11)

```mermaid
erDiagram
    direction TB
    tournament ||--o{ tournament_registration : "tournament_id"
    tournament ||--o{ tournament_event : "tournament_id"
    tournament ||--o{ tournament_request_dedup : "tournament_id"
    tournament ||--o{ tournament_round : "tournament_id"
    tournament_registration ||--o{ tournament_round_participant : "registration_id"
    tournament_round ||--o{ tournament_round_participant : "round_no"
    tournament_round ||--o{ tournament_challenge : "round_no"
    tournament_registration ||--o{ tournament_challenge : "challenger/opponent"
    tournament_round ||--o{ tournament_match_game : "round_no"
    tournament_registration ||--o{ tournament_match_game : "winner/loser"
    tournament_challenge ||--o| tournament_match_game : "challenge_id"
    tournament_game_identity ||--o| tournament_match_game : "challenge_id/public_game_id"
    game_match ||--o| tournament_match_game : "game_id/public_game_id"
    tournament_round ||--o{ tournament_bracket_match : "round_no"
    tournament_bracket_match ||--o{ tournament_bracket_match_slot : "match_id"
    tournament_registration ||--o{ tournament_bracket_match_slot : "registration_id"
    tournament_bracket_match ||--o| tournament_bracket_game_identity : "bracket_match_id"
    game_match ||--o{ tournament_game_identity : "game_id"
    tournament_challenge ||--o| tournament_game_identity : "challenge_id"
    game_match ||--o| tournament_bracket_game_identity : "game_id"
    tournament_registration ||--o{ tournament_final_standing : "registration_id"
    tournament_bracket_match ||--o{ tournament_final_standing : "elimination_match_id"
```

이 영역의 실제 복합 FK와 컬럼은 `server/src/main/resources/db/migration/V3__tournament_recruitment.sql`부터 V11까지의 마이그레이션을 기준으로 한다. V6와 V9는 기존 테이블을 변경하고, 나머지 V3–V11 단계는 대회·게임 연결 테이블을 추가한다. 자세한 버전별 테이블 목록은 [DB 컬럼 명세](윷놀이_DB_컬럼명세서.md)를 참고한다.

## 읽는 예

room 1개에서 game_match 여러 판을 만든다. 팀별 자리, 팀장 소속 및 승인 단말기는 같은 방 안의 복합 FK로 제한한다. match_event의 turn_owner와 acted_by는 같은 판의 서로 다른 역할이다. match_queue는 user_id가 PK이므로 회원 한 명당 대기는 최대 한 건이다.
