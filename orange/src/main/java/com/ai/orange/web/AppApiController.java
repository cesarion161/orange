package com.ai.orange.web;

import com.ai.orange.chat.Chat;
import com.ai.orange.chat.ChatActions;
import com.ai.orange.chat.SteeringAudit;
import com.ai.orange.chat.SteeringAuditRepository;
import com.ai.orange.chat.ChatEvents;
import com.ai.orange.chat.ChatRepository;
import com.ai.orange.chat.ChatService;
import com.ai.orange.config.ApiToken;
import com.ai.orange.json.Json;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The web app's JSON API (steering-chats spec §8): sign-in, the chats, their messages and the
 * actions that wait for a confirmation. Who may call it is decided in the security chain
 * ({@code SecurityConfig}, {@link WebSessionFilter}); the live updates are {@link AppStreamController}.
 */
@RestController
@RequestMapping("/app/api")
public class AppApiController {

    /** The most chats one list returns. */
    static final int LIST_MAX = 200;
    /** The longest message the app may send. */
    static final int MESSAGE_MAX = 100_000;
    /** The most audit log entries one list returns. */
    static final int AUDIT_MAX = 200;

    private final WebSessions sessions;
    private final ApiToken apiToken;
    private final ChatRepository chats;
    private final ChatService service;
    private final ChatActions actions;
    private final ChatEvents events;
    private final SteeringAudit audit;
    private final SteeringAuditRepository auditLog;

    public AppApiController(WebSessions sessions, ApiToken apiToken, ChatRepository chats, ChatService service,
                            ChatActions actions, ChatEvents events, SteeringAudit audit,
                            SteeringAuditRepository auditLog) {
        this.audit = audit;
        this.auditLog = auditLog;
        this.sessions = sessions;
        this.apiToken = apiToken;
        this.chats = chats;
        this.service = service;
        this.actions = actions;
        this.events = events;
    }

    /**
     * Body {@code {"token": "<the API token>"}}: 204 with the session cookie, or 403. With no API token
     * configured the app is open: 204 without a cookie.
     */
    @PostMapping("/login")
    public ResponseEntity<Object> login(@RequestBody(required = false) String body, HttpServletRequest request) {
        if (!apiToken.configured()) return ResponseEntity.noContent().build();
        // Read here, not by the JSON converter: its parse errors are logged and may quote the token.
        String token;
        try {
            JsonNode node = body == null ? null : Json.mapper().readTree(body);
            token = node != null && node.path("token").isTextual() ? node.path("token").asText() : null;
        } catch (JsonProcessingException e) {
            return ResponseEntity.badRequest().body(Map.of("error", "the body is {\"token\": \"<orange's API token>\"}"));
        }
        Optional<ResponseCookie> cookie = sessions.signIn(token, request.getHeader(HttpHeaders.USER_AGENT));
        if (cookie.isEmpty()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("error", "that is not orange's API token"));
        }
        return ResponseEntity.noContent().header(HttpHeaders.SET_COOKIE, cookie.get().toString()).build();
    }

    /** Ends this browser's session and clears its cookie. */
    @PostMapping("/logout")
    public ResponseEntity<Void> logout(HttpServletRequest request) {
        return ResponseEntity.noContent().header(HttpHeaders.SET_COOKIE, sessions.signOut(request).toString()).build();
    }

    /** 200 while signed in (or open); the security chain answers 401 otherwise. */
    @GetMapping("/me")
    public Map<String, Object> me(HttpServletRequest request) {
        String auth = !apiToken.configured() ? "open"
                : Boolean.TRUE.equals(request.getAttribute(WebSessions.ATTRIBUTE)) ? "session" : "token";
        return Map.of("signed_in", true, "auth", auth);
    }

    @GetMapping("/chats")
    public List<Map<String, Object>> list(@RequestParam(defaultValue = "false") boolean archived,
                                          @RequestParam(defaultValue = "" + LIST_MAX) int limit) {
        return chats.list(archived, Math.clamp(limit, 1, LIST_MAX)).stream().map(AppViews::row).toList();
    }

    /** Body {@code {"text": "…"}}: a new chat with that first message; its reply starts at once. */
    @PostMapping("/chats")
    public ResponseEntity<Object> start(@RequestBody(required = false) Map<String, Object> body) {
        String text = text(body);
        if (text == null) return badText();
        return ResponseEntity.ok(AppViews.chat(service.start(text)));
    }

    /** The chat ({@code item_kind}: its attention item's kind while open), its messages and actions. */
    @GetMapping("/chats/{id}")
    public ResponseEntity<Map<String, Object>> chat(@PathVariable UUID id) {
        Optional<Chat> chat = chats.find(id);
        if (chat.isEmpty()) return ResponseEntity.notFound().build();
        Map<String, Object> m = new LinkedHashMap<>();
        Map<String, Object> view = AppViews.chat(chat.get());
        view.put("item_kind", chats.openItemKind(id).orElse(null));  // its quick answers, while the item is open
        m.put("chat", view);
        m.put("messages", chats.messages(id).stream().map(AppViews::message).toList());
        m.put("actions", chats.actions(id).stream().map(AppViews::action).toList());
        m.put("audit", auditLog.ofChat(id).stream().map(AppViews::audit).toList());
        m.put("replying", service.replying(id));
        return ResponseEntity.ok(m);
    }

    /** Body {@code {"text": "…"}}: the message; a reply starts unless one runs, which then answers it next. */
    @PostMapping("/chats/{id}/messages")
    public ResponseEntity<Object> post(@PathVariable UUID id, @RequestBody(required = false) Map<String, Object> body) {
        String text = text(body);
        if (text == null) return badText();
        if (chats.find(id).isEmpty()) return ResponseEntity.notFound().build();
        try {
            return ResponseEntity.ok(AppViews.message(service.post(id, text)));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.notFound().build();  // deleted meanwhile
        }
    }

    /** Stops the running reply; {@code stopped} false when none runs. */
    @PostMapping("/chats/{id}/stop")
    public ResponseEntity<Map<String, Object>> stop(@PathVariable UUID id) {
        if (chats.find(id).isEmpty()) return ResponseEntity.notFound().build();
        return ResponseEntity.ok(Map.of("stopped", service.stop(id)));
    }

    @PostMapping("/chats/{id}/archive")
    public ResponseEntity<Void> archive(@PathVariable UUID id) {
        if (chats.find(id).isEmpty()) return ResponseEntity.notFound().build();
        chats.archive(id);
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping("/chats/{id}")
    public ResponseEntity<Void> delete(@PathVariable UUID id) {
        if (chats.find(id).isEmpty()) return ResponseEntity.notFound().build();
        service.stop(id);
        chats.delete(id);
        events.publish(new ChatEvents.ListChanged(id));  // a delete fires no chat_changed
        return ResponseEntity.noContent().build();
    }

    /** Runs a waiting action: 200 with the line it put in the thread, 409 when it no longer waits. */
    @PostMapping("/actions/{id}/confirm")
    public ResponseEntity<Map<String, Object>> confirm(@PathVariable UUID id) {
        if (chats.findAction(id).isEmpty()) return ResponseEntity.notFound().build();
        ChatActions.Result result = actions.confirm(id);
        if (!result.claimed()) return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("message", result.message()));
        return ResponseEntity.ok(Map.of("message", result.message(), "done", result.done()));
    }

    /** Declines a waiting action: 200, or 409 when it no longer waits. */
    @PostMapping("/actions/{id}/decline")
    public ResponseEntity<Map<String, Object>> decline(@PathVariable UUID id) {
        if (chats.findAction(id).isEmpty()) return ResponseEntity.notFound().build();
        if (!actions.decline(id)) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("message", "this action is no longer waiting for a confirmation"));
        }
        return ResponseEntity.ok(Map.of("message", "declined"));
    }

    /** The audit log of what chats changed in projects' setup, newest first. */
    @GetMapping("/audit")
    public List<Map<String, Object>> auditLog() {
        return auditLog.recent(AUDIT_MAX).stream().map(AppViews::audit).toList();
    }

    /** Undoes an audit log entry: 200 with the line it put in the thread, 409 when it cannot (and why). */
    @PostMapping("/audit/{id}/undo")
    public ResponseEntity<Map<String, Object>> undo(@PathVariable UUID id) {
        if (auditLog.find(id).isEmpty()) return ResponseEntity.notFound().build();
        SteeringAudit.Undo result = audit.undo(id, "user:web");
        if (!result.done()) return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("message", result.message()));
        return ResponseEntity.ok(Map.of("message", result.message()));
    }

    private static String text(Map<String, Object> body) {
        String text = body != null && body.get("text") instanceof String s ? s : null;
        return text == null || text.isBlank() || text.length() > MESSAGE_MAX ? null : text;
    }

    private static ResponseEntity<Object> badText() {
        return ResponseEntity.badRequest().body(Map.of("error", "text: 1 to " + MESSAGE_MAX + " characters, not blank"));
    }
}
