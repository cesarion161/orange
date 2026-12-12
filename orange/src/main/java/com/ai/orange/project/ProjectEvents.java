package com.ai.orange.project;

import java.util.UUID;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Publishes {@link ProjectActivated} after the surrounding transaction commits (at once when there is
 * none); a rolled-back activation publishes nothing.
 */
@Component
public class ProjectEvents {

    private final ApplicationEventPublisher publisher;

    public ProjectEvents(ApplicationEventPublisher publisher) {
        this.publisher = publisher;
    }

    public void activated(UUID projectId) {
        ProjectActivated event = new ProjectActivated(projectId);
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    publisher.publishEvent(event);
                }
            });
        } else {
            publisher.publishEvent(event);
        }
    }
}
