-- A chat run may set its chat's title once (steering-chats spec §6.2, chat_title).
ALTER TABLE chats ADD COLUMN title_set BOOLEAN NOT NULL DEFAULT FALSE;
