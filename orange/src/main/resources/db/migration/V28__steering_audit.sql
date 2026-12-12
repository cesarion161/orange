-- The audit log of what a chat did to a project's setup (orange_set base-branch and done,
-- orange_project_update add_repo): one row per call that acted or tried to, whether the user typed the
-- command (typed) or confirmed it on a card (confirmed), with what undoing it needs. Rows outlive their chat.

CREATE TABLE steering_audit (
    id          UUID PRIMARY KEY DEFAULT uuidv7(),
    chat_id     UUID REFERENCES chats(id) ON DELETE SET NULL,
    run_id      UUID REFERENCES runs(id) ON DELETE SET NULL,
    action_id   UUID REFERENCES chat_actions(id) ON DELETE SET NULL,
    tool        TEXT NOT NULL,
    arguments   JSONB NOT NULL DEFAULT '{}',
    summary     TEXT NOT NULL,
    provenance  TEXT NOT NULL CHECK (provenance IN ('typed', 'confirmed')),
    actor       TEXT NOT NULL,
    status      TEXT NOT NULL CHECK (status IN ('done', 'failed', 'undone')),
    result      TEXT,
    undo        JSONB,                 -- what undoing it needs; null: nothing to undo
    undone_by   TEXT,
    undo_result TEXT,
    undone_at   TIMESTAMPTZ,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at  TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_steering_audit_chat ON steering_audit (chat_id, created_at);
CREATE INDEX idx_steering_audit_created ON steering_audit (created_at DESC);
CREATE TRIGGER steering_audit_touch_updated_at
    BEFORE UPDATE ON steering_audit
    FOR EACH ROW EXECUTE FUNCTION touch_updated_at();
