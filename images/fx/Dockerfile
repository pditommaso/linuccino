# fx (https://github.com/vercel-labs/fx), a coding agent, with Python and git for its commands
FROM python:3.13-slim
ARG VERSION=0.0.21
ARG SHA256=4577b9ee7bdd052a4ff77301b7205ddf39fad1ad7060a1535e9a9b18ef015bfa
ADD --checksum=sha256:${SHA256} https://github.com/vercel-labs/fx/releases/download/v${VERSION}/fx-linux-aarch64.tar.gz /tmp/fx.tar.gz
# The archive also has fx's licence and notices, which must stay with it
RUN mkdir /opt/fx && tar xzf /tmp/fx.tar.gz -C /opt/fx && rm /tmp/fx.tar.gz && ln -s /opt/fx/fx /usr/local/bin/fx \
 && apt-get update && apt-get install -y --no-install-recommends git && rm -rf /var/lib/apt/lists/*
COPY settings.json /root/.fx/settings.json
ENV FX_AUTO_UPGRADE=0
WORKDIR /work
ENTRYPOINT ["fx"]
LABEL org.opencontainers.image.source=https://github.com/pditommaso/linuccino \
      org.opencontainers.image.description="The fx coding agent, for Linuccino (linux/arm64)"
