-- Flyway V1. Run on a selected empty test schema first. Session time zone: UTC.

CREATE TABLE app_user (
  id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  nickname VARCHAR(40) NOT NULL,
  created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE login_identity (
  provider ENUM('KAKAO','GOOGLE','EMAIL') NOT NULL,
  subject_key VARBINARY(320) NOT NULL,
  user_id BIGINT UNSIGNED NOT NULL,
  password_hash VARCHAR(255) NULL,
  PRIMARY KEY (provider,subject_key),
  FOREIGN KEY (user_id) REFERENCES app_user(id),
  CHECK ((provider='EMAIL' AND password_hash IS NOT NULL) OR (provider<>'EMAIL' AND password_hash IS NULL))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE room (
  id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  host_user_id BIGINT UNSIGNED NOT NULL,
  join_code VARBINARY(32) NOT NULL,
  mode ENUM('SOLO','LOCAL','ONLINE') NOT NULL,
  visibility ENUM('PUBLIC','INVITE') NOT NULL DEFAULT 'INVITE',
  status ENUM('LOBBY','PLAYING','RESULT','CLOSED') NOT NULL DEFAULT 'LOBBY',
  watch_enabled TINYINT UNSIGNED NOT NULL DEFAULT 0,
  settings_json JSON NOT NULL,
  version_no BIGINT UNSIGNED NOT NULL DEFAULT 0,
  created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY (id),
  UNIQUE KEY uq_room_code (join_code),
  FOREIGN KEY (host_user_id) REFERENCES app_user(id),
  KEY ix_room_list (visibility,status,created_at),
  CHECK (watch_enabled IN (0,1))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE room_team (
  room_id BIGINT UNSIGNED NOT NULL,
  team_no TINYINT UNSIGNED NOT NULL,
  team_name VARCHAR(40) NOT NULL,
  PRIMARY KEY (room_id,team_no),
  FOREIGN KEY (room_id) REFERENCES room(id),
  CHECK (team_no BETWEEN 1 AND 4)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE room_member (
  room_id BIGINT UNSIGNED NOT NULL,
  member_no INT UNSIGNED NOT NULL,
  user_id BIGINT UNSIGNED NULL,
  kind ENUM('ACCOUNT','LOCAL','CPU') NOT NULL,
  display_name VARCHAR(40) NOT NULL,
  team_no TINYINT UNSIGNED NULL,
  seat_no TINYINT UNSIGNED NULL,
  ready_flag TINYINT UNSIGNED NOT NULL DEFAULT 0,
  left_at DATETIME(6) NULL,
  PRIMARY KEY (room_id,member_no),
  UNIQUE KEY uq_room_user (room_id,user_id),
  UNIQUE KEY uq_room_seat (room_id,team_no,seat_no),
  UNIQUE KEY uq_team_member (room_id,team_no,member_no),
  FOREIGN KEY (room_id) REFERENCES room(id),
  FOREIGN KEY (room_id,team_no) REFERENCES room_team(room_id,team_no),
  FOREIGN KEY (user_id) REFERENCES app_user(id),
  CHECK ((kind='ACCOUNT')=(user_id IS NOT NULL)),
  CHECK ((team_no IS NULL)=(seat_no IS NULL)),
  CHECK (seat_no IS NULL OR seat_no BETWEEN 1 AND 8),
  CHECK (ready_flag IN (0,1))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE room_device (
  room_id BIGINT UNSIGNED NOT NULL,
  device_id BINARY(16) NOT NULL,
  member_no INT UNSIGNED NOT NULL,
  lease_until DATETIME(6) NOT NULL,
  generation BIGINT UNSIGNED NOT NULL DEFAULT 1,
  PRIMARY KEY (room_id,device_id),
  UNIQUE KEY uq_member_device (room_id,member_no,device_id),
  FOREIGN KEY (room_id,member_no) REFERENCES room_member(room_id,member_no),
  KEY ix_device_expiry (lease_until)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE team_captain (
  room_id BIGINT UNSIGNED NOT NULL,
  team_no TINYINT UNSIGNED NOT NULL,
  member_no INT UNSIGNED NOT NULL,
  accepted_device BINARY(16) NULL,
  accepted_at DATETIME(6) NULL,
  PRIMARY KEY (room_id,team_no),
  FOREIGN KEY (room_id,team_no,member_no) REFERENCES room_member(room_id,team_no,member_no),
  FOREIGN KEY (room_id,member_no,accepted_device) REFERENCES room_device(room_id,member_no,device_id),
  CHECK ((accepted_at IS NULL)=(accepted_device IS NULL))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE game_match (
  id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  room_id BIGINT UNSIGNED NOT NULL,
  round_no INT UNSIGNED NOT NULL,
  status ENUM('ORDERING','ACTIVE','PAUSED','FINISHED','ABORTED') NOT NULL,
  rules_json JSON NOT NULL,
  state_json JSON NOT NULL,
  state_version BIGINT UNSIGNED NOT NULL DEFAULT 0,
  last_event_seq BIGINT UNSIGNED NOT NULL DEFAULT 0,
  started_at DATETIME(6) NOT NULL,
  ended_at DATETIME(6) NULL,
  empty_since DATETIME(6) NULL,
  record_public TINYINT UNSIGNED NOT NULL DEFAULT 0,
  PRIMARY KEY (id),
  UNIQUE KEY uq_room_round (room_id,round_no),
  FOREIGN KEY (room_id) REFERENCES room(id),
  KEY ix_empty (status,empty_since),
  KEY ix_public_record (record_public,ended_at),
  CHECK (record_public IN (0,1)),
  CHECK ((status IN ('FINISHED','ABORTED'))=(ended_at IS NOT NULL)),
  CHECK (ended_at IS NULL OR ended_at>=started_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE match_team (
  match_id BIGINT UNSIGNED NOT NULL,
  team_no TINYINT UNSIGNED NOT NULL,
  name_snapshot VARCHAR(40) NOT NULL,
  finish_rank TINYINT UNSIGNED NULL,
  capture_count INT UNSIGNED NOT NULL DEFAULT 0,
  captured_pieces INT UNSIGNED NOT NULL DEFAULT 0,
  stack_count INT UNSIGNED NOT NULL DEFAULT 0,
  PRIMARY KEY (match_id,team_no),
  UNIQUE KEY uq_rank (match_id,finish_rank),
  FOREIGN KEY (match_id) REFERENCES game_match(id),
  CHECK (team_no BETWEEN 1 AND 4),
  CHECK (finish_rank IS NULL OR finish_rank BETWEEN 1 AND 4)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE match_player (
  match_id BIGINT UNSIGNED NOT NULL,
  player_no INT UNSIGNED NOT NULL,
  team_no TINYINT UNSIGNED NOT NULL,
  seat_no TINYINT UNSIGNED NOT NULL,
  user_id BIGINT UNSIGNED NULL,
  name_snapshot VARCHAR(40) NOT NULL,
  kind ENUM('ACCOUNT','LOCAL','CPU') NOT NULL,
  PRIMARY KEY (match_id,player_no),
  UNIQUE KEY uq_match_seat (match_id,team_no,seat_no),
  FOREIGN KEY (match_id,team_no) REFERENCES match_team(match_id,team_no),
  FOREIGN KEY (user_id) REFERENCES app_user(id),
  KEY ix_my_games (user_id,match_id),
  CHECK ((kind='ACCOUNT')=(user_id IS NOT NULL)),
  CHECK (seat_no BETWEEN 1 AND 8)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE match_piece (
  match_id BIGINT UNSIGNED NOT NULL,
  team_no TINYINT UNSIGNED NOT NULL,
  piece_no TINYINT UNSIGNED NOT NULL,
  location ENUM('WAIT','BOARD','DONE') NOT NULL DEFAULT 'WAIT',
  node_no TINYINT UNSIGNED NULL,
  route_json JSON NOT NULL,
  PRIMARY KEY (match_id,team_no,piece_no),
  FOREIGN KEY (match_id,team_no) REFERENCES match_team(match_id,team_no),
  KEY ix_board (match_id,team_no,node_no),
  CHECK (piece_no BETWEEN 1 AND 4),
  CHECK ((location='BOARD')=(node_no IS NOT NULL)),
  CHECK (node_no IS NULL OR node_no BETWEEN 0 AND 28)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE match_command (
  match_id BIGINT UNSIGNED NOT NULL,
  command_id VARBINARY(80) NOT NULL,
  request_hash BINARY(32) NOT NULL,
  version_after BIGINT UNSIGNED NOT NULL,
  reply_json JSON NOT NULL,
  PRIMARY KEY (match_id,command_id),
  UNIQUE KEY uq_command_version (match_id,version_after),
  FOREIGN KEY (match_id) REFERENCES game_match(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE match_event (
  match_id BIGINT UNSIGNED NOT NULL,
  seq_no BIGINT UNSIGNED NOT NULL,
  command_id VARBINARY(80) NOT NULL,
  turn_no INT UNSIGNED NOT NULL,
  turn_owner INT UNSIGNED NULL,
  acted_by INT UNSIGNED NULL,
  event_type VARCHAR(32) NOT NULL,
  body_json JSON NOT NULL,
  occurred_at DATETIME(6) NOT NULL,
  PRIMARY KEY (match_id,seq_no),
  FOREIGN KEY (match_id,command_id) REFERENCES match_command(match_id,command_id),
  FOREIGN KEY (match_id,turn_owner) REFERENCES match_player(match_id,player_no),
  FOREIGN KEY (match_id,acted_by) REFERENCES match_player(match_id,player_no),
  KEY ix_turn (match_id,turn_no,seq_no),
  KEY ix_highlight (match_id,event_type,seq_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE match_pause (
  match_id BIGINT UNSIGNED NOT NULL,
  began_at DATETIME(6) NOT NULL,
  ended_at DATETIME(6) NULL,
  PRIMARY KEY (match_id,began_at),
  FOREIGN KEY (match_id) REFERENCES game_match(id),
  CHECK (ended_at IS NULL OR ended_at>=began_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE room_request (
  room_id BIGINT UNSIGNED NOT NULL,
  user_id BIGINT UNSIGNED NOT NULL,
  status ENUM('PENDING','APPROVED','DECLINED','CANCELLED') NOT NULL,
  requested_at DATETIME(6) NOT NULL,
  PRIMARY KEY (room_id,user_id),
  FOREIGN KEY (room_id) REFERENCES room(id),
  FOREIGN KEY (user_id) REFERENCES app_user(id),
  KEY ix_request_list (room_id,status,requested_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE match_queue (
  user_id BIGINT UNSIGNED NOT NULL,
  queued_at DATETIME(6) NOT NULL,
  PRIMARY KEY (user_id),
  FOREIGN KEY (user_id) REFERENCES app_user(id),
  KEY ix_queue_order (queued_at,user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE room_link (
  digest BINARY(32) NOT NULL,
  room_id BIGINT UNSIGNED NOT NULL,
  purpose ENUM('JOIN','WATCH') NOT NULL,
  revoked_at DATETIME(6) NULL,
  PRIMARY KEY (digest),
  FOREIGN KEY (room_id) REFERENCES room(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE tv_pair (
  id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  code_digest BINARY(32) NULL,
  qr_digest BINARY(32) NULL,
  expires_at DATETIME(6) NOT NULL,
  room_id BIGINT UNSIGNED NULL,
  paired_at DATETIME(6) NULL,
  session_digest BINARY(32) NULL,
  revoked_at DATETIME(6) NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uq_tv_code (code_digest),
  UNIQUE KEY uq_tv_qr (qr_digest),
  UNIQUE KEY uq_tv_session (session_digest),
  FOREIGN KEY (room_id) REFERENCES room(id),
  KEY ix_pair_expiry (expires_at),
  CHECK ((room_id IS NULL)=(paired_at IS NULL))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE replay_share (
  digest BINARY(32) NOT NULL,
  match_id BIGINT UNSIGNED NOT NULL,
  issued_by BIGINT UNSIGNED NOT NULL,
  created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  revoked_at DATETIME(6) NULL,
  PRIMARY KEY (digest),
  FOREIGN KEY (match_id) REFERENCES game_match(id),
  FOREIGN KEY (issued_by) REFERENCES app_user(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
