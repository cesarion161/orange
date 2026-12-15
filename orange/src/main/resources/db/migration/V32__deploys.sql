-- orange deploys itself (R7 spec §5.3): one row per attempt to put a head of the self-deploy project's base
-- branch in production. orange writes the rows up to ready; the supervisor (root, psql) writes deploying,
-- healthy, rolled_back and rollback_failed; deploy.sh writes a laptop row after a healthy deploy of its own.
--   requested → asking → approved → verifying → building → built → draining → ready → deploying → healthy,
--   or dropped, superseded, evidence_failed, build_failed, rolled_back, rollback_failed; laptop.
CREATE TABLE deploys (
    id            uuid PRIMARY KEY DEFAULT uuidv7(),
    -- Null only on a laptop row deploy.sh wrote without knowing the project.
    project_id    uuid REFERENCES projects (id) ON DELETE CASCADE,
    head_sha      text NOT NULL,
    from_sha      text,                           -- the deployed head the diff was read from; null when unknown
    status        text NOT NULL CHECK (status IN ('requested', 'asking', 'approved', 'verifying', 'building',
                      'built', 'draining', 'ready', 'deploying', 'healthy', 'dropped', 'superseded',
                      'evidence_failed', 'build_failed', 'rolled_back', 'rollback_failed', 'laptop')),
    reason        text,                           -- auto, unknown_base, migration, guard, ask (the first that applies)
    approved_by   text CHECK (approved_by IN ('rule', 'item')),
    attention_id  uuid,                           -- the deploy_approval item, when it asked
    has_migration boolean NOT NULL DEFAULT false,  -- the diff changes a migration (or could not be read)
    jar_path      text,
    jar_sha256    text,
    run_id        uuid REFERENCES runs (id) ON DELETE SET NULL,   -- the build
    dump_path     text,
    note          text,
    approved_at   timestamptz,
    deployed_at   timestamptz,                    -- when it became healthy (or laptop)
    created_at    timestamptz NOT NULL DEFAULT now(),
    updated_at    timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX idx_deploys_open ON deploys (status, created_at)
    WHERE status IN ('requested', 'asking', 'approved', 'verifying', 'building', 'built', 'draining', 'ready',
                     'deploying');
CREATE INDEX idx_deploys_deployed ON deploys (project_id, deployed_at DESC)
    WHERE status IN ('healthy', 'laptop');
CREATE INDEX idx_deploys_project ON deploys (project_id, created_at DESC);
-- A newer head supersedes a waiting one: one requested or asking deploy per project.
CREATE UNIQUE INDEX deploys_one_waiting ON deploys (project_id) WHERE status IN ('requested', 'asking');
-- Only one deploy is past approved at a time (§5.2).
CREATE UNIQUE INDEX deploys_one_in_flight ON deploys ((true))
    WHERE status IN ('verifying', 'building', 'built', 'draining', 'ready', 'deploying');
CREATE TRIGGER deploys_touch_updated_at
    BEFORE UPDATE ON deploys
    FOR EACH ROW EXECUTE FUNCTION touch_updated_at();

-- The deployed head is the newest healthy or laptop row: deployed_at is set when a row gets there, whoever
-- writes it (orange, the supervisor's psql, deploy.sh).
CREATE OR REPLACE FUNCTION deploys_mark_deployed() RETURNS trigger AS $$
BEGIN
    IF NEW.status IN ('healthy', 'laptop') AND NEW.deployed_at IS NULL THEN
        NEW.deployed_at := now();
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER deploys_deployed_at
    BEFORE INSERT OR UPDATE ON deploys
    FOR EACH ROW EXECUTE FUNCTION deploys_mark_deployed();

-- A head nobody verified gets a verify of its own, owned by the deploy (R7-1): evidence of a task, a session
-- or a deploy.
ALTER TABLE evidence ADD COLUMN deploy_id uuid REFERENCES deploys (id) ON DELETE CASCADE;
ALTER TABLE evidence DROP CONSTRAINT evidence_owner;
ALTER TABLE evidence ADD CONSTRAINT evidence_owner CHECK (num_nonnulls(task_id, session_id, deploy_id) = 1);
CREATE INDEX idx_evidence_deploy ON evidence (deploy_id) WHERE deploy_id IS NOT NULL;

-- The deploy's build (R7 spec §5.4): a run kind of its own.
ALTER TABLE runs DROP CONSTRAINT runs_kind_check;
ALTER TABLE runs ADD CONSTRAINT runs_kind_check CHECK (kind IN ('plan', 'implement', 'ci_fix', 'verify',
    'diff_review', 'integrate', 'judge', 'brief', 'chat', 'decide', 'evidence_trial', 'image_build', 'deploy_build'));
