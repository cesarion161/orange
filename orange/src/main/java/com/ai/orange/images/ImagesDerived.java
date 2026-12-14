package com.ai.orange.images;

import java.util.UUID;

/**
 * A project's images were derived from its base ({@link ProjectImages#ensure}): for the first time since orange
 * started, or again after it became active or its {@code worker-image} or {@code evidence-docker} changed. Until
 * then its runs and trials wait ({@link ProjectImages#held}), so none starts on an image the project is leaving;
 * a trial listens for this rather than for the activation (R5 final review I1).
 */
public record ImagesDerived(UUID projectId) {
}
