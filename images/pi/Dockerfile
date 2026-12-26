# Pi (https://github.com/earendil-works/pi), a coding agent on Node.js, with git and the search tools it would download
FROM node:22-slim
ARG VERSION=1.12.0
RUN apt-get update && apt-get install -y --no-install-recommends ca-certificates git ripgrep fd-find && rm -rf /var/lib/apt/lists/* \
 && ln -s /usr/bin/fdfind /usr/local/bin/fd \
 && npm install -g --ignore-scripts --no-audit --no-fund @earendil-works/pi-coding-agent@${VERSION} && npm cache clean --force
WORKDIR /work
ENTRYPOINT ["pi"]
LABEL org.opencontainers.image.source=https://github.com/pditommaso/linuccino \
      org.opencontainers.image.description="The Pi coding agent, for Linuccino (linux/arm64)"
