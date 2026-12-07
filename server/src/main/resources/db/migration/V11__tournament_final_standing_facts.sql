-- T06c3g2b1: persist final placement when known and preserve lower-place facts
-- without assigning a numeric rank before the tie policy is decided.
CREATE TABLE tournament_final_standing (
  tournament_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  registration_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  final_rank TINYINT UNSIGNED NULL,
  round_one_wins SMALLINT UNSIGNED NOT NULL,
  elimination_round_no SMALLINT UNSIGNED NULL,
  elimination_match_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
  PRIMARY KEY (tournament_id,registration_id),
  UNIQUE KEY uq_tournament_final_standing_rank (tournament_id,final_rank),
  KEY ix_tournament_final_standing_elimination (tournament_id,elimination_round_no,elimination_match_id),
  CONSTRAINT fk_tournament_final_standing_registration
    FOREIGN KEY (tournament_id,registration_id)
    REFERENCES tournament_registration(tournament_id,id),
  CONSTRAINT fk_tournament_final_standing_elimination_match
    FOREIGN KEY (tournament_id,elimination_round_no,elimination_match_id)
    REFERENCES tournament_bracket_match(tournament_id,round_no,id),
  CHECK (final_rank IS NULL OR final_rank BETWEEN 1 AND 4),
  CHECK (final_rank IS NULL OR elimination_round_no IS NULL),
  CHECK (final_rank IS NOT NULL OR elimination_round_no IS NOT NULL),
  CHECK (elimination_round_no IS NOT NULL OR elimination_match_id IS NULL),
  CHECK (elimination_round_no IS NULL OR elimination_round_no = 1 OR elimination_match_id IS NOT NULL),
  CHECK (elimination_round_no IS NULL OR elimination_round_no <> 1 OR elimination_match_id IS NULL)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TRIGGER trg_tournament_final_standing_validate_elimination_insert
BEFORE INSERT ON tournament_final_standing
FOR EACH ROW
BEGIN
  IF NEW.elimination_round_no > 1 AND NOT EXISTS (
    SELECT 1 FROM tournament_bracket_match
    WHERE tournament_id=NEW.tournament_id AND round_no=NEW.elimination_round_no
      AND id=NEW.elimination_match_id AND status='COMPLETED'
      AND loser_registration_id=NEW.registration_id
  ) THEN
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Elimination fact must reference the participant completed loss';
  END IF;
  IF NOT EXISTS (
    SELECT 1 FROM tournament_round_participant
    WHERE tournament_id=NEW.tournament_id AND round_no=1
      AND registration_id=NEW.registration_id AND wins=NEW.round_one_wins
      AND status=CASE WHEN NEW.final_rank IS NOT NULL OR NEW.elimination_round_no > 1
        THEN 'QUALIFIED' ELSE 'ELIMINATED' END
  ) THEN
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Standing round-one wins must match persisted round-one participant';
  END IF;
END;

CREATE TRIGGER trg_tournament_final_standing_validate_elimination_update
BEFORE UPDATE ON tournament_final_standing
FOR EACH ROW
BEGIN
  IF NEW.elimination_round_no > 1 AND NOT EXISTS (
    SELECT 1 FROM tournament_bracket_match
    WHERE tournament_id=NEW.tournament_id AND round_no=NEW.elimination_round_no
      AND id=NEW.elimination_match_id AND status='COMPLETED'
      AND loser_registration_id=NEW.registration_id
  ) THEN
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Elimination fact must reference the participant completed loss';
  END IF;
  IF NOT EXISTS (
    SELECT 1 FROM tournament_round_participant
    WHERE tournament_id=NEW.tournament_id AND round_no=1
      AND registration_id=NEW.registration_id AND wins=NEW.round_one_wins
      AND status=CASE WHEN NEW.final_rank IS NOT NULL OR NEW.elimination_round_no > 1
        THEN 'QUALIFIED' ELSE 'ELIMINATED' END
  ) THEN
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Standing round-one wins must match persisted round-one participant';
  END IF;
END;
