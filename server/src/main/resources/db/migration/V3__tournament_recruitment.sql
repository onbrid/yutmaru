-- T02a tournament recruitment persistence.
-- All writes that can change reserved capacity (application, approval/rejection,
-- withdrawal, supersession, registration status changes) MUST start a transaction
-- and SELECT the tournament row FOR UPDATE before reading or writing child rows.
-- This common parent-row lock serializes capacity decisions across server nodes.
-- All timestamps are UTC DATETIME(6), matching V1/V2 conventions.
-- UUIDs and SHA-256 hex digests use ASCII binary collation (case-sensitive).
-- Display names use the project utf8mb4 collation and intentionally have no
-- uniqueness constraint; duplicate names and shared devices are allowed.

CREATE TABLE tournament (
  id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  title VARCHAR(80) NOT NULL,
  capacity SMALLINT UNSIGNED NOT NULL,
  approval_mode ENUM('IMMEDIATE','ORGANIZER') NOT NULL,
  status ENUM('RECRUITING','REGISTRATION_CLOSED','CANCELLED') NOT NULL,
  manually_closed TINYINT UNSIGNED NOT NULL DEFAULT 0,
  organizer_token_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  game_rules_json JSON NOT NULL,
  game_rules_version SMALLINT UNSIGNED NOT NULL DEFAULT 1,
  created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  version_no BIGINT UNSIGNED NOT NULL DEFAULT 0,
  PRIMARY KEY (id),
  KEY ix_tournament_recruitment (status,created_at),
  CHECK (capacity BETWEEN 2 AND 128),
  CHECK (manually_closed IN (0,1))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE tournament_registration (
  id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  tournament_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  participant_number INT UNSIGNED NOT NULL,
  display_name VARCHAR(20) NOT NULL,
  participant_token_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  status ENUM('PENDING','CONFIRMED','REJECTED','WITHDRAWN','SUPERSEDED') NOT NULL,
  applied_at DATETIME(6) NOT NULL,
  rejection_reason VARCHAR(200) NULL,
  superseded_by_registration_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uq_tournament_registration_number (tournament_id,participant_number),
  UNIQUE KEY uq_tournament_registration_scope_id (tournament_id,id),
  KEY ix_tournament_registration_capacity (tournament_id,status,applied_at,participant_number),
  CONSTRAINT fk_tournament_registration_tournament
    FOREIGN KEY (tournament_id) REFERENCES tournament(id),
  CONSTRAINT fk_tournament_registration_superseded_by
    FOREIGN KEY (tournament_id,superseded_by_registration_id)
    REFERENCES tournament_registration(tournament_id,id),
  CHECK (participant_number > 0),
  CHECK (CHAR_LENGTH(TRIM(display_name)) BETWEEN 1 AND 20),
  CHECK ((status='SUPERSEDED')=(superseded_by_registration_id IS NOT NULL))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE tournament_request_dedup (
  tournament_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  capability_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  request_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  registration_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  response_type ENUM('registration') NOT NULL,
  created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY (tournament_id,capability_hash),
  KEY ix_tournament_request_dedup_registration (tournament_id,registration_id),
  CONSTRAINT fk_tournament_request_dedup_tournament
    FOREIGN KEY (tournament_id) REFERENCES tournament(id),
  CONSTRAINT fk_tournament_request_dedup_registration
    FOREIGN KEY (tournament_id,registration_id)
    REFERENCES tournament_registration(tournament_id,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE tournament_event (
  id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  tournament_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  occurred_at DATETIME(6) NOT NULL,
  action VARCHAR(64) NOT NULL,
  actor_type VARCHAR(24) NOT NULL,
  actor_id VARCHAR(80) NOT NULL,
  entity_type VARCHAR(24) NOT NULL,
  entity_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  state_before VARCHAR(40) NULL,
  state_after VARCHAR(40) NOT NULL,
  reason VARCHAR(200) NULL,
  PRIMARY KEY (id),
  KEY ix_tournament_event_timeline (tournament_id,occurred_at,id),
  CONSTRAINT fk_tournament_event_tournament
    FOREIGN KEY (tournament_id) REFERENCES tournament(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
