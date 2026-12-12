-- Independent phone possession verification (PHONE-01-B).
-- No plaintext phone number, OTP, provider token or provider subject is stored.
-- phone_digest = HMAC-SHA256(shared-contacts key, key_version || ':' || E.164), the shared-contact identifier.

-- Single row naming the HMAC key version every stored association uses. The foreign key below makes
-- associations under two key versions impossible, so the unique digest cannot be bypassed by a key rotation.
CREATE TABLE IF NOT EXISTS phone_verification_key_state (
    id smallint PRIMARY KEY CHECK (id = 1),
    key_version integer NOT NULL UNIQUE CHECK (key_version > 0)
);

CREATE TABLE IF NOT EXISTS phone_verifications (
    user_id uuid PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
    phone_digest bytea NOT NULL UNIQUE CHECK (octet_length(phone_digest) = 32),
    key_version integer NOT NULL REFERENCES phone_verification_key_state(key_version),
    provider varchar(32) NOT NULL CHECK (provider IN ('FIREBASE')),
    region_code varchar(2) NOT NULL,
    last_digits varchar(2) NOT NULL,
    verified_at timestamp with time zone NOT NULL
);

-- open_owner_id equals user_id while the attempt is open and is NULL once closed; its unique constraint
-- allows at most one open attempt per account across concurrent requests and instances.
CREATE TABLE IF NOT EXISTS phone_verification_attempts (
    id uuid PRIMARY KEY,
    user_id uuid NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    open_owner_id uuid UNIQUE,
    phone_digest bytea NOT NULL CHECK (octet_length(phone_digest) = 32),
    key_version integer NOT NULL CHECK (key_version > 0),
    created_at timestamp with time zone NOT NULL,
    expires_at timestamp with time zone NOT NULL,
    closed_at timestamp with time zone,
    outcome varchar(20) CHECK (outcome IN ('COMPLETED', 'SUPERSEDED', 'REMOVED', 'ACCOUNT_DELETED')),
    CHECK (expires_at > created_at),
    CHECK (open_owner_id IS NULL OR open_owner_id = user_id),
    CHECK ((open_owner_id IS NULL) = (closed_at IS NOT NULL)),
    CHECK ((closed_at IS NULL) = (outcome IS NULL))
);
CREATE INDEX IF NOT EXISTS idx_phone_verification_attempts_owner_created
    ON phone_verification_attempts(user_id, created_at);
CREATE INDEX IF NOT EXISTS idx_phone_verification_attempts_created
    ON phone_verification_attempts(created_at);

-- Consumed provider authentication events (replay guard). The key is a SHA-256 digest of the provider
-- subject and authentication time, retained only while that event could otherwise still be accepted.
CREATE TABLE IF NOT EXISTS phone_verification_proof_events (
    event_digest bytea PRIMARY KEY CHECK (octet_length(event_digest) = 32),
    retain_until timestamp with time zone NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_phone_verification_proof_events_retain
    ON phone_verification_proof_events(retain_until);
