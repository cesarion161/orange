package com.ai.orange.inbox;

import com.ai.orange.attention.AttentionItem;
import com.ai.orange.attention.AttentionProperties;
import com.ai.orange.attention.AttentionRepository;
import com.ai.orange.attention.AttentionService;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Brings the items that were open before the new rules under them, once, when orange starts (inbox
 * spec §12): an idle note moves to the brief, an item of a session nobody has heard from expires, and an
 * open question about a proposed project is closed quietly, its project left proposed: orange tracks a
 * repo only when the user says so ({@code orange_track}, {@code /orange:track}; the user's decision of
 * 2026-12-13), so it no longer asks and never activates a project here. Each step is its own transaction
 * and a failure is logged, never stops the start; a second start finds nothing left to change.
 */
@Component
public class InboxStartSweep {

    private static final Logger log = LoggerFactory.getLogger(InboxStartSweep.class);

    /** How an old proposal is closed: its project stays proposed until the user tracks it. */
    static final String NOT_ASKED = "left proposed";
    static final String WHY_NOT_ASKED = "orange no longer asks about new repos; to track this one, use /orange:track "
            + "in a session there, or orange_track with its owner/name";

    private final AttentionService attention;
    private final AttentionProperties props;
    private final AttentionRepository items;

    public InboxStartSweep(AttentionService attention, AttentionProperties props, AttentionRepository items) {
        this.attention = attention;
        this.props = props;
        this.items = items;
    }

    @EventListener(ApplicationReadyEvent.class)
    void onReady() {
        try {
            int n = run();
            if (n > 0) log.info("brought {} open item(s) under the new inbox rules", n);
        } catch (RuntimeException e) {
            log.warn("applying the inbox rules at start failed: {}", e.toString());
        }
    }

    /** Applies the rules; the number of items resolved. */
    int run() {
        int n = 0;
        for (AttentionItem item : items.findUnresolved(List.of(AttentionItem.SESSION_IDLE))) {
            n += step(() -> attention.resolve(item.id(), "moved to the brief", "orange", null).isPresent());
        }
        n += step(() -> attention.expireStaleSessionItems(props.staleAfter()));
        for (AttentionItem item : items.findUnresolved(List.of(AttentionItem.PROJECT_PROPOSED))) {
            n += step(() -> attention.dismiss(item.id(), "orange", NOT_ASKED, WHY_NOT_ASKED));
        }
        return n;
    }

    private int step(BooleanSupplier action) {
        return step(() -> action.getAsBoolean() ? 1 : 0);
    }

    private int step(IntSupplier action) {
        try {
            return action.getAsInt();
        } catch (RuntimeException e) {
            log.warn("an inbox start step failed: {}", e.toString());
            return 0;
        }
    }
}
