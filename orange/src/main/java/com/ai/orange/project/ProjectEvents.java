package com.ai.orange.project;

import java.util.UUID;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Publishes {@link ProjectActivated} and {@link ConventionChanged} after the surrounding transaction commits (at
 * once when there is none); a rolled-back change publishes nothing.
 */
@Component
public class ProjectEvents {

    private final ApplicationEventPublisher publisher;

    public ProjectEvents(ApplicationEventPublisher publisher) {
        this.publisher = publisher;
    }

    public void activated(UUID projectId) {
        afterCommit(new ProjectActivated(projectId));
    }

    public void conventionChanged(UUID projectId, String key) {
        afterCommit(new ConventionChanged(projectId, key));
    }

    private void afterCommit(Object event) {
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
