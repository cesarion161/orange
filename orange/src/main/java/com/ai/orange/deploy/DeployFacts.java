package com.ai.orange.deploy;

import java.util.List;
import java.util.Objects;

/**
 * orange's own deploys as the user sees them (R7 spec §5.7), read by {@link DeployService#facts}: what runs in
 * production and since when, the deploys under way and the last one that failed since. The status and the brief
 * print it with {@link DeployText#lines}; a brief stores it in its snapshot, and the model is never told it. Times
 * are ISO strings, so a stored snapshot reads back.
 *
 * @param deployed what runs: the newest {@code healthy} or {@code laptop} row, else the head in the DEPLOYED file
 *                 (status {@link #FILE}); null when nothing says
 * @param open     deploys waiting or under way: the one in flight first, then approved ones, then those that ask
 * @param failed   the newest failed deploy ({@link Deploy#FAILED}) since the deployed one; null for none
 */
public record DeployFacts(Line deployed, List<Line> open, Line failed) {

    /** The status of a deployed head read from the DEPLOYED file, which has no row. */
    public static final String FILE = "file";

    public DeployFacts {
        open = open == null ? List.of() : open.stream().filter(Objects::nonNull).toList();
    }

    /**
     * One deploy.
     *
     * @param id     the deploy's id; null for the DEPLOYED file
     * @param head   the commit it deploys, in full
     * @param reason why it asked or deployed ({@link Deploy#reason()}); null when unknown
     * @param note   why it is where it is, one line; null for none
     * @param at     when it got there: deployed, last changed, or the file's time; null when unknown
     */
    public record Line(String id, String head, String status, String reason, String note, String at) {}
}
