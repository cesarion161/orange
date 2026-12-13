-- Worker images per project: an image_build run kind, the image records, and evidence trials keyed by
-- the image they ran in.
ALTER TABLE runs DROP CONSTRAINT runs_kind_check;
ALTER TABLE runs ADD CONSTRAINT runs_kind_check CHECK (kind IN ('plan', 'implement', 'ci_fix', 'verify',
    'diff_review', 'integrate', 'judge', 'brief', 'chat', 'decide', 'evidence_trial', 'image_build'));

-- task_id is set while the image is only a task's candidate, null once it is the base's.
-- failure_kind unknown is a failure recorded while retrying, before it is known to recur.
-- current_at: when a ready base image last became the one the base's inputs ask for; the newest is current.
CREATE TABLE worker_images (
    id              uuid PRIMARY KEY DEFAULT uuidv7(),
    project_id      uuid NOT NULL REFERENCES projects (id) ON DELETE CASCADE,
    task_id         uuid REFERENCES tasks (id) ON DELETE SET NULL,
    inputs_hash     text NOT NULL,
    variant         text NOT NULL CHECK (variant IN ('plain', 'docker')),
    tag             text NOT NULL,
    source          text NOT NULL,
    base_ref        text NOT NULL,
    base_digest     text,
    head_sha        text,
    notes           jsonb NOT NULL DEFAULT '[]',
    status          text NOT NULL CHECK (status IN ('building', 'retrying', 'ready', 'failed', 'removed')),
    attempts        int NOT NULL DEFAULT 0,
    next_attempt_at timestamptz,
    failure_kind    text CHECK (failure_kind IN ('transient', 'deterministic', 'unknown')),
    log_tail        text,
    run_id          uuid,
    last_used_at    timestamptz,
    current_at      timestamptz,
    created_at      timestamptz NOT NULL DEFAULT now(),
    updated_at      timestamptz NOT NULL DEFAULT now(),
    UNIQUE (project_id, inputs_hash, variant)
);
CREATE INDEX idx_worker_images_open ON worker_images (next_attempt_at) WHERE status IN ('building', 'retrying');
CREATE TRIGGER worker_images_touch BEFORE UPDATE ON worker_images
    FOR EACH ROW EXECUTE FUNCTION touch_updated_at();

CREATE OR REPLACE FUNCTION notify_image_changed() RETURNS trigger AS $$
BEGIN
    IF TG_OP = 'INSERT' OR NEW.status IS DISTINCT FROM OLD.status THEN
        PERFORM pg_notify('image_changed', NEW.project_id::text);
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER worker_images_notify
    AFTER INSERT OR UPDATE ON worker_images
    FOR EACH ROW EXECUTE FUNCTION notify_image_changed();

ALTER TABLE evidence_trials ADD COLUMN image_tag text;
ALTER TABLE evidence_trials DROP CONSTRAINT evidence_trials_project_id_repo_id_head_sha_key;
ALTER TABLE evidence_trials ADD CONSTRAINT evidence_trials_head_image_key
    UNIQUE NULLS NOT DISTINCT (project_id, repo_id, head_sha, image_tag);

-- A head whose worker image does not build is a gap of its own kind (R5 spec §6.5).
ALTER TABLE evidence DROP CONSTRAINT evidence_kind_check;
ALTER TABLE evidence ADD CONSTRAINT evidence_kind_check CHECK (kind IN ('tests', 'build', 'lint', 'custom',
    'diff_review', 'screenshot', 'manual', 'image'));
