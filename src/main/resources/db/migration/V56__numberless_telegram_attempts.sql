ALTER TABLE phone_verification_attempts ALTER COLUMN phone_digest DROP NOT NULL;
ALTER TABLE phone_verification_attempts ADD CONSTRAINT phone_attempt_digest_required
    CHECK (phone_digest IS NOT NULL OR provider = 'TELEGRAM');
