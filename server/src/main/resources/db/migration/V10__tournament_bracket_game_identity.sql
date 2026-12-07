-- A bracket match owns its game identity independently from Round-1 challenges.
-- The original snapshot is retained so create retries can be validated after play mutates the live game.
ALTER TABLE tournament_bracket_match
  ADD UNIQUE KEY uq_tournament_bracket_match_game_identity (id,public_game_id,game_id);

CREATE TABLE tournament_bracket_game_identity (
  bracket_match_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  public_game_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  game_id BIGINT UNSIGNED NOT NULL,
  initial_snapshot_json JSON NOT NULL,
  created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY (bracket_match_id),
  UNIQUE KEY uq_tournament_bracket_game_identity_public_id (public_game_id),
  UNIQUE KEY uq_tournament_bracket_game_identity_game_id (game_id),
  CONSTRAINT fk_tournament_bracket_game_identity_match
    FOREIGN KEY (bracket_match_id,public_game_id,game_id)
    REFERENCES tournament_bracket_match(id,public_game_id,game_id),
  CONSTRAINT fk_tournament_bracket_game_identity_game
    FOREIGN KEY (game_id,public_game_id) REFERENCES game_match(id,public_id),
  CHECK (public_game_id REGEXP '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'),
  CHECK (JSON_UNQUOTE(JSON_EXTRACT(initial_snapshot_json, '$.id')) = public_game_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
