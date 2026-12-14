# orange's layer: what every contained run needs on top of a base image that has the repo's
# toolchain. build.sh writes "FROM <base>" in front of this file and replaces the @ENTRY@ line
# with orange/worker/entry; nothing else is assembled. The @VARIANT@ line is where the docker
# variant of a project image puts what a Docker daemon of its own needs: Docker's static binaries in
# /opt/orange/bin, and what entry starts the daemon and the agent with (WorkerDockerfile; the plain
# build leaves the line out).
ARG CLAUDE_CODE_VERSION=2.1.322
ARG AGENT_UID=1000
ARG AGENT_GID=1000
USER root
RUN apt-get update \
 && apt-get install -y --no-install-recommends ca-certificates curl git ripgrep \
 && rm -rf /var/lib/apt/lists/*
# One self-contained binary, pinned; the build fails when the version is not the one asked for.
RUN mkdir -p /opt/orange/bin \
 && curl -fsSL https://claude.ai/install.sh | bash -s -- "${CLAUDE_CODE_VERSION}" \
 && install -m 0755 "$(readlink -f /root/.local/bin/claude)" /opt/orange/bin/claude \
 && rm -rf /root/.local /root/.claude /root/.claude.json \
 && /opt/orange/bin/claude --version | grep -F "${CLAUDE_CODE_VERSION}"
RUN groupadd --non-unique --gid "${AGENT_GID}" agent \
 && useradd --non-unique --uid "${AGENT_UID}" --gid "${AGENT_GID}" --create-home --home-dir /home/agent --shell /bin/bash agent
# @VARIANT@
# @ENTRY@
ENV PATH=/opt/orange/bin:$PATH HOME=/home/agent LANG=C.UTF-8 DISABLE_AUTOUPDATER=1
USER ${AGENT_UID}:${AGENT_GID}
ENTRYPOINT []
WORKDIR /home/agent
