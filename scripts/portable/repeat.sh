# A fresh RAM-only guest. No host mounts, tools or network routes are required.
. /selection
export RSL_ENGINE_HOME=/engine
export JAVA_TOOL_OPTIONS="$JFLAGS"
echo RSL_IMPORT
tool unpack /kit/package.rsproj --out /work/restored >import.json || die unpack
cat import.json
BP=/work/restored/out/candidates/selected.rsbp
echo RSL_RECOMPILE
tool compile --project /work/restored --test "$TEST" --out /work/rebuilt >compile.json || die recompile
tool diff "$BP" /work/rebuilt/candidate.rsbp >diff.json || die diff
echo RSL_REFERENCE
tool test --project /work/restored --blueprint "$CANDIDATEID" --spec "$SPECID" \
    --report "/work/restored/out/runs/$RUNID/report.json" >old.json || die archived
mkdir -p /work/by-spec /work/by-run
repeat() {
    group="$1"
    shift
    echo "RSL_START $group $(date -u +%FT%TZ)"
    tool test --project /work/restored --blueprint "$CANDIDATEID" --results "/work/$group" --offline "$@" >"$group.json" &
    child=$!
    while kill -0 "$child" 2>/dev/null; do
        sleep 10
        for log in "$group"/run-*/server.log; do
            [ -f "$log" ] && tail -n 1 "$log" | cut -c 1-180
        done
    done
    wait "$child" || {
        tail -n 2 "$group.json" | cut -c 1-350
        for log in "$group"/run-*/server.log; do
            [ -f "$log" ] && tail -n 25 "$log" | cut -c 1-230
        done
        die "$group"
    }
    echo "RSL_END $group $(date -u +%FT%TZ)"
}
repeat by-spec --spec "$SPECID"
repeat by-run --spec-from-run "$RUNID"
echo RSL_PORTABLE_EVIDENCE_BEGIN
set --
for original in by-*/run-*/observations.json by-*/run-*/history.rsev; do
   if [ -f "$original" ]; then set -- "$@" "$original"; fi
done
tar -czf - jvm.log import.json compile.json diff.json old.json by-*.json \
   by-*/run-*/report.json "$@" by-*/run-*/execution.json \
   by-*/run-*/site.json by-*/run-*/profile-check.json by-*/run-*/gametest.xml \
   by-*/run-*/tick-usage.json by-*/run-*/installation.json by-*/run-*/acceptance.json | base64
echo RSL_PORTABLE_EVIDENCE_END
echo RSL_GUEST_PASS
sync
reboot -f
while :; do sleep 30; done
