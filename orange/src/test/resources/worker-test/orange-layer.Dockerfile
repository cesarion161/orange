# The test counterpart of orange/worker/orange-layer.Dockerfile, on an Alpine JDK (FakeClaude.java is
# a single-file program): orange's entrypoint, git and make (the evidence trial's test repo), an agent
# user, and a /opt/orange/bin/claude that is the fake. ContainerTestSupport writes "FROM <base>" in
# front of this file and replaces the @ENTRY@ line with orange/worker/entry, as build.sh does.
ARG AGENT_UID=1000
ARG AGENT_GID=1000
USER root
RUN apk add --no-cache git make \
 && mkdir -p /opt/orange/bin /home/agent && chmod 1777 /home/agent \
 && (addgroup -g "${AGENT_GID}" agent || true) && (adduser -D -u "${AGENT_UID}" -G agent -h /home/agent agent || true)
COPY FakeClaude.java /opt/fake-claude/FakeClaude.java
COPY --chmod=0755 <<'CLAUDE_SHIM_EOF' /opt/orange/bin/claude
#!/bin/sh
# The pinned Claude Code of the real image: its version, and otherwise the fake.
if [ "$1" = "--version" ]; then echo "2.1.322 (Claude Code)"; exit 0; fi
exec java /opt/fake-claude/FakeClaude.java "$@"
CLAUDE_SHIM_EOF
# @ENTRY@
ENV PATH=/opt/orange/bin:$PATH HOME=/home/agent LANG=C.UTF-8
USER ${AGENT_UID}:${AGENT_GID}
ENTRYPOINT []
WORKDIR /home/agent
