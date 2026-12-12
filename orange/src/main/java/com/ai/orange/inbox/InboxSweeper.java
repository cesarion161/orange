package com.ai.orange.inbox;

import com.ai.orange.attention.AttentionProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Time for orange's own decisions (inbox spec §6): what it decided too long about, or can no longer
 * decide, is filed for the user ({@link InboxDecisions#sweep}), on the attention sweep's beat.
 */
@Component
public class InboxSweeper {

    private static final Logger log = LoggerFactory.getLogger(InboxSweeper.class);

    private final InboxDecisions decisions;
    private final AttentionProperties props;

    public InboxSweeper(InboxDecisions decisions, AttentionProperties props) {
        this.decisions = decisions;
        this.props = props;
    }

    @Scheduled(fixedDelayString = "${orange.attention.sweep:30s}")
    void sweep() {
        if (!props.sweepEnabled()) return;
        try {
            int n = decisions.sweep();
            if (n > 0) log.info("filed {} item(s) orange could not decide in time", n);
        } catch (RuntimeException e) {
            log.warn("sweeping orange's decisions failed: {}", e.toString());
        }
    }
}
