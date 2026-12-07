-- Store the API UUID alongside the internal numeric game_match primary key.
-- V1-V5 remain immutable; existing snapshots are backfilled from their public state.
ALTER TABLE game_match
  ADD COLUMN public_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL AFTER id;

UPDATE game_match
SET public_id = JSON_UNQUOTE(JSON_EXTRACT(state_json, '$.id'))
WHERE JSON_UNQUOTE(JSON_EXTRACT(state_json, '$.id')) IS NOT NULL;

ALTER TABLE game_match
  MODIFY COLUMN public_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  ADD UNIQUE KEY uq_game_match_public_id (public_id),
  ADD UNIQUE KEY uq_game_match_id_public_id (id,public_id),
  ADD CONSTRAINT chk_game_match_public_id_uuid
    CHECK (public_id REGEXP '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'),
  ADD CONSTRAINT chk_game_match_public_id_matches_state
    CHECK (JSON_UNQUOTE(JSON_EXTRACT(state_json, '$.id')) = public_id);

ALTER TABLE tournament_game_identity
  ADD CONSTRAINT fk_tournament_game_identity_match_public_id
    FOREIGN KEY (game_id,public_game_id) REFERENCES game_match(id,public_id);
