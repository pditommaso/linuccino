# fx (https://github.com/vercel-labs/fx), a coding agent, with git for its commands
ARG VERSION=0.0.21
FROM scratch AS fx-arm64
ARG VERSION
ADD --checksum=sha256:4577b9ee7bdd052a4ff77301b7205ddf39fad1ad7060a1535e9a9b18ef015bfa \
    https://github.com/vercel-labs/fx/releases/download/v${VERSION}/fx-linux-aarch64.tar.gz /fx.tar.gz
FROM scratch AS fx-amd64
ARG VERSION
ADD --checksum=sha256:60aed37d851e524c262187e4b7a3403ed6a85581f0dbf735a1f71b01467a22b1 \
    https://github.com/vercel-labs/fx/releases/download/v${VERSION}/fx-linux-x86_64.tar.gz /fx.tar.gz
FROM fx-${TARGETARCH} AS fx

FROM debian:13-slim
RUN apt-get update && apt-get install -y --no-install-recommends ca-certificates git && rm -rf /var/lib/apt/lists/*
# The archive also has fx's licence and notices, which must stay with it
RUN --mount=from=fx,target=/dl mkdir /opt/fx && tar xzf /dl/fx.tar.gz -C /opt/fx && ln -s /opt/fx/fx /usr/local/bin/fx
COPY settings.json /root/.fx/settings.json
ENV FX_AUTO_UPGRADE=0
WORKDIR /work
ENTRYPOINT ["fx"]
LABEL org.opencontainers.image.source=https://github.com/pditommaso/linuccino \
      org.opencontainers.image.description="The fx coding agent, for Linuccino"
