package com.ai.orange.deploy;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * orange deploying itself ({@code orange.deploy}, R7 spec §5).
 *
 * @param enabled      whether the sweep runs (tests turn it off and call it themselves)
 * @param poll         how often the self-deploy project's base branch is fetched and looked at
 * @param deployedFile what {@code deploy.sh} and the supervisor write the deployed head to; read when no
 *                     deploy row says what is deployed
 * @param buildMemory  the {@code --memory} of the {@code deploy_build} run's container (a docker limit:
 *                     {@code 2g}); counted in {@code orange.runner.memory-budget} like every run's
 * @param releasesDir  where a built jar is kept as {@code <head>.jar}, for the supervisor to take
 * @param drainMax     how long a built deploy waits for running runs before it is {@code ready} all the same
 *                     (R7 spec §5.5); runs still running then are left to the restart
 */
@ConfigurationProperties(prefix = "orange.deploy")
public record DeployProperties(@DefaultValue("true") boolean enabled,
                               @DefaultValue("2m") Duration poll,
                               @DefaultValue("/opt/orange/DEPLOYED") String deployedFile,
                               @DefaultValue("2g") String buildMemory,
                               @DefaultValue("/var/lib/orange/releases") String releasesDir,
                               @DefaultValue("30m") Duration drainMax) {
}
