CREATE TABLE user_matchmaking_preferences (
    user_id uuid PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
    prefer_verified_phone boolean NOT NULL DEFAULT false
);
