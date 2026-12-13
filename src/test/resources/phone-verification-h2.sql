-- The empty H2 fixture gives V53's inline CHECK a generated name. Recreate
-- that column with PostgreSQL's constraint name before applying the real V55.
ALTER TABLE phone_verifications DROP COLUMN provider;
ALTER TABLE phone_verifications ADD COLUMN provider varchar(32) NOT NULL
    CONSTRAINT phone_verifications_provider_check CHECK (provider IN ('FIREBASE'));
