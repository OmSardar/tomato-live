-- V1__actors.sql
-- Tomato Live Phase 07: Authentication identities and role-specific actor profiles.
-- Hardened vs. reference package:
--   1. Added updated_at on users and restaurants for auditability (aligned with Phase 06 LLD).
--   2. Removed inline case-sensitive UNIQUE on users.email; replaced by case-insensitive partial unique index uq_users_email_lower in V6.
--   3. Added UNIQUE (id, role) on users + role column with CHECK/composite FK on customers, restaurants, and riders
--      so the database prevents assigning a user to a mismatched or second role profile while keeping inserts omitting role compatible.
--   4. Added non-blank name/email checks.
--   5. PostgreSQL BETWEEN rejects NaN, Infinity, and -Infinity in DOUBLE PRECISION checks.
--      Note: Redis GEO (Web Mercator) only accepts latitude in [-85.05112878, 85.05112878]; CoordinateValidator enforces that bound at the API boundary.

CREATE TABLE users (
    id            uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
    name          text        NOT NULL CHECK (btrim(name) <> ''),
    email         text        CHECK (email IS NULL OR btrim(email) <> ''),
    password_hash text,
    role          text        NOT NULL CHECK (role IN ('CUSTOMER', 'RESTAURANT', 'RIDER', 'ADMIN')),
    enabled       boolean     NOT NULL DEFAULT true,
    created_at    timestamptz NOT NULL DEFAULT now(),
    updated_at    timestamptz NOT NULL DEFAULT now(),
    UNIQUE (id, role)
);

CREATE TABLE customers (
    id         uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id    uuid        NOT NULL UNIQUE,
    role       text        NOT NULL DEFAULT 'CUSTOMER' CHECK (role = 'CUSTOMER'),
    phone      text        CHECK (phone IS NULL OR btrim(phone) <> ''),
    created_at timestamptz NOT NULL DEFAULT now(),
    FOREIGN KEY (user_id, role) REFERENCES users (id, role)
);

CREATE TABLE restaurants (
    id         uuid             PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id    uuid             NOT NULL UNIQUE,
    role       text             NOT NULL DEFAULT 'RESTAURANT' CHECK (role = 'RESTAURANT'),
    name       text             NOT NULL CHECK (btrim(name) <> ''),
    latitude   double precision NOT NULL CHECK (latitude BETWEEN -90 AND 90),
    longitude  double precision NOT NULL CHECK (longitude BETWEEN -180 AND 180),
    enabled    boolean          NOT NULL DEFAULT true,
    created_at timestamptz      NOT NULL DEFAULT now(),
    updated_at timestamptz      NOT NULL DEFAULT now(),
    FOREIGN KEY (user_id, role) REFERENCES users (id, role)
);

CREATE TABLE riders (
    id            uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id       uuid        NOT NULL UNIQUE,
    role          text        NOT NULL DEFAULT 'RIDER' CHECK (role = 'RIDER'),
    capacity      integer     NOT NULL DEFAULT 2 CHECK (capacity > 0),
    active_orders integer     NOT NULL DEFAULT 0 CHECK (active_orders BETWEEN 0 AND capacity),
    enabled       boolean     NOT NULL DEFAULT true,
    created_at    timestamptz NOT NULL DEFAULT now(),
    updated_at    timestamptz NOT NULL DEFAULT now(),
    FOREIGN KEY (user_id, role) REFERENCES users (id, role)
);
