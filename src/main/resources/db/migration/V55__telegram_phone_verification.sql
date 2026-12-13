ALTER TABLE phone_verifications DROP CONSTRAINT phone_verifications_provider_check;
ALTER TABLE phone_verifications ADD CONSTRAINT phone_verifications_provider_check
    CHECK (provider IN ('FIREBASE', 'TELEGRAM'));

ALTER TABLE phone_verification_attempts
    ADD COLUMN provider varchar(32) NOT NULL DEFAULT 'FIREBASE' CHECK (provider IN ('FIREBASE', 'TELEGRAM'));
ALTER TABLE phone_verification_attempts
    ADD COLUMN exchange_reserved boolean NOT NULL DEFAULT false CHECK (NOT exchange_reserved OR provider = 'TELEGRAM');
