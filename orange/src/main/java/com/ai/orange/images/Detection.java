package com.ai.orange.images;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What a repo says about its base image (spec §6.2).
 *
 * @param baseRef        the image to build on; null for {@link Source#DEFAULT} and for a devcontainer {@code build}
 * @param devcontainerDir the directory of the devcontainer.json that was used, else null
 * @param dockerfile     a devcontainer {@code build}'s Dockerfile, else null
 * @param buildArgs      a devcontainer {@code build}'s args
 * @param context        a devcontainer {@code build}'s context, else null
 * @param notes          what was left out and why, for the record
 * @param refusal        why the detected input cannot be used, when it cannot
 */
public record Detection(
        Source source,
        String baseRef,
        Path devcontainerDir,
        Path dockerfile,
        Map<String, String> buildArgs,
        Path context,
        List<String> notes,
        Optional<String> refusal) {

    /**
     * {@link #FRAGMENT}: no devcontainer and no build files, but a {@code .orange/worker.Dockerfile}, built on
     * {@link ImageInputs#DEFAULT_BASE}. {@link #DEFAULT}: the default image, and no fragment of the repo's.
     */
    public enum Source { CONVENTION, DEVCONTAINER, BUILD_FILES, FRAGMENT, DEFAULT }
}
