# What the factory adds to a repository's own dev container image (image.ts): git, the agent's CLI and a user that is
# not root.
ARG DEVCONTAINER=scratch
FROM ${DEVCONTAINER}
ARG USER_NAME
ARG USER_ID
ARG GROUP_ID
ARG USER_HOME
USER root
# An image without apt-get has to bring these itself.
RUN command -v git && command -v curl && command -v bash || \
    { apt-get update && apt-get install -y --no-install-recommends bash ca-certificates curl git && rm -rf /var/lib/apt/lists/*; }
# By hand, since not every image has useradd.
RUN grep -q "^$USER_NAME:" /etc/passwd || { \
    echo "$USER_NAME:x:$USER_ID:$GROUP_ID::$USER_HOME:/bin/bash" >> /etc/passwd && echo "$USER_NAME:x:$GROUP_ID:" >> /etc/group && \
    mkdir -p "$USER_HOME" && chown "$USER_ID:$GROUP_ID" "$USER_HOME"; }
ENV PATH=${USER_HOME}/.local/bin:${PATH}
USER ${USER_ID}:${GROUP_ID}
# To a file first: a pipe into bash would hide a download that failed. WebFetch's preflight goes straight to
# api.anthropic.com, which the gateway refuses by design.
RUN export HOME="$USER_HOME" && curl -fsSL --retry 5 https://claude.ai/install.sh -o /tmp/claude-install.sh && \
    bash /tmp/claude-install.sh && rm /tmp/claude-install.sh && claude --version && \
    mkdir -p "$HOME/.claude" && printf '{"skipWebFetchPreflight":true}' > "$HOME/.claude/settings.json"
# Sandcastle starts the image as it is, so it stays up by itself, and its first process reaps what the others leave.
ENTRYPOINT []
CMD ["/bin/sh", "-c", "trap 'exit 0' TERM; while sleep 1 & wait $!; do :; done"]
