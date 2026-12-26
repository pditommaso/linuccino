#!/bin/sh
# Build step: a training run, from which Java makes build/linuccino.aot (loaded classes and profiles; compiled code from
# Java 28). The launcher uses that file if it is there. Needs no network: Debian stands in for an image already pulled.
cd "$(dirname "$0")/.." || exit 1
rm -f build/linuccino.aot
t=$(mktemp -d); trap 'rm -rf "$t"' EXIT
d=0000000000000000000000000000000000000000000000000000000000000000
for i in debian alpine; do [ -f assets/$i.erofs ] && ln -s "$PWD/assets/$i.erofs" "$t/$d.v1.erofs" && break; done
echo '{"config":{"Env":["PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"]}}' > "$t/$d.v1.json"
printf 'sha256:%s' $d > "$t/registry-1.docker.io_library_train_latest.ref"
WORK='i=0; while [ $i -lt 2000 ]; do i=$((i+1)); done; ls -lR /usr/lib | sort | tail -1; head -c 300000 /dev/zero | sha256sum
find /usr/share -type f | head -400 | xargs cat | tee /tmp/t | gzip -c | gzip -dc | cksum; sed -e "s/[aeiou]/_/g" /tmp/t | grep -c "_t_"
command -v perl && perl -MPOSIX -MList::Util=sum -MScalar::Util -e '\''my %h; $h{$_ % 97} .= sqrt($_) for 1..20000;
  my $s = join ",", map { "$_=>q($h{$_})" } sort keys %h; my $n = 0; $n++ while $s =~ /(\d+)\.(\d+)/g; my %r = eval $s; print $n, " ", floor(1.5 + sum keys %r), "\n"'\''; true'
JAVA_OPTS="$JAVA_OPTS -Dlinuccino.cache=$t -XX:AOTCacheOutput=build/linuccino.aot" ./linuccino run train sh -c "$WORK" \
  < /dev/null > build/aot.log 2>&1
rm -f build/linuccino.aot.config
[ -f build/linuccino.aot ] || { echo "no AOT cache, see build/aot.log. To build without it: ./gradlew build -x aot" >&2; exit 1; }
