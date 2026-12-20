-- Authentication: a password hash and a role per user.
--
-- password_hash is nullable on purpose. The seeded demo users (V2) get no password, so they can never log in;
-- only accounts created through registration or the admin bootstrap have one. BCrypt hashes are 60 characters;
-- 100 leaves room to move to a longer format (e.g. a {bcrypt} prefix or argon2) without another migration.
ALTER TABLE users ADD COLUMN password_hash VARCHAR(100);

-- The DEFAULT fills the role of existing rows; the CHECK keeps any other value out, even from manual SQL
ALTER TABLE users ADD COLUMN role VARCHAR(10) NOT NULL DEFAULT 'USER'
    CONSTRAINT users_role_check CHECK (role IN ('USER', 'ADMIN'));

-- V1's UNIQUE(email) is case-sensitive, so Alice@x.com and alice@x.com could both register. The app stores emails
-- lower-cased, and this index makes the database enforce that rule even for rows written some other way.
-- Login looks users up by lower(email), so this index also serves that query.
CREATE UNIQUE INDEX ux_users_email_lower ON users (lower(email));
