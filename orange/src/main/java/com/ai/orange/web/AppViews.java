package com.ai.orange.web;

import com.ai.orange.chat.AuditEntry;
import com.ai.orange.chat.Chat;
import com.ai.orange.chat.ChatAction;
import com.ai.orange.chat.ChatEvents;
import com.ai.orange.chat.ChatMessage;
import com.ai.orange.chat.ChatRepository.ChatListRow;
import com.ai.orange.json.Json;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * How chats, messages and actions look to the web app: snake_case names, ids and times as strings,
 * like the rest of the API ({@code SpaceViews}), so a view renders the same through any JSON mapper.
 */
final class AppViews {

    /** A list row's last line is the first line of the last message, cut to this. */
    static final int LAST_LINE_MAX = 200;

    private AppViews() {}

    private static String str(Object value) {
        return value == null ? null : value.toString();
    }

    static Map<String, Object> chat(Chat c) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", str(c.id()));
        m.put("title", c.title());
        m.put("origin", c.origin());
        m.put("status", c.status());
        m.put("attention_id", str(c.attentionId()));
        m.put("brief_id", str(c.briefId()));
        m.put("project_id", str(c.projectId()));
        m.put("last_message_at", str(c.lastMessageAt()));
        m.put("created_at", str(c.createdAt()));
        return m;
    }

    static Map<String, Object> row(ChatListRow r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", str(r.chat().id()));
        m.put("title", r.chat().title());
        m.put("origin", r.chat().origin());
        m.put("needs_you", r.needsYou());
        m.put("urgency", r.itemUrgency());
        m.put("last_line", lastLine(r.lastLine()));
        m.put("last_message_at", str(r.chat().lastMessageAt()));
        return m;
    }

    static Map<String, Object> message(ChatMessage msg) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", str(msg.id()));
        m.put("chat_id", str(msg.chatId()));
        m.put("author", msg.author());
        m.put("body", msg.body());
        m.put("status", msg.status());
        m.put("run_id", str(msg.runId()));
        m.put("created_at", str(msg.createdAt()));
        return m;
    }

    static Map<String, Object> action(ChatAction a) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", str(a.id()));
        m.put("chat_id", str(a.chatId()));
        m.put("tool", a.tool());
        m.put("arguments", a.arguments() == null ? null : Json.mapper().convertValue(a.arguments(), Object.class));
        m.put("summary", a.summary());
        m.put("status", a.status());
        m.put("result", a.result());
        m.put("created_at", str(a.createdAt()));
        return m;
    }

    /** An audit log entry; {@code undoable} says whether the Undo button shows. */
    static Map<String, Object> audit(AuditEntry e) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", str(e.id()));
        m.put("chat_id", str(e.chatId()));
        m.put("tool", e.tool());
        m.put("summary", e.summary());
        m.put("provenance", e.provenance());
        m.put("actor", e.actor());
        m.put("status", e.status());
        m.put("result", e.result());
        m.put("undoable", e.undoable());
        m.put("undone_by", e.undoneBy());
        m.put("undo_result", e.undoResult());
        m.put("undone_at", str(e.undoneAt()));
        m.put("created_at", str(e.createdAt()));
        return m;
    }

    /** A live event's SSE name and its data. */
    static Map.Entry<String, Map<String, Object>> event(ChatEvents.ChatEvent e) {
        return switch (e) {
            case ChatEvents.ListChanged(var chatId) -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("chat_id", str(chatId));
                yield Map.entry("list", m);
            }
            case ChatEvents.Message(var msg) -> Map.entry("message", message(msg));
            case ChatEvents.Chunk(var chatId, var messageId, var text) -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("chat_id", str(chatId));
                m.put("message_id", str(messageId));
                m.put("text", text);
                yield Map.entry("chunk", m);
            }
            case ChatEvents.Action(var a) -> Map.entry("action", action(a));
            case ChatEvents.Audit(var a) -> Map.entry("audit", audit(a));
        };
    }

    private static final Pattern FENCE = Pattern.compile("^(```|~~~).*");
    private static final Pattern BLOCK_MARK =
            Pattern.compile("^(#{1,6}\\s+|>\\s*|[-*+]\\s+|\\d+[.)]\\s+)+");
    private static final Pattern LINK = Pattern.compile("!?\\[([^\\]]*)]\\([^)]*\\)");
    private static final Pattern EMPHASIS = Pattern.compile("\\*\\*|__|~~|`");
    private static final Pattern STAR = Pattern.compile("(?<![\\w*])\\*(\\S[^*]*?)\\*(?![\\w*])");

    /**
     * The list's preview of a message: its first line that is not a code fence, without simple markdown
     * markers (headings, quotes, list marks, emphasis, code ticks, links and images keep their text), cut
     * at {@link #LAST_LINE_MAX} characters.
     */
    static String lastLine(String body) {
        if (body == null) return null;
        String line = body.strip().lines().map(String::strip).filter(l -> !FENCE.matcher(l).matches())
                .findFirst().orElse("");
        line = BLOCK_MARK.matcher(line).replaceFirst("");
        line = LINK.matcher(line).replaceAll("$1");
        line = EMPHASIS.matcher(line).replaceAll("");
        line = STAR.matcher(line).replaceAll("$1").strip();
        return line.length() <= LAST_LINE_MAX ? line : line.substring(0, LAST_LINE_MAX);
    }
}
