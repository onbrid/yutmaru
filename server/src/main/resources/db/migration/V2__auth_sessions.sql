-- Additive D01 session storage. Application and database session timestamps are UTC.
CREATE TABLE app_session (
  token_digest BINARY(32) NOT NULL,
  user_id BIGINT UNSIGNED NOT NULL,
  created_at DATETIME(6) NOT NULL,
  expires_at DATETIME(6) NOT NULL,
  revoked_at DATETIME(6) NULL,
  PRIMARY KEY (token_digest),
  CONSTRAINT fk_app_session_user FOREIGN KEY (user_id) REFERENCES app_user(id),
  KEY ix_app_session_user_expiry (user_id, expires_at),
  CHECK (expires_at > created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
