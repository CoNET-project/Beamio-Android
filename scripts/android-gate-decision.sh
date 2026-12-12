#!/usr/bin/env bash
# Android shell: decide whether a PWA gate result may build (caller contract, Gradle preBuild).
#   android-gate-decision.sh --variant release|unknown --frozen-requested 0|1 --gate-rc N --singlezip-rc N
# Fail-closed rule: only registered variants may pass; unknown is refused in every case.
#   1. the single-ZIP gate result comes first: singlezip-rc must be 0, else refuse;
#   2. unknown variant: refuse (any gate rc);
#   3. release: accept gate 0 only; gate 4 and everything else refused;
#   4. any other exit code, or bad arguments (exit 2, including a retired flag): refuse.
# Exit: 0 accept, 1 refuse, 2 usage error.
set -euo pipefail

VARIANT=""; FROZEN=""; GRC=""; SZRC=""
while [[ $# -gt 0 ]]; do
	case "$1" in
		--variant) VARIANT="${2:-}"; shift 2 ;;
		--frozen-requested) FROZEN="${2:-}"; shift 2 ;;
		--gate-rc) GRC="${2:-}"; shift 2 ;;
		--singlezip-rc) SZRC="${2:-}"; shift 2 ;;
		*) echo "error: unknown argument $1" >&2; exit 2 ;;
	esac
done
[[ "$VARIANT" == release || "$VARIANT" == unknown ]] || { echo "error: --variant must be release or unknown" >&2; exit 2; }
[[ "$FROZEN" == 0 || "$FROZEN" == 1 ]] || { echo "error: --frozen-requested must be 0 or 1" >&2; exit 2; }
[[ "$GRC" =~ ^[0-9]+$ ]] || { echo "error: --gate-rc must be a number" >&2; exit 2; }
[[ "$SZRC" =~ ^[0-9]+$ ]] || { echo "error: --singlezip-rc must be a number" >&2; exit 2; }

# 1. single-ZIP gate first
if [[ "$SZRC" != 0 ]]; then
	echo "REFUSE: single-ZIP gate failed (rc=$SZRC); gate rc=$GRC is not considered" >&2
	exit 1
fi

# 2. unknown variant is never accepted (fail-closed)
if [[ "$VARIANT" == unknown ]]; then
	echo "REFUSE: unregistered variant (build variant must be release)" >&2
	exit 1
fi

# 3. release: formal gate 0 only
if [[ "$VARIANT" == release ]]; then
	if [[ "$GRC" == 0 ]]; then
		echo "ACCEPT: release formal gate pass"
		exit 0
	fi
	echo "REFUSE: release accepts gate 0 only (gate rc=$GRC)" >&2
	exit 1
fi

echo "REFUSE: gate exit $GRC is not an accepted result" >&2
exit 1
