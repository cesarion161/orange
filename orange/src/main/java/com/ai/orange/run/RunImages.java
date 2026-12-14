package com.ai.orange.run;

import java.util.Optional;
import java.util.UUID;

/**
 * Which image a contained run's containers start from (R5 spec §6.1): a project's own for what builds and
 * tests its code, the default ({@code orange.runner.container.image}) for everything else.
 */
public interface RunImages {

    /** Every run on the default image. */
    RunImages DEFAULT = new RunImages() {
        @Override
        public String imageFor(Run run) {
            return null;
        }

        @Override
        public void unavailable(Run run, String tag) {
            // the default image is not a project's
        }
    };

    /**
     * The tag the run's containers start from, its use recorded; null = the default image. Asked once per run.
     */
    String imageFor(Run run);

    /** Docker could not start {@code tag} for {@code run} while docker itself answers: the image is to be built again. */
    void unavailable(Run run, String tag);

    /**
     * A task's verify whose head asks for a worker image that does not build (R5 spec §6.5): the build's log
     * tail, which the verify records as the head's gap. Empty otherwise.
     */
    default Optional<String> imageGap(Run run) {
        return Optional.empty();
    }

    /**
     * A verify's or trial's project when its commands run with a Docker daemon of their own (R5 spec §7.1:
     * {@code evidence-docker} in force on the project, in container mode); empty otherwise.
     */
    default Optional<UUID> evidenceDocker(Run run) {
        return Optional.empty();
    }
}
