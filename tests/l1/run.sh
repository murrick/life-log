#!/bin/sh
# Usage: tests/l1/run.sh /path/to/qualified/l1-probe-es01d2c3a
set -eu
probe=${1:?Provide the qualified Probe directory}
cd "$(dirname "$0")/../.."
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
base=SaidIt/src/main/java/com/goodecho/app
probe_sources="$probe/app/src/main/java/org/lifelog/l1probe"
for source in "$probe/tests/HostChecks.java" "$probe_sources/PcmInput.java"; do
    sed 's/^package org.lifelog.l1probe;/package com.goodecho.app;/' "$source" > "$work/${source##*/}"
done
javac --release 8 -d "$work" "$base/BoundaryDetector.java" "$base/Signal.java" \
    "$base/CaptureTimeline.java" "$base/OpusRingBuffer.java" "$base/PersistenceBoundary.java" \
    "$base/PersistenceGate.java" "$base/L1Continuity.java" tests/l0/CaptureChecks.java tests/l1/IntegrationChecks.java
javac -cp "$work" -d "$work" "$work/HostChecks.java" "$work/PcmInput.java"
java -cp "$work" com.goodecho.app.CaptureChecks
java -cp "$work" com.goodecho.app.IntegrationChecks
java -cp "$work" com.goodecho.app.HostChecks "$probe/tests/reference-vad.csv"
