-- Durable bracket match pairing foundation. Round one remains challenge-based.
-- All mutations are serialized by the parent tournament row lock in the repository.
CREATE TABLE tournament_bracket_match (
  id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  tournament_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  round_no SMALLINT UNSIGNED NOT NULL,
  match_order SMALLINT UNSIGNED NOT NULL,
  status ENUM('SCHEDULED','ACTIVE','COMPLETED','BYE','CANCELLED') NOT NULL,
  winner_registration_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
  loser_registration_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
  public_game_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
  game_id BIGINT UNSIGNED NULL,
  result_game_version BIGINT UNSIGNED NULL,
  result_game_ended_at DATETIME(6) NULL,
  result_consumed_at DATETIME(6) NULL,
  created_at DATETIME(6) NOT NULL,
  version_no BIGINT UNSIGNED NOT NULL DEFAULT 0,
  PRIMARY KEY (id),
  UNIQUE KEY uq_tournament_bracket_match_round_order (tournament_id,round_no,match_order),
  UNIQUE KEY uq_tournament_bracket_match_scope_id (tournament_id,round_no,id),
  UNIQUE KEY uq_tournament_bracket_match_public_game (public_game_id),
  UNIQUE KEY uq_tournament_bracket_match_game (game_id),
  KEY ix_tournament_bracket_match_status (tournament_id,round_no,status,match_order),
  CONSTRAINT fk_tournament_bracket_match_round
    FOREIGN KEY (tournament_id,round_no) REFERENCES tournament_round(tournament_id,round_no),
  CONSTRAINT fk_tournament_bracket_match_winner
    FOREIGN KEY (tournament_id,round_no,winner_registration_id)
    REFERENCES tournament_round_participant(tournament_id,round_no,registration_id),
  CONSTRAINT fk_tournament_bracket_match_loser
    FOREIGN KEY (tournament_id,round_no,loser_registration_id)
    REFERENCES tournament_round_participant(tournament_id,round_no,registration_id),
  CONSTRAINT fk_tournament_bracket_match_game
    FOREIGN KEY (game_id,public_game_id) REFERENCES game_match(id,public_id),
  CHECK (round_no >= 2),
  CHECK (match_order > 0),
  CHECK ((public_game_id IS NULL)=(game_id IS NULL)),
  CHECK ((result_game_version IS NULL)=(result_game_ended_at IS NULL)),
  CHECK ((result_game_version IS NULL)=(result_consumed_at IS NULL)),
  CHECK (result_game_version IS NULL OR game_id IS NOT NULL),
  CHECK ((status='COMPLETED')=(winner_registration_id IS NOT NULL AND loser_registration_id IS NOT NULL)),
  CHECK (winner_registration_id IS NULL OR winner_registration_id <> loser_registration_id),
  CHECK (status <> 'SCHEDULED' OR (public_game_id IS NULL AND game_id IS NULL
      AND result_game_version IS NULL AND result_game_ended_at IS NULL AND result_consumed_at IS NULL
      AND winner_registration_id IS NULL AND loser_registration_id IS NULL)),
  CHECK (status <> 'ACTIVE' OR (public_game_id IS NOT NULL AND game_id IS NOT NULL
      AND result_game_version IS NULL AND result_game_ended_at IS NULL AND result_consumed_at IS NULL
      AND winner_registration_id IS NULL AND loser_registration_id IS NULL)),
  CHECK (status <> 'COMPLETED' OR (public_game_id IS NOT NULL AND game_id IS NOT NULL
      AND result_game_version IS NOT NULL AND result_game_ended_at IS NOT NULL AND result_consumed_at IS NOT NULL)),
  CHECK (status <> 'BYE' OR (winner_registration_id IS NOT NULL AND loser_registration_id IS NULL
      AND public_game_id IS NULL AND game_id IS NULL AND result_game_version IS NULL))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- A normalized slot relation gives the database a single uniqueness key for
-- participant assignment across both sides of all matches in one round.
CREATE TABLE tournament_bracket_match_slot (
  tournament_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  round_no SMALLINT UNSIGNED NOT NULL,
  match_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  slot_no TINYINT UNSIGNED NOT NULL,
  registration_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  PRIMARY KEY (match_id,slot_no),
  UNIQUE KEY uq_tournament_bracket_match_participant (tournament_id,round_no,registration_id),
  CONSTRAINT fk_tournament_bracket_slot_match
    FOREIGN KEY (tournament_id,round_no,match_id)
    REFERENCES tournament_bracket_match(tournament_id,round_no,id),
  CONSTRAINT fk_tournament_bracket_slot_participant
    FOREIGN KEY (tournament_id,round_no,registration_id)
    REFERENCES tournament_round_participant(tournament_id,round_no,registration_id),
  CHECK (slot_no IN (1,2))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- Slot cardinality spans the match and slot tables, so enforce it at the
-- transition boundary and prevent slot edits for an established BYE.
CREATE TRIGGER trg_bracket_match_no_direct_bye_insert
BEFORE INSERT ON tournament_bracket_match
FOR EACH ROW
BEGIN
  IF NEW.status = 'BYE' THEN
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Create BYE matches through the slot validation transition';
  END IF;
END;

CREATE TRIGGER trg_bracket_match_validate_bye_update
BEFORE UPDATE ON tournament_bracket_match
FOR EACH ROW
BEGIN
  DECLARE slot_count INT DEFAULT 0;
  DECLARE slot_registration_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL;
  IF OLD.status = 'BYE' AND (NEW.status <> 'BYE' OR NEW.match_order <> OLD.match_order
      OR NEW.round_no <> OLD.round_no OR NEW.tournament_id <> OLD.tournament_id OR NEW.id <> OLD.id) THEN
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'An established BYE match status and identity are immutable';
  END IF;
  IF NEW.status = 'BYE' THEN
    SELECT COUNT(*), MAX(registration_id) INTO slot_count, slot_registration_id
      FROM tournament_bracket_match_slot
      WHERE tournament_id = NEW.tournament_id AND round_no = NEW.round_no AND match_id = NEW.id;
    IF slot_count <> 1 OR slot_registration_id <> NEW.winner_registration_id THEN
      SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'BYE requires exactly one slot matching its winner';
    END IF;
  END IF;
END;

CREATE TRIGGER trg_bracket_match_slot_no_bye_insert
BEFORE INSERT ON tournament_bracket_match_slot
FOR EACH ROW
BEGIN
  IF EXISTS (SELECT 1 FROM tournament_bracket_match
      WHERE id = NEW.match_id AND tournament_id = NEW.tournament_id AND round_no = NEW.round_no AND status = 'BYE') THEN
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Cannot add a slot to an established BYE match';
  END IF;
END;

CREATE TRIGGER trg_bracket_match_slot_no_bye_update
BEFORE UPDATE ON tournament_bracket_match_slot
FOR EACH ROW
BEGIN
  IF EXISTS (SELECT 1 FROM tournament_bracket_match
      WHERE id = OLD.match_id AND tournament_id = OLD.tournament_id AND round_no = OLD.round_no AND status = 'BYE')
      OR EXISTS (SELECT 1 FROM tournament_bracket_match
      WHERE id = NEW.match_id AND tournament_id = NEW.tournament_id AND round_no = NEW.round_no AND status = 'BYE') THEN
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Cannot move or change a slot involving an established BYE match';
  END IF;
END;

CREATE TRIGGER trg_bracket_match_slot_no_bye_delete
BEFORE DELETE ON tournament_bracket_match_slot
FOR EACH ROW
BEGIN
  IF EXISTS (SELECT 1 FROM tournament_bracket_match
      WHERE id = OLD.match_id AND tournament_id = OLD.tournament_id AND round_no = OLD.round_no AND status = 'BYE') THEN
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Cannot remove a slot from an established BYE match';
  END IF;
END;

