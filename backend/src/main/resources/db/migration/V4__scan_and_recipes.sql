-- Phase 3: scan results, recipe steps and the files each change touched (README section 9).

CREATE TABLE scan_result (
    run_id         UUID PRIMARY KEY REFERENCES run (id) ON DELETE CASCADE,
    eligible       BOOLEAN     NOT NULL,
    reason         TEXT,
    experimental   BOOLEAN     NOT NULL DEFAULT FALSE,
    boot_version   TEXT,
    java_version   INT,
    modules        JSONB       NOT NULL DEFAULT '[]',
    starters       JSONB       NOT NULL DEFAULT '[]',
    docker_tests   BOOLEAN     NOT NULL DEFAULT FALSE,
    difficulty     TEXT        NOT NULL,
    -- [{id, title, detail, evidence: [path]}]: behavior changes the build cannot detect.
    review_by_hand JSONB       NOT NULL DEFAULT '[]',
    not_verified   JSONB       NOT NULL DEFAULT '[]',
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Not in the README data model: one row per OpenRewrite step, with the commit it produced.
CREATE TABLE recipe_step (
    id          UUID PRIMARY KEY,
    run_id      UUID        NOT NULL REFERENCES run (id) ON DELETE CASCADE,
    step        TEXT        NOT NULL,
    recipe      TEXT        NOT NULL,
    outcome     TEXT        NOT NULL,
    exit_code   INT,
    duration_ms BIGINT      NOT NULL,
    -- Null when the step changed nothing or failed.
    commit_sha  TEXT,
    log_path    TEXT,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX recipe_step_run_idx ON recipe_step (run_id, created_at);

-- README's change table. diff_stats is split into insertions and deletions; change_type and
-- commit_sha say which commit touched the file and how.
CREATE TABLE change (
    id          UUID PRIMARY KEY,
    run_id      UUID        NOT NULL REFERENCES run (id) ON DELETE CASCADE,
    source      TEXT        NOT NULL,
    commit_sha  TEXT        NOT NULL,
    path        TEXT        NOT NULL,
    old_path    TEXT        NOT NULL,
    change_type TEXT        NOT NULL,
    insertions  INT         NOT NULL,
    deletions   INT         NOT NULL,
    reason      TEXT,
    risk        TEXT,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX change_run_idx ON change (run_id, created_at);
