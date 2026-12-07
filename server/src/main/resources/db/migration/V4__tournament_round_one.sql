-- T05c1 tournament round-one schema.
-- All state-changing challenge/round transactions MUST first lock the parent
-- tournament row with SELECT ... FOR UPDATE. MariaDB does not provide the
-- partial unique indexes needed to guarantee one pending challenge/active game
-- per participant across both challenge sides; enforce that invariant while
-- holding this common parent lock. Do not rely on these tables' uniqueness
-- constraints alone for participant-level exclusivity.
-- Timestamps are UTC DATETIME(6), matching V1-V3 conventions.

CREATE TABLE tournament_round (
  tournament_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  round_no SMALLINT UNSIGNED NOT NULL,
  round_type ENUM('RANDOM_LEAGUE','KNOCKOUT','SEMIFINAL','FINAL','THIRD_PLACE') NOT NULL,
  status ENUM('PLANNED','ACTIVE','CLOSING','CLOSED') NOT NULL,
  target_qualifiers SMALLINT UNSIGNED NOT NULL,
  deadline_at DATETIME(6) NULL,
  started_at DATETIME(6) NULL,
  ended_at DATETIME(6) NULL,
  version_no BIGINT UNSIGNED NOT NULL DEFAULT 0,
  PRIMARY KEY (tournament_id,round_no),
  KEY ix_tournament_round_status (tournament_id,status,round_no),
  CONSTRAINT fk_tournament_round_tournament
    FOREIGN KEY (tournament_id) REFERENCES tournament(id),
  CHECK (round_no > 0),
  CHECK (target_qualifiers >= 1),
  CHECK (ended_at IS NULL OR started_at IS NOT NULL),
  CHECK (ended_at IS NULL OR ended_at >= started_at),
  CHECK (started_at IS NULL OR deadline_at IS NULL OR deadline_at >= started_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE tournament_round_participant (
  tournament_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  round_no SMALLINT UNSIGNED NOT NULL,
  registration_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  wins SMALLINT UNSIGNED NOT NULL DEFAULT 0,
  status ENUM('WAITING','QUALIFIED','ELIMINATED','ACTIVE','ADVANCED','ELIMINATED_BY_MATCH') NOT NULL,
  created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  version_no BIGINT UNSIGNED NOT NULL DEFAULT 0,
  PRIMARY KEY (tournament_id,round_no,registration_id),
  KEY ix_tournament_round_pool (tournament_id,round_no,status,wins,created_at),
  CONSTRAINT fk_round_participant_round
    FOREIGN KEY (tournament_id,round_no)
    REFERENCES tournament_round(tournament_id,round_no),
  CONSTRAINT fk_round_participant_registration
    FOREIGN KEY (tournament_id,registration_id)
    REFERENCES tournament_registration(tournament_id,id),
  CHECK (round_no > 0),
  CHECK (status <> 'QUALIFIED' OR wins >= 3)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE tournament_challenge (
  id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  tournament_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  round_no SMALLINT UNSIGNED NOT NULL,
  challenger_registration_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  opponent_registration_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  status ENUM('PENDING','ACCEPTED','ACTIVE','COMPLETED','DECLINED','CANCELLED','EXPIRED','CANCELLED_BY_ROUND_CLOSE') NOT NULL,
  created_at DATETIME(6) NOT NULL,
  expires_at DATETIME(6) NOT NULL,
  responded_at DATETIME(6) NULL,
  game_id BIGINT UNSIGNED NULL,
  version_no BIGINT UNSIGNED NOT NULL DEFAULT 0,
  PRIMARY KEY (id),
  UNIQUE KEY uq_tournament_challenge_game (game_id),
  KEY ix_tournament_challenge_inbox (tournament_id,round_no,opponent_registration_id,status,created_at),
  KEY ix_tournament_challenge_outbox (tournament_id,round_no,challenger_registration_id,status,created_at),
  KEY ix_tournament_challenge_expiry (status,expires_at),
  CONSTRAINT fk_tournament_challenge_round
    FOREIGN KEY (tournament_id,round_no)
    REFERENCES tournament_round(tournament_id,round_no),
  CONSTRAINT fk_tournament_challenge_challenger
    FOREIGN KEY (tournament_id,round_no,challenger_registration_id)
    REFERENCES tournament_round_participant(tournament_id,round_no,registration_id),
  CONSTRAINT fk_tournament_challenge_opponent
    FOREIGN KEY (tournament_id,round_no,opponent_registration_id)
    REFERENCES tournament_round_participant(tournament_id,round_no,registration_id),
  CONSTRAINT fk_tournament_challenge_game
    FOREIGN KEY (game_id) REFERENCES game_match(id),
  CHECK (round_no = 1),
  CHECK (challenger_registration_id <> opponent_registration_id),
  CHECK (expires_at > created_at),
  CHECK ((status IN ('PENDING','EXPIRED','CANCELLED','CANCELLED_BY_ROUND_CLOSE'))=(responded_at IS NULL)),
  -- ACCEPTED with NULL game_id is the recoverable window between approval and
  -- game creation; ACTIVE/COMPLETED must point to the real server-owned game.
  CHECK (status NOT IN ('ACTIVE','COMPLETED') OR game_id IS NOT NULL)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
