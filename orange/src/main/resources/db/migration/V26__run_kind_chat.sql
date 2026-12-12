-- A steering chat's reply is a run of its own kind (steering chats spec §6.3).
ALTER TABLE runs DROP CONSTRAINT runs_kind_check;
ALTER TABLE runs ADD CONSTRAINT runs_kind_check CHECK (kind IN ('plan', 'implement', 'ci_fix', 'verify',
    'diff_review', 'integrate', 'judge', 'brief', 'chat'));
