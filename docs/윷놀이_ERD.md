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

## 읽는 예

room 1개에서 game_match 여러 판을 만든다. 팀별 자리, 팀장 소속 및 승인 단말기는 같은 방 안의 복합 FK로 제한한다. match_event의 turn_owner와 acted_by는 같은 판의 서로 다른 역할이다. match_queue는 user_id가 PK이므로 회원 한 명당 대기는 최대 한 건이다.
