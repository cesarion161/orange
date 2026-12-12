-- Steering chats (steering-chats spec §6.1): threads the user and orange talk in, their messages, and the
-- pending confirmations of actions a chat run proposed. Plus the web app's sessions.

CREATE TABLE chats (
    id              UUID PRIMARY KEY DEFAULT uuidv7(),
    title           TEXT NOT NULL,
    origin          TEXT NOT NULL CHECK (origin IN ('user', 'orange')),
    status          TEXT NOT NULL DEFAULT 'active' CHECK (status IN ('active', 'archived')),
    attention_id    UUID UNIQUE REFERENCES attention_items(id) ON DELETE SET NULL,
    brief_id        UUID UNIQUE REFERENCES briefs(id) ON DELETE SET NULL,
    project_id      UUID REFERENCES projects(id) ON DELETE SET NULL,
    last_message_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_chats_status_last ON chats (status, last_message_at DESC);
CREATE TRIGGER chats_touch_updated_at
    BEFORE UPDATE ON chats
    FOR EACH ROW EXECUTE FUNCTION touch_updated_at();

CREATE OR REPLACE FUNCTION notify_chat_changed() RETURNS trigger AS $$
BEGIN
    PERFORM pg_notify('chat_changed', NEW.id::text);
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER chats_notify
    AFTER INSERT OR UPDATE ON chats
    FOR EACH ROW EXECUTE FUNCTION notify_chat_changed();

-- author: orange is text orange wrote by rule, assistant is a chat run's reply.
CREATE TABLE chat_messages (
    id         UUID PRIMARY KEY DEFAULT uuidv7(),
    chat_id    UUID NOT NULL REFERENCES chats(id) ON DELETE CASCADE,
    author     TEXT NOT NULL CHECK (author IN ('user', 'orange', 'assistant')),
    body       TEXT NOT NULL,
    run_id     UUID REFERENCES runs(id) ON DELETE SET NULL,
    status     TEXT NOT NULL DEFAULT 'complete' CHECK (status IN ('complete', 'streaming', 'failed')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_chat_messages_chat ON chat_messages (chat_id, created_at);
CREATE INDEX idx_chat_messages_streaming ON chat_messages (status) WHERE status = 'streaming';

CREATE OR REPLACE FUNCTION notify_chat_message() RETURNS trigger AS $$
BEGIN
    PERFORM pg_notify('chat_message', NEW.chat_id::text);
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER chat_messages_notify
    AFTER INSERT OR UPDATE ON chat_messages
    FOR EACH ROW EXECUTE FUNCTION notify_chat_message();

CREATE TABLE chat_actions (
    id         UUID PRIMARY KEY DEFAULT uuidv7(),
    chat_id    UUID NOT NULL REFERENCES chats(id) ON DELETE CASCADE,
    run_id     UUID REFERENCES runs(id) ON DELETE SET NULL,
    tool       TEXT NOT NULL,
    arguments  JSONB NOT NULL DEFAULT '{}',
    summary    TEXT NOT NULL,
    status     TEXT NOT NULL DEFAULT 'pending' CHECK (status IN ('pending', 'confirmed', 'declined', 'expired')),
    result     TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_chat_actions_chat ON chat_actions (chat_id);
CREATE INDEX idx_chat_actions_pending ON chat_actions (status) WHERE status = 'pending';
CREATE TRIGGER chat_actions_touch_updated_at
    BEFORE UPDATE ON chat_actions
    FOR EACH ROW EXECUTE FUNCTION touch_updated_at();

-- The web app's login sessions; only the hash of the cookie's id is stored.
CREATE TABLE web_sessions (
    id_hash      TEXT PRIMARY KEY,
    user_agent   TEXT,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    last_used_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
