package com.ai.orange.images;

/**
 * What a task's head asks of the worker image (R5 spec §6.5), for the variant its verify starts from.
 *
 * <ul>
 *   <li>{@link #SAME}: the head's image inputs are the project's (or there is no project image to differ from:
 *       a task of no project, process mode);</li>
 *   <li>{@link #NEEDED}: they differ and no candidate of them is recorded: one is to be built;</li>
 *   <li>{@link #PENDING}: their candidate is building or waits for another try: the task waits;</li>
 *   <li>{@link #READY}: their candidate is built: the verify's commands run on it;</li>
 *   <li>{@link #FAILED}: their candidate does not build, for good: the verify records that as its gap.</li>
 * </ul>
 */
public enum HeadImage { SAME, NEEDED, PENDING, READY, FAILED }
