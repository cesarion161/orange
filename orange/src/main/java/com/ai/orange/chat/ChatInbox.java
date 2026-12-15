package com.ai.orange.chat;

import com.ai.orange.attention.AttentionItem;
import com.ai.orange.attention.AttentionRepository;
import com.ai.orange.brief.Brief;
import com.ai.orange.brief.BriefLinks;
import com.ai.orange.brief.BriefText;
import com.ai.orange.evidence.EvidenceAsk;
import com.ai.orange.notify.NotifyProperties;
import com.ai.orange.planner.PlanService;
import com.ai.orange.session.SessionClosing;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * orange's own inbox as chats (steering-chats spec §6.2): an attention item about orange's work
 * opens a chat whose first message is the item's text, written by rule (no run); resolving the
 * item elsewhere posts a closing line; a raised urgency posts one; and each scheduled brief opens
 * a chat with its text. Items about the user's own laptop sessions open none: orange can answer a
 * session only while its stop hook waits.
 *
 * <p>Every hook runs in the caller's transaction, inside a savepoint of its own: a chat that cannot
 * be written is logged and left out, and the item's own write (and the rest of the caller's
 * transaction) goes on as if there were no chats. The rows' {@code NOTIFY}s reach open pages
 * through {@link ChatEvents} once the transaction commits, and never for one rolled back.
 */
@Component
public class ChatInbox {

    private static final Logger log = LoggerFactory.getLogger(ChatInbox.class);

    /** The kinds of item that open a chat: everything orange asks about its own work. */
    public static final Set<String> KINDS = Set.of(AttentionItem.PLAN_APPROVAL, AttentionItem.PLAN_FAILED,
            AttentionItem.TASK_NEEDS_HUMAN, EvidenceAsk.EVIDENCE_MISSING, AttentionItem.PROJECT_PROPOSED,
            SessionClosing.REPO_NOT_ON_GITHUB,
            AttentionItem.BRIEF_URGENT, AttentionItem.WORKER_IMAGE_FAILED, AttentionItem.DEPLOY_APPROVAL);

    /** {@code resolved_by} values orange itself records (a session's event or close, a task's replay). */
    private static final Set<String> ORANGE = Set.of("system", "orange", "closed", "stopped", "user_prompt",
            "resumed", "session_ended");
    private static final String CHAT_PREFIX = "user:chat:";
    private static final DateTimeFormatter BRIEF_DAY = DateTimeFormatter.ofPattern("EEE d MMM", Locale.ENGLISH);

    private final ChatRepository chats;
    private final AttentionRepository items;
    private final BriefLinks links;
    private final NotifyProperties notify;
    private final TransactionTemplate savepoint;

    public ChatInbox(ChatRepository chats, AttentionRepository items, BriefLinks links, NotifyProperties notify,
                     PlatformTransactionManager txManager) {
        this.chats = chats;
        this.items = items;
        this.links = links;
        this.notify = notify;
        this.savepoint = new TransactionTemplate(txManager);
        // A savepoint inside the caller's transaction, a transaction of its own when there is none.
        this.savepoint.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
    }

    /** A new item: a chat for it, once, when it is of a kind orange opens chats for. */
    public void opened(AttentionItem item) {
        if (item == null || !KINDS.contains(item.kind())) return;
        safely("open a chat for item " + item.id(), () -> {
            if (chats.findByAttention(item.id()).isPresent()) return;
            Chat chat = chats.create(ChatService.title(firstNonBlank(item.title(), item.kind())), Chat.ORANGE,
                    item.id(), null, item.projectId());
            chats.addMessage(chat.id(), ChatMessage.ORANGE, first(item), null, ChatMessage.COMPLETE);
        });
    }

    /**
     * A resolved item: its chat leaves "needs you". When it was resolved anywhere but in that chat,
     * the chat says where and with what answer; from the chat itself it only tells the list.
     */
    public void resolved(AttentionItem item) {
        if (item == null || !KINDS.contains(item.kind())) return;
        safely("close the chat of item " + item.id(), () -> chats.findByAttention(item.id()).ifPresent(chat -> {
            String line = closing(item.resolvedBy(), item.resolution(), item.rationale(), item.kind(), chat.id());
            if (line == null) chats.touch(chat.id());
            else chats.addMessage(chat.id(), ChatMessage.ORANGE, line, null, ChatMessage.COMPLETE);
        }));
    }

    /** An item whose urgency rose: one line in its chat. */
    public void raised(AttentionItem item) {
        if (item == null || !KINDS.contains(item.kind())) return;
        safely("note the raised urgency of item " + item.id(), () -> chats.findByAttention(item.id()).ifPresent(chat ->
                chats.addMessage(chat.id(), ChatMessage.ORANGE, "now " + item.urgency() + ": " + item.title(), null,
                        ChatMessage.COMPLETE)));
    }

    /**
     * A scheduled brief: a chat titled by its day, its text as the first message, and the page's own
     * link (its key opens it on a phone that is not signed in to the app). A brief asked for opens none.
     */
    public void brief(Brief brief) {
        if (brief == null || !brief.scheduled()) return;
        safely("open a chat for brief " + brief.id(), () -> {
            if (chats.findByBrief(brief.id()).isPresent()) return;
            Chat chat = chats.create(briefTitle(brief, notify.zoneId()), Chat.ORANGE, null, brief.id(), null);
            StringBuilder text = new StringBuilder(BriefText.text(brief));
            links.click(brief).ifPresent(page -> text.append("\n\n[The brief's page](").append(page).append(')'));
            chats.addMessage(chat.id(), ChatMessage.ORANGE, text.toString(), null, ChatMessage.COMPLETE);
        });
    }

    /**
     * At start, a chat for every item of those kinds that is still open and has none: items filed
     * before chats existed, or whose chat could not be written then.
     */
    @EventListener(ApplicationReadyEvent.class)
    public void backfill() {
        try {
            List<AttentionItem> open = items.findUnresolved(KINDS);
            int before = open.size();
            open.forEach(this::opened);
            if (before > 0) log.info("chat inbox: looked at {} open item(s) for chats", before);
        } catch (RuntimeException e) {
            log.warn("chat inbox: could not open chats for open items: {}", e.toString());
        }
    }

    /** The chat's address for a push; null without a public url or a chat. */
    public String link(UUID attentionId) {
        if (links.app() == null) return null;
        return chats.findByAttention(attentionId).map(c -> links.chat(c.id())).orElse(null);
    }

    // ───────────────────────────── wording ─────────────────────────────

    /** {@code Brief · Thu 10 Dec}, the brief time's day where the user is. */
    public static String briefTitle(Brief brief, ZoneId zone) {
        return "Brief · " + BRIEF_DAY.format(brief.slotAt().atZoneSameInstant(zone));
    }

    /** The item's text by rule: its title, body and the answer orange proposes. */
    static String first(AttentionItem item) {
        StringBuilder t = new StringBuilder("**").append(firstNonBlank(item.title(), item.kind()).strip()).append("**");
        if (item.body() != null && !item.body().isBlank()) t.append("\n\n").append(item.body().strip());
        if (item.proposedAnswer() != null && !item.proposedAnswer().isBlank()) {
            t.append("\n\nProposed answer: ").append(item.proposedAnswer().strip());
        }
        return t.toString();
    }

    /**
     * The closing line for an item resolved by {@code resolvedBy}; null when it was this chat. The
     * steering tab and REST both record plain {@code user}, so they are named together.
     */
    static String closing(String resolvedBy, String resolution, UUID chatId) {
        return closing(resolvedBy, resolution, null, null, chatId);
    }

    /**
     * As above; an item orange decided itself ({@code resolved_by = orange}) with its answer and its
     * reasons reads {@code orange decided: <answer>. Why: <rationale>} (inbox spec §7), so the user
     * sees what was done and can undo it.
     */
    static String closing(String resolvedBy, String resolution, String rationale, String kind, UUID chatId) {
        String by = resolvedBy == null ? "" : resolvedBy.strip();
        if (by.equals(CHAT_PREFIX + chatId)) return null;
        if ("orange".equals(by) && notBlank(resolution) && notBlank(rationale)) {
            String undo = undo(kind, resolution);
            return "orange decided: " + resolution.strip() + ". Why: " + rationale.strip()
                    + (undo == null ? "" : ". " + undo);
        }
        String where;
        if (by.startsWith(CHAT_PREFIX)) where = "resolved from another chat";
        else if (by.equals("user")) where = "resolved from the terminal or REST";
        else if (by.isEmpty() || ORANGE.contains(by)) where = "resolved by orange";
        else where = "resolved by " + by;
        return resolution == null || resolution.isBlank() ? where : where + ": " + resolution.strip();
    }

    private void safely(String what, Runnable write) {
        try {
            savepoint.executeWithoutResult(status -> write.run());
        } catch (RuntimeException e) {
            log.warn("chat inbox: could not {}: {}", what, e.toString());
        }
    }

    /** The one way to take a decision back, where there is one (inbox spec §7); null for none. */
    static String undo(String kind, String answer) {
        String a = answer == null ? "" : answer.strip().toLowerCase(Locale.ROOT);
        if (kind == null) return null;
        return switch (kind) {
            case AttentionItem.PLAN_APPROVAL -> PlanService.approves(a) ? "To undo, cancel its tasks." : null;
            case AttentionItem.PROJECT_PROPOSED ->
                    a.equals("confirm") || a.equals("active") || a.equals("yes") ? "To stop tracking it, archive it." : null;
            case EvidenceAsk.EVIDENCE_MISSING -> "To change it, set evidence.";
            default -> null;
        };
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }

    private static String firstNonBlank(String a, String b) {
        return a != null && !a.isBlank() ? a : b;
    }
}
