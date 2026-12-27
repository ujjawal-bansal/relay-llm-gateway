CREATE EXTENSION IF NOT EXISTS vector;
CREATE TABLE IF NOT EXISTS requests (
    id text PRIMARY KEY, ts bigint NOT NULL, team text NOT NULL, model text NOT NULL,
    status int NOT NULL, latency bigint NOT NULL, cost bigint NOT NULL, saved bigint NOT NULL,
    cache text NOT NULL, score double precision NOT NULL, prompt text, version int, rating int,
    payload jsonb NOT NULL
);
CREATE INDEX IF NOT EXISTS requests_time ON requests(ts DESC);
CREATE INDEX IF NOT EXISTS requests_team ON requests(team,ts DESC);
CREATE TABLE IF NOT EXISTS prompts (
    name text NOT NULL, version integer NOT NULL, body text NOT NULL, created bigint NOT NULL,
    PRIMARY KEY (name, version)
);
CREATE TABLE IF NOT EXISTS experiments (
    name text PRIMARY KEY, control int NOT NULL, variant int NOT NULL, percent int NOT NULL
);
CREATE TABLE IF NOT EXISTS answers (
    scope text NOT NULL, embedding vector NOT NULL, answer text NOT NULL,
    input int NOT NULL, output int NOT NULL, created timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS answer_scope ON answers(scope,created);
CREATE TABLE IF NOT EXISTS options (id text PRIMARY KEY, value double precision NOT NULL);
