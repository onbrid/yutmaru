-- Round-one result ledger. Public game UUIDs remain the client-facing key;
-- game_id is the private BIGINT game_match primary key.
-- The tournament identity mapping is the authoritative challenge/public-game pair.
ALTER TABLE tournament_game_identity
  ADD UNIQUE KEY uq_tournament_game_identity_challenge_public (challenge_id, public_game_id);

ALTER TABLE tournament_challenge
  ADD UNIQUE KEY uq_tournament_challenge_id_tournament_round (id, tournament_id, round_no);

CREATE TABLE tournament_match_game (
  challenge_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  public_game_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  game_id BIGINT UNSIGNED NOT NULL,
  tournament_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  round_no SMALLINT UNSIGNED NOT NULL,
  winner_registration_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  loser_registration_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  game_version BIGINT UNSIGNED NOT NULL,
  game_ended_at DATETIME(6) NOT NULL,
  consumed_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY (challenge_id),
  UNIQUE KEY uq_tournament_match_game_challenge_public (challenge_id, public_game_id),
  UNIQUE KEY uq_tournament_match_game_public_id (public_game_id),
  UNIQUE KEY uq_tournament_match_game_game_id (game_id),
  KEY ix_tournament_match_game_winner (tournament_id, round_no, winner_registration_id),
  KEY ix_tournament_match_game_loser (tournament_id, round_no, loser_registration_id),
  CONSTRAINT fk_tournament_match_game_challenge_round
    FOREIGN KEY (challenge_id, tournament_id, round_no)
    REFERENCES tournament_challenge(id, tournament_id, round_no),
  CONSTRAINT fk_tournament_match_game_identity
    FOREIGN KEY (challenge_id, public_game_id)
    REFERENCES tournament_game_identity(challenge_id, public_game_id),
  CONSTRAINT fk_tournament_match_game_persisted_public_id
    FOREIGN KEY (game_id, public_game_id)
    REFERENCES game_match(id, public_id),
  CONSTRAINT fk_tournament_match_game_winner
    FOREIGN KEY (tournament_id, round_no, winner_registration_id)
    REFERENCES tournament_round_participant(tournament_id, round_no, registration_id),
  CONSTRAINT fk_tournament_match_game_loser
    FOREIGN KEY (tournament_id, round_no, loser_registration_id)
    REFERENCES tournament_round_participant(tournament_id, round_no, registration_id),
  CHECK (round_no = 1),
  CHECK (winner_registration_id <> loser_registration_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
