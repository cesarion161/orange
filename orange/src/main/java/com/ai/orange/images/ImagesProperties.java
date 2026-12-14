package com.ai.orange.images;

import java.nio.file.Path;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.util.unit.DataSize;

/**
 * Project worker images ({@code orange.images}).
 *
 * @param builder          {@code sysbox} (builds run in a sysbox builder container) or {@code host}
 * @param layer            the classpath resource holding orange's layer
 * @param claudeVersion    the Claude Code version the layer installs
 * @param maxDisk          what all project images may take together
 * @param mirrorMax        what the registry mirror may take
 * @param mirrorDir        where the mirror keeps its data, blank when there is none
 * @param mirrorContainer  the mirror's container name, blank when there is none
 * @param unusedAfter      an image nothing used for this long may be removed
 */
@ConfigurationProperties(prefix = "orange.images")
public record ImagesProperties(@DefaultValue("sysbox") String builder,
                               @DefaultValue("worker/orange-layer.Dockerfile") String layer,
                               @DefaultValue("2.1.322") String claudeVersion,
                               @DefaultValue("30GB") DataSize maxDisk,
                               @DefaultValue("15GB") DataSize mirrorMax,
                               Path mirrorDir,
                               String mirrorContainer,
                               @DefaultValue("7d") Duration unusedAfter) {}
