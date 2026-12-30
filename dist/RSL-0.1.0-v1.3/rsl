#!/bin/sh
set -eu
RSL_HOME=$(CDPATH='' cd -- "$(dirname -- "$0")" && pwd -P)
export RSL_HOME
export RSL_LIBRARY="${RSL_LIBRARY:-$RSL_HOME/library}"
exec "${JAVA_HOME:+$JAVA_HOME/bin/}java" -Dfile.encoding=UTF-8 -cp "$RSL_HOME/tools/lib/*" dev.rsl.tools.Main "$@"
