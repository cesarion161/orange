package com.ai.orange.inbox;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * orange deciding its own inbox ({@code orange.inbox}; inbox spec §6, §12).
 *
 * @param unstickMax  how many times over its life orange may reopen a stuck task itself
 * @param decideGrace a {@code decide} run that has not ended within this long is given up: the
 *                    item is filed for the user
 */
@ConfigurationProperties(prefix = "orange.inbox")
public record InboxProperties(@DefaultValue("1") int unstickMax,
                              @DefaultValue("5m") Duration decideGrace) {}
