ALTER TABLE profiles ADD COLUMN IF NOT EXISTS song_revision BIGINT NOT NULL DEFAULT 0;
CREATE TABLE IF NOT EXISTS favorite_song (
 profile_id UUID PRIMARY KEY REFERENCES profiles(id) ON DELETE CASCADE,
 revision UUID NOT NULL,
 video_id VARCHAR(11) NOT NULL,
 title VARCHAR(256) NOT NULL,
 channel_title VARCHAR(256) NOT NULL,
 embeddable BOOLEAN NOT NULL,
 validated_at TIMESTAMP WITH TIME ZONE NOT NULL
);
CREATE INDEX IF NOT EXISTS favorite_song_due ON favorite_song(validated_at, profile_id);
CREATE TABLE IF NOT EXISTS music_budget_lock (id INTEGER PRIMARY KEY);
INSERT INTO music_budget_lock SELECT 1 WHERE NOT EXISTS (SELECT 1 FROM music_budget_lock);
CREATE TABLE IF NOT EXISTS music_budget (
 budget_day DATE NOT NULL,
 bucket VARCHAR(64) NOT NULL,
 used INTEGER NOT NULL,
 lease_until TIMESTAMP WITH TIME ZONE,
 PRIMARY KEY (budget_day, bucket)
);
