package com.ai.orange.run;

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
}
