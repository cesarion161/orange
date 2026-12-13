package com.ai.orange.attention;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Rule-based attention ({@code orange.attention}), until the judge of Phase B decides instead.
 *
 * @param sweepEnabled         whether the sweeper runs (tests turn it off and sweep by hand)
 * @param sweep                how often waiting sessions are looked at
 * @param waitingEscalateAfter a session asking or waiting this long without the user makes its item urgent
 * @param staleAfter           a waiting session not heard from for this long is left alone: it most likely
 *                             died without a SessionEnd
 */
@ConfigurationProperties(prefix = "orange.attention")
public record AttentionProperties(@DefaultValue("true") boolean sweepEnabled,
                                  @DefaultValue("30s") Duration sweep,
                                  @DefaultValue("15m") Duration waitingEscalateAfter,
                                  @DefaultValue("12h") Duration staleAfter) {
}
