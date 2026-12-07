-- Stable tournament challenge -> public UUID -> internal game_match ID mapping.
-- Public clients continue to use the UUID stored in game_match.state_json;
-- the numeric game_match.id remains an internal persistence key.
CREATE TABLE IF NOT EXISTS tournament_game_identity (
  challenge_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  public_game_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  game_id BIGINT UNSIGNED NOT NULL,
  created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY (challenge_id),
  UNIQUE KEY uq_tournament_game_identity_public_id (public_game_id),
  UNIQUE KEY uq_tournament_game_identity_game_id (game_id),
  CONSTRAINT fk_tournament_game_identity_challenge
    FOREIGN KEY (challenge_id) REFERENCES tournament_challenge(id),
  CONSTRAINT fk_tournament_game_identity_match
    FOREIGN KEY (game_id) REFERENCES game_match(id),
  CHECK (public_game_id REGEXP '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$')
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- Preserve every tournament game linked by V4 before the public identity table
-- existed. Nullable game links are intentionally skipped. Every non-null link
-- is attempted: a missing or invalid snapshot UUID violates this table's NOT
-- NULL/CHECK constraints and fails Flyway instead of silently omitting legacy data.
INSERT INTO tournament_game_identity (challenge_id, public_game_id, game_id)
SELECT challenge.id,
       JSON_UNQUOTE(JSON_EXTRACT(game_match.state_json, '$.id')),
       challenge.game_id
FROM tournament_challenge AS challenge
JOIN game_match
  ON game_match.id = challenge.game_id
WHERE challenge.game_id IS NOT NULL
ORDER BY challenge.id
;
