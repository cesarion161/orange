-- The judge's answers to a session are no longer project decisions (R7 spec 5.8.1): they were
-- read back as the project's own word. The verdicts table is the record of answers. Earlier ones
-- are dropped, not deleted; orange's decisions that carry no session (evidence trials) stay.
UPDATE space_items
   SET status = 'dropped'
 WHERE kind = 'decision'
   AND author_kind = 'orange'
   AND session_id IS NOT NULL
   AND status = 'active';
