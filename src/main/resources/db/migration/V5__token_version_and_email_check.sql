-- Logout and token revocation, plus database enforcement of the normalized email format.
--
-- token_version is copied into every access token. Each request compares the token's value with this column,
-- and logout increments it, so every token issued before the logout stops working at once. One integer per user;
-- nothing to clean up, unlike a table of revoked tokens.
ALTER TABLE users ADD COLUMN token_version INTEGER NOT NULL DEFAULT 0;

-- V4's unique index on lower(email) stops case-only duplicates. This CHECK goes further: the stored value must
-- already be trimmed and lower-cased, exactly what the service writes, so a row inserted by hand or by a future
-- code path can't bypass normalization. Seeded (V2) and registered emails already comply, so it validates cleanly.
ALTER TABLE users ADD CONSTRAINT users_email_normalized_check CHECK (email = lower(btrim(email)));
