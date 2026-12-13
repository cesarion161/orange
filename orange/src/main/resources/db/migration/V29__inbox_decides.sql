-- orange decides its own inbox: a decide run, an evidence trial run, plans that wait on a decision,
-- a count of automatic unsticks, a rationale on answered items, and the trials themselves.
ALTER TABLE runs DROP CONSTRAINT runs_kind_check;
ALTER TABLE runs ADD CONSTRAINT runs_kind_check CHECK (kind IN ('plan', 'implement', 'ci_fix', 'verify',
    'diff_review', 'integrate', 'judge', 'brief', 'chat', 'decide', 'evidence_trial'));

ALTER TABLE plans DROP CONSTRAINT plans_status_check;
ALTER TABLE plans ADD CONSTRAINT plans_status_check
    CHECK (status IN ('planning', 'asking', 'deciding', 'dispatched', 'dropped', 'failed'));
DROP INDEX idx_plans_open;
CREATE INDEX idx_plans_open ON plans (status) WHERE status IN ('planning', 'asking', 'deciding');

ALTER TABLE tasks ADD COLUMN auto_unstick int NOT NULL DEFAULT 0;
ALTER TABLE attention_items ADD COLUMN rationale text;

CREATE TABLE evidence_trials (
    id          uuid PRIMARY KEY DEFAULT uuidv7(),
    project_id  uuid NOT NULL REFERENCES projects (id),
    repo_id     uuid NOT NULL REFERENCES repos (id),
    head_sha    text NOT NULL,
    commands    jsonb NOT NULL,
    result      text NOT NULL CHECK (result IN ('running', 'passed', 'failed', 'unavailable')),
    output_tail text,
    run_id      uuid,
    created_at  timestamptz NOT NULL DEFAULT now(),
    updated_at  timestamptz NOT NULL DEFAULT now(),
    UNIQUE (project_id, repo_id, head_sha)
);
CREATE TRIGGER evidence_trials_touch BEFORE UPDATE ON evidence_trials
    FOR EACH ROW EXECUTE FUNCTION touch_updated_at();
