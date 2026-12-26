#!/bin/sh
# Download the kernel and distro images (pinned, checksummed) and rebuild the sample guest app.
set -e
cd "$(dirname "$0")/.."; mkdir -p assets build
R=https://github.com/pithings/unkernel/releases/download/v0.3.0-261211-8c60aa6
for f in unkernel.wasm alpine.erofs debian.erofs; do [ -f assets/$f ] || curl -fL -o assets/$f $R/$f; done
shasum -a 256 -c <<SUMS
462be42ae29e3b0797dbb49fd55bf1a092d8b7f31c4dcd781c42038edd52d61b  assets/unkernel.wasm
562fe5903b78ff621cb06ba89c16a07a62eb951fbbad3a2873975a09541c28bc  assets/alpine.erofs
15c80aff5089bf6cbcd82964bcecafa1bea5086aa526170bcbd4974b947cdf78  assets/debian.erofs
SUMS
(cd guest/hello && CGO_ENABLED=0 GOOS=linux GOARCH=arm64 go build -trimpath -ldflags='-s -w' -o ../../build/hello .)
(cd guest/init && CGO_ENABLED=0 GOOS=linux GOARCH=arm64 go build -trimpath -ldflags='-s -w' -o ../../assets/init .)
COPYFILE_DISABLE=1 tar --format ustar -cf assets/hello.tar -C build hello
