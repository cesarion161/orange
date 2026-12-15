package com.ai.orange.deploy;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * orange deploying itself ({@code orange.deploy}, R7 spec §5).
 *
 * @param enabled             whether orange deploys itself at all: false sees no new head and drops every deploy
 *                            not yet in the supervisor's hands (up to {@code ready}), at start and at every drain
 *                            tick, and lifts its hold
 * @param poll                how often the self-deploy project's base branch is fetched and looked at
 * @param deployedFile        what {@code deploy.sh} and the supervisor write the deployed head to; read when no
 *                            deploy row says what is deployed
 * @param buildMemory         the {@code --memory} of the {@code deploy_build} run's container (a docker limit:
 *                            {@code 2g}); counted in {@code orange.runner.memory-budget} like every run's
 * @param releasesDir         where a built jar is kept as {@code <head>-<first 8 of the run id>.jar}, for the
 *                            supervisor to take
 * @param drainMax            how long a built deploy waits for running runs before it is {@code ready} all the same
 *                            (R7 spec §5.5); runs still running then are left to the restart
 * @param scheduled           whether the deploy sweeps tick by themselves (tests turn them off and call them)
 * @param readyStuckAfter     a deploy {@code ready} this long without the supervisor taking it files an urgent
 *                            {@code deploy_stuck} item
 * @param deployingStuckAfter a deploy {@code deploying} this long files an urgent {@code deploy_stuck} item
 */
@ConfigurationProperties(prefix = "orange.deploy")
public record DeployProperties(@DefaultValue("true") boolean enabled,
                               @DefaultValue("2m") Duration poll,
                               @DefaultValue("/opt/orange/DEPLOYED") String deployedFile,
                               @DefaultValue("2g") String buildMemory,
                               @DefaultValue("/var/lib/orange/releases") String releasesDir,
                               @DefaultValue("30m") Duration drainMax,
                               @DefaultValue("true") boolean scheduled,
                               @DefaultValue("5m") Duration readyStuckAfter,
                               @DefaultValue("70m") Duration deployingStuckAfter) {

    /** Whether the deploy sweeps run on their own: orange deploys itself, and the ticks are on. */
    public boolean ticks() {
        return enabled && scheduled;
    }
}
