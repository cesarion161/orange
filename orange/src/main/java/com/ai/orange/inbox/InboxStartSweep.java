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
 * spec §12): an idle note moves to the brief and an item of a session nobody has heard from expires. An
 * open question about a proposed project stays open and answerable: orange tracks a repo only when the
 * user says so ({@code orange_track}, {@code /orange:track}; the user's decision of 2026-12-13), so
 * nothing here activates a project. Each step is its own transaction and a failure is logged, never
 * stops the start; a second start finds nothing left to change.
 */
@Component
public class InboxStartSweep {

    private static final Logger log = LoggerFactory.getLogger(InboxStartSweep.class);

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
