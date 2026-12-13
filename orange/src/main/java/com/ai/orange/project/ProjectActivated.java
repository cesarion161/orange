package com.ai.orange.project;

import java.util.UUID;

/**
 * A project became {@code active}: the user created one, tracked a repo ({@code orange_track}), or an
 * answer or an update moved a proposed project to active. orange never activates one by itself. Published once the transaction that did it has committed
 * (see {@link ProjectEvents}), so a listener reads the project as it is.
 */
public record ProjectActivated(UUID projectId) {
}
