package com.ai.orange.project;

import java.util.UUID;

/**
 * A convention of the project went in force or was dropped: set by whoever may set it, an accepted proposal, an
 * undo. Published once the transaction that did it has committed (see {@link ProjectEvents}), so a listener reads
 * the value now in force. A proposal that is only filed changes nothing and publishes nothing.
 *
 * @param key the convention's key, such as {@code worker-image}
 */
public record ConventionChanged(UUID projectId, String key) {
}
