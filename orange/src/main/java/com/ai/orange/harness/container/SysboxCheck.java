package com.ai.orange.harness.container;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Whether the Docker daemon has {@code sysbox-runc}, which image builds and evidence-docker runs need (R5
 * spec). Asked once, when first needed, and remembered; never in process mode.
 */
@Component
public class SysboxCheck {

    private static final Logger log = LoggerFactory.getLogger(SysboxCheck.class);
    public static final String RUNTIME = "sysbox-runc";

    private final ContainerRuntime containers;
    private volatile Boolean available;

    public SysboxCheck(ContainerRuntime containers) {
        this.containers = containers;
    }

    public boolean available() {
        if (!containers.enabled()) return false;
        Boolean known = available;
        if (known == null) {
            known = containers.hasRuntime(RUNTIME);
            available = known;
            if (!known) log.warn("docker has no {} runtime: image builds and evidence-docker runs wait", RUNTIME);
        }
        return known;
    }
}
