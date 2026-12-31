#!/bin/busybox sh
# Runs as init in the disposable guest. It has an initial RAM disk and one serial connection.
[ "$$" = 1 ] && [ -f /paths ] && { [ -f /kit/examples/twin-pass.rsproj ] || [ -f /kit/package.rsproj ]; } || exit 1
export PATH=/bin:/usr/bin:/sbin:/usr/sbin:/java/bin
mount -t proc none /proc
mount -t sysfs none /sys
mount -t devtmpfs none /dev
mkdir -p /dev/pts /tmp /work /work/empty-library
mount -t devpts none /dev/pts
exec </dev/console >/dev/console 2>&1
export HOME=/root LANG=C.UTF-8 LC_ALL=C.UTF-8
export JAVA_HOME=/java RSL_LIBRARY=/work/empty-library RSL_HOME=/kit
export TZ=UTC
hostname rsl-offline
ip link set lo up
echo "RSL_GUEST_BOOT"
uname -a
cat /etc/alpine-release
echo "NETWORK"
ls /sys/class/net
echo "MOUNTS"
cat /proc/mounts
echo "END_MOUNTS"
cd /work
die() {
    echo "RSL_GUEST_FAILURE $1"
    for log in jvm.log java.log server.log verdict.json import.json; do
        if [ -f "$log" ]; then echo "--- $log"; tail -n 36 "$log" | cut -c 1-205; fi
    done
    sync
    reboot -f
    while :; do sleep 30; done
}
JFLAGS="-XX:ActiveProcessorCount=2 -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -Djava.awt.headless=true -Dfile.encoding=UTF-8 -Djava.io.tmpdir=/tmp"
java $JFLAGS -version >jvm.log 2>&1 || die jre
cat jvm.log
tool() {
    java $JFLAGS -Xmx768m -cp '/kit/tools/lib/*' dev.rsl.tools.Main "$@" --json 2>>java.log
}
if [ -f /repeat.sh ]; then . /repeat.sh; fi
echo "RSL_UNPACK"
tool unpack /kit/examples/twin-pass.rsproj --out /work/restored >import.json || die import
cat import.json
BP=/work/restored/out/candidates/selected.rsbp
SPEC=/work/restored/out/specs/selected.json
PROFILE=/work/restored/profiles/lab-fabric.json
echo "RSL_RECOMPILE"
tool compile --project restored --test Timing --out /work/compiled >compile.json || die recompile
tool diff "$BP" /work/compiled/candidate.rsbp >diff.json || die diff
cat diff.json
echo "RSL_ARCHIVE_REVIEW"
set -- /work/restored/out/runs/*/report.json
[ "$#" = 1 ] && [ -s "$1" ] || die "expected one packaged run"
tool test --blueprint "$BP" --spec "$SPEC" --report "$1" >old.json || die replay
mkdir -p /work/actual /work/world-process
run="run-$(cat /proc/sys/kernel/random/uuid)"
ln -s /work/actual "/work/$run"
cp "$BP" /work/actual/candidate.rsbp
cp "$SPEC" /work/actual/scenario.json
cp "$PROFILE" /work/actual/profile.json
cd /work/world-process
printf '%s\n' 'server-ip=127.0.0.1' 'server-port=0' 'level-name=world' >server.properties
echo "RSL_LINUX_GAMETEST_START $(date -u +%FT%TZ)"
. /paths
java $JFLAGS -Xmx2500m -Drsl.mode=execute -Drsl.runId="$run" -Drsl.input=/work/actual -Drsl.root=/work \
    -Drsl.rounds=3 -Drsl.window=600 -Dfabric.defaultModDistributionNamespace=official \
    -Dfabric.defaultMixinRemapType=static -Dfabric.gameJarPath="$SERVER" -Dfabric.addMods="$MODS" \
    -Dfabric-api.gametest -Dfabric-api.gametest.report-file=/work/gametest.xml \
    -cp "$CP" "$MAIN" nogui >/work/server.log 2>&1 &
serverpid=$!
while kill -0 "$serverpid" 2>/dev/null; do
    sleep 20
    tail -n 1 /work/server.log | cut -c 1-150
done
wait "$serverpid"
status=$?
cd /work
[ "$status" = 0 ] && [ -s actual/observations.json ] && [ -s gametest.xml ] || die game
echo "RSL_LINUX_GAMETEST_END $(date -u +%FT%TZ)"
tool test --blueprint "$BP" --spec "$SPEC" --report /work/actual >verdict.json || die verdict
echo "RSL_PORTABLE_EVIDENCE_BEGIN"
tar -czf - jvm.log import.json compile.json diff.json old.json gametest.xml verdict.json \
    actual/observations.json actual/site.json actual/execution.json actual/profile-check.json | base64
echo "RSL_PORTABLE_EVIDENCE_END"
echo "RSL_GUEST_PASS"
sync
reboot -f
while :; do sleep 30; done
