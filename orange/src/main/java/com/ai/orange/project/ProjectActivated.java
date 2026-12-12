package com.ai.orange.project;

import java.util.UUID;

/**
 * A project became {@code active}: orange took up a GitHub repo the user works in, or an answer or an
 * update moved a proposed project to active. Published once the transaction that did it has committed
 * (see {@link ProjectEvents}), so a listener reads the project as it is.
 */
public record ProjectActivated(UUID projectId) {
}
