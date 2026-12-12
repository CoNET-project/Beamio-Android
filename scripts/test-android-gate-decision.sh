#!/usr/bin/env bash
# Stub tests for scripts/android-gate-decision.sh (no gate is run; the inputs are the stubbed exit codes).
# Row format: name variant q frozen gate singlezip expected(0 accept / 1 refuse / 2 usage)
# q=1 means the caller still passes the retired --qa-requested flag: the script refuses it as an unknown argument (usage 2).
set -uo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
DEC="$HERE/android-gate-decision.sh"
pass=0; fail=0
check() {
	local name="$1" v="$2" q="$3" f="$4" g="$5" s="$6" want="$7" got
	if [[ "$q" == 1 ]]; then
		"$DEC" --variant "$v" --qa-requested 1 --frozen-requested "$f" --gate-rc "$g" --singlezip-rc "$s" >/dev/null 2>&1; got=$?
	else
		"$DEC" --variant "$v" --frozen-requested "$f" --gate-rc "$g" --singlezip-rc "$s" >/dev/null 2>&1; got=$?
	fi
	if [[ "$got" == "$want" ]]; then pass=$((pass+1)); echo "ok   $name (exit $got)"; else fail=$((fail+1)); echo "FAIL $name: want $want got $got"; fi
}
check "release gate 4 (no test manifest) -> refuse"               release 0 0 4 0 1
check "release gate 4 with retired test-manifest flag -> usage 2" release 1 0 4 0 2
check "unknown variant gate 4 with retired flag -> usage 2"       unknown 1 0 4 0 2
check "unknown variant gate 0 (no manifest) -> refuse"            unknown 0 0 0 0 1
check "unknown variant gate 0 with frozen -> refuse"              unknown 0 1 0 0 1
check "unknown variant gate 4 -> refuse"                          unknown 0 0 4 0 1
check "release formal gate 0 -> accept"                           release 0 0 0 0 0
check "release formal gate 0 with frozen -> accept"               release 0 1 0 0 0
check "release gate 0 but single-ZIP fails -> refuse"             release 0 0 0 1 1
check "release gate 0 with retired flag -> usage 2"               release 1 0 0 0 2
check "release gate 1 (no test manifest) -> refuse"               release 0 0 1 0 1
check "release gate 7 (no test manifest) -> refuse"               release 0 0 7 0 1
check "release gate 1 with retired flag -> usage 2"               release 1 0 1 0 2
check "release gate 7 with retired flag -> usage 2"               release 1 0 7 0 2
check "bad variant argument -> usage 2"                           bogus 0 0 0 0 2
check "non-numeric gate rc -> usage 2"                            release 0 0 x 0 2
echo "passed=$pass failed=$fail"
[[ $fail -eq 0 ]]
