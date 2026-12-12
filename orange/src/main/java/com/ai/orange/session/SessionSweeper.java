package com.ai.orange.session;

import com.ai.orange.attention.AttentionProperties;
import com.ai.orange.evidence.EvidenceTrials;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Time-based attention: waits that have gone on too long (see {@link SessionService#sweep}), and the
 * evidence trials (see {@link EvidenceTrials#sweep}): ended trial runs, and bases that moved.
 */
@Component
public class SessionSweeper {

    private static final Logger log = LoggerFactory.getLogger(SessionSweeper.class);

    private final SessionService sessions;
    private final AttentionProperties props;
    private final SessionJudgement judgement;
    private final EvidenceTrials trials;

    public SessionSweeper(SessionService sessions, AttentionProperties props, SessionJudgement judgement,
                          EvidenceTrials trials) {
        this.trials = trials;
        this.judgement = judgement;
        this.sessions = sessions;
        this.props = props;
    }

    @Scheduled(fixedDelayString = "${orange.attention.sweep:30s}")
    void sweep() {
        if (!props.sweepEnabled()) return;
        try {
            judgement.sweep();
            sessions.sweep();
        } catch (RuntimeException e) {
            log.warn("sweeping the waiting sessions failed: {}", e.toString());
        }
        try {
            trials.sweep();
        } catch (RuntimeException e) {
            log.warn("sweeping the evidence trials failed: {}", e.toString());
        }
    }
}
