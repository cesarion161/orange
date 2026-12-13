package com.ai.orange.evidence;

import java.util.UUID;

/**
 * An evidence trial of a project ended (inbox spec §5.2), published after its effects committed:
 * {@code passed} means its commands are in force now. Plans that waited for it decide again.
 */
public record TrialFinished(UUID projectId, boolean passed) {
}
