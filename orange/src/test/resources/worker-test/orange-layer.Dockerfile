# The test counterpart of orange/worker/orange-layer.Dockerfile, on an Alpine JDK (FakeClaude.java is
# a single-file program): orange's entrypoint, git and make (the evidence trial's test repo), an agent
# user, and a /opt/orange/bin/claude that runs the fake compiled into /opt/fake-claude.
# ContainerTestSupport writes "FROM <base>" and the lines that copy and compile FakeClaude.java in front of
# this file and replaces the @ENTRY@ line with orange/worker/entry, as build.sh does. The layer itself takes
# nothing from its build context, so ImageBuilderIT builds it on top of orange-worker-test:local as the
# layer of a project image (orange.images.layer), where git and make are there already. Its @VARIANT@ line
# lets a docker-variant row be recorded and queued in tests; no test builds one (that needs sysbox).
ARG AGENT_UID=1000
ARG AGENT_GID=1000
USER root
# Only on the bare JDK image (no make yet): a project image's fragment that removed git stays without it.
RUN command -v make >/dev/null 2>&1 || apk add --no-cache git make
RUN mkdir -p /opt/orange/bin /home/agent && chmod 1777 /home/agent \
 && (addgroup -g "${AGENT_GID}" agent || true) && (adduser -D -u "${AGENT_UID}" -G agent -h /home/agent agent || true)
COPY --chmod=0755 <<'CLAUDE_SHIM_EOF' /opt/orange/bin/claude
#!/bin/sh
# The pinned Claude Code of the real image: its version, and otherwise the fake.
if [ "$1" = "--version" ]; then echo "2.1.322 (Claude Code)"; exit 0; fi
exec java -XX:TieredStopAtLevel=1 -XX:+UseSerialGC -cp /opt/fake-claude FakeClaude "$@"
CLAUDE_SHIM_EOF
# @VARIANT@
# @ENTRY@
ENV PATH=/opt/orange/bin:$PATH HOME=/home/agent LANG=C.UTF-8
USER ${AGENT_UID}:${AGENT_GID}
ENTRYPOINT []
WORKDIR /home/agent
