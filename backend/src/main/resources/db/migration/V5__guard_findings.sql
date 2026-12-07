-- Phase 5: what the review guards found in the final diff (README section 9).
CREATE TABLE guard_finding (
    id         UUID PRIMARY KEY,
    run_id     UUID        NOT NULL REFERENCES run (id) ON DELETE CASCADE,
    rule       TEXT        NOT NULL,
    severity   TEXT        NOT NULL,
    path       TEXT        NOT NULL,
    detail     TEXT        NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX guard_finding_run_idx ON guard_finding (run_id);
