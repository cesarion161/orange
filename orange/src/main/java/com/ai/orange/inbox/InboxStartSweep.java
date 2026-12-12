package com.ai.orange.inbox;

import com.ai.orange.attention.AttentionItem;
import com.ai.orange.attention.AttentionProperties;
import com.ai.orange.attention.AttentionRepository;
import com.ai.orange.attention.AttentionService;
import com.ai.orange.project.Project;
import com.ai.orange.project.ProjectRepository;
import com.ai.orange.repo.RepoRepository;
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
 * spec §12): an idle note moves to the brief, an item of a session nobody has heard from expires, and a
 * proposed project whose repo is on GitHub is confirmed by orange itself. Confirming publishes
 * {@code ProjectActivated}, whose listener asks for the project's evidence trial, so nothing here
 * starts one. Each step is its own transaction and a failure is logged, never stops the start; a
 * second start finds nothing left to change.
 */
@Component
public class InboxStartSweep {

    private static final Logger log = LoggerFactory.getLogger(InboxStartSweep.class);

    private final AttentionService attention;
    private final AttentionProperties props;
    private final AttentionRepository items;
    private final ProjectRepository projects;
    private final RepoRepository repos;

    public InboxStartSweep(AttentionService attention, AttentionProperties props,
                           AttentionRepository items, ProjectRepository projects,
                           RepoRepository repos) {
        this.attention = attention;
        this.props = props;
        this.items = items;
        this.projects = projects;
        this.repos = repos;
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
            if (item.projectId() == null) continue;
            var project = projects.findById(item.projectId()).filter(p -> Project.PROPOSED.equals(p.status()));
            var repo = repos.ofProject(item.projectId()).stream().findFirst();
            if (project.isEmpty() || repo.isEmpty()) continue;
            String why = "the repo is on GitHub (" + repo.get().key() + "); orange tracks repos the user works in";
            n += step(() -> attention.resolve(item.id(), "confirm", "orange", why).isPresent());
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
