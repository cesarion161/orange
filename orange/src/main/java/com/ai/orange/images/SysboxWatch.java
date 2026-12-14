package com.ai.orange.images;

import com.ai.orange.attention.AttentionItem;
import com.ai.orange.attention.AttentionRepository;
import com.ai.orange.attention.AttentionService;
import com.ai.orange.harness.container.ContainerRuntime;
import com.ai.orange.project.Project;
import com.ai.orange.project.ProjectRepository;
import com.ai.orange.run.RunsProperties;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * What sysbox trouble asks of the user (R5 spec §7.2).
 *
 * <ul>
 *   <li><b>Sysbox missing</b>: the first time a sysbox run is held for it, one critical {@code sysbox_unavailable}
 *       item for the deployment; orange resolves it once docker has {@code sysbox-runc} again. A host without
 *       sysbox that never has a sysbox run to hold (development) files nothing.</li>
 *   <li><b>A project's evidence-docker container that does not come up</b> ({@code evidence_docker_unavailable}):
 *       that project's evidence-docker runs wait 10 minutes after each; after 3 in a row, one normal item for the
 *       project. A container that comes up resets the count and resolves the item.</li>
 * </ul>
 *
 * <p>The holds and the counts are in memory: a restart forgets them (a project then starts again from 0, and
 * its runs from no hold). The items are in the database and stay.
 */
@Component
public class SysboxWatch {

    private static final Logger log = LoggerFactory.getLogger(SysboxWatch.class);
    /** How long a project's evidence-docker runs wait after its container did not come up. */
    public static final Duration HOLD = Duration.ofMinutes(10);
    /** How many in a row file the project's item. */
    public static final int IN_A_ROW = 3;

    private final AttentionService attention;
    private final AttentionRepository items;
    private final ProjectRepository projects;
    private final ContainerRuntime containers;
    private final RunsProperties runsProps;
    private final Supplier<Instant> clock;
    private final Map<UUID, Streak> streaks = new ConcurrentHashMap<>();
    /** When a sysbox run was first held in this outage; null while none is. */
    private volatile Instant firstHeldAt;

    /** A project's unavailable ends in a row, and until when its evidence-docker runs wait. */
    private record Streak(int inARow, Instant holdUntil) {}

    @Autowired
    public SysboxWatch(AttentionService attention, AttentionRepository items, ProjectRepository projects,
                       ContainerRuntime containers, RunsProperties runsProps) {
        this(attention, items, projects, containers, runsProps, Instant::now);
    }

    SysboxWatch(AttentionService attention, AttentionRepository items, ProjectRepository projects,
                ContainerRuntime containers, RunsProperties runsProps, Supplier<Instant> clock) {
        this.attention = attention;
        this.items = items;
        this.projects = projects;
        this.containers = containers;
        this.runsProps = runsProps;
        this.clock = clock;
    }

    // ─────────────────────────── sysbox on the host ───────────────────────────

    /** A sysbox run is held because docker has no {@code sysbox-runc}: the first one files the item. */
    public void sysboxHeld() {
        if (firstHeldAt != null) return;
        synchronized (this) {
            if (firstHeldAt != null) return;
            // Docker that does not answer says nothing about sysbox: the scheduler's pause is the item then.
            if (!containers.answers()) return;
            Instant at = clock.get();
            // One per deployment: an item a previous coordinator filed for this outage is the one.
            if (items.findUnresolved(Set.of(AttentionItem.SYSBOX_UNAVAILABLE)).isEmpty()) {
                attention.raise(AttentionItem.SYSBOX_UNAVAILABLE, AttentionItem.SYSBOX_UNAVAILABLE + ":" + at,
                        AttentionItem.CRITICAL, null, null, "orange's host has no sysbox runtime",
                        "Docker on orange's host has no " + ContainerRuntime.SYSBOX_RUNTIME + " runtime, so project "
                                + "images are not built and the verifies of projects with evidence-docker do not run: "
                                + "they wait. Install or restart sysbox on the host (deploy/vps/setup.sh installs it); "
                                + "orange looks again every 5 minutes and resolves this once it is there.");
            }
            firstHeldAt = at;
        }
    }

    /** Resolves the item once docker has {@code sysbox-runc} again; asked at the start and every 5 minutes. */
    public void sweep() {
        if (!containers.enabled() || !containers.sysboxAvailable()) return;
        for (AttentionItem item : items.findUnresolved(Set.of(AttentionItem.SYSBOX_UNAVAILABLE))) {
            attention.resolveByKey(item.dedupeKey(), "orange", ContainerRuntime.SYSBOX_RUNTIME + " is back");
            log.info("{} is back: resolved {}", ContainerRuntime.SYSBOX_RUNTIME, item.dedupeKey());
        }
        firstHeldAt = null;
    }

    @EventListener(ApplicationReadyEvent.class)
    void onReady() {
        scheduledSweep();
    }

    // After ContainerRuntime's own recheck, which runs every 5 minutes from the start.
    @Scheduled(fixedDelayString = "5m", initialDelayString = "5m10s")
    void scheduledSweep() {
        if (!runsProps.loopEnabled()) return;
        try {
            sweep();
        } catch (RuntimeException e) {
            log.warn("looking at sysbox failed: {}", e.toString());
        }
    }

    // ─────────────────────────── a project's evidence-docker container ───────────────────────────

    /** Whether the project's evidence-docker runs wait: its container did not come up less than 10 minutes ago. */
    public boolean evidenceDockerHeld(UUID projectId) {
        return heldUntil(projectId).isPresent();
    }

    /** Until when the project's evidence-docker runs wait; empty when they do not. */
    public Optional<Instant> heldUntil(UUID projectId) {
        Streak s = streaks.get(projectId);
        return s == null || !s.holdUntil().isAfter(clock.get()) ? Optional.empty() : Optional.of(s.holdUntil());
    }

    /** A run of the project ended {@code evidence_docker_unavailable}: the hold, and after 3 in a row the item. */
    public void evidenceDockerUnavailable(UUID projectId) {
        if (projectId == null) return;
        Streak s = streaks.merge(projectId, new Streak(1, clock.get().plus(HOLD)),
                (before, one) -> new Streak(before.inARow() + 1, one.holdUntil()));
        log.warn("the evidence-docker container of project {} did not come up ({} in a row): its evidence-docker "
                + "runs wait until {}", projectId, s.inARow(), s.holdUntil());
        if (s.inARow() < IN_A_ROW || items.hasUnresolved(projectId, AttentionItem.EVIDENCE_DOCKER_UNAVAILABLE)) return;
        String name = projects.findById(projectId).map(Project::name).orElse(projectId.toString());
        attention.raise(AttentionItem.EVIDENCE_DOCKER_UNAVAILABLE,
                AttentionItem.EVIDENCE_DOCKER_UNAVAILABLE + ":" + projectId + ":" + clock.get().toEpochMilli(),
                AttentionItem.NORMAL, projectId, null, name + ": its evidence with Docker does not start",
                "The Docker daemon of " + name + "'s evidence container (evidence-docker) did not come up "
                        + s.inARow() + " times in a row, so its verifies do not run; after each orange waits "
                        + HOLD.toMinutes() + " minutes before it tries again. Look at sysbox and the docker variant "
                        + "of the project's worker image on the host, or drop evidence-docker to run its evidence "
                        + "without Docker.");
    }

    /** A run of the project brought its evidence-docker container up: the count starts again, the item is answered. */
    public void evidenceDockerPassed(UUID projectId) {
        if (projectId == null) return;
        streaks.remove(projectId);
        // Also an item a previous coordinator filed: the count is in memory, the item is not.
        for (AttentionItem item : items.findUnresolved(Set.of(AttentionItem.EVIDENCE_DOCKER_UNAVAILABLE))) {
            if (projectId.equals(item.projectId())) {
                attention.resolveByKey(item.dedupeKey(), "orange", "the evidence-docker container came up again");
            }
        }
    }
}
