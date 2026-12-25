#!/usr/bin/env bash
# A candidate's upgrade rehearsal (JF-450): the last published release, installed by its own install.sh and seeded with
# invented data, upgraded to the candidate's bundle by that release's own `jclaw.sh upgrade`, then read back. --large
# upgrades the oldest release GitHub still lists, holding 400,000 messages, instead, so startup work whose cost grows
# with an install's history shows (JF-898). Usage, steps and exit codes: bin/README.md.
set -euo pipefail

large=false
if [[ "${1:-}" == "--large" ]]; then
    large=true
    shift
fi
if [[ $# -ne 1 || ! -f "$1" ]]; then
    echo "Usage: bin/upgrade-rehearsal.sh [--large] <the candidate's jclaw-bundle.zip>" >&2
    exit 2
fi
candidate_zip="$(cd "$(dirname "$1")" && pwd)/$(basename "$1")"
seed_sql="$(cd "$(dirname "$0")" && pwd)/upgrade-rehearsal-seed.sql"
repo=${JCLAW_REHEARSAL_REPO:-tsukhani/jclaw}
work=$(mktemp -d "${TMPDIR:-/tmp}/jclaw-rehearsal.XXXXXX")
app="$work/jclaw"
jar="$work/cookies"
port=""
provider_pid=""
step="finding the last release"
started=$SECONDS
# The Java Play starts on: JAVA_HOME's, else the PATH's, which on the Jenkins host is an older JDK.
java_bin=""
[[ -z "${JAVA_HOME:-}" || ! -x "$JAVA_HOME/bin/java" ]] || java_bin="$JAVA_HOME/bin"

say() { echo "[rehearsal] $*"; }
fail() {
    echo "[rehearsal] FAILED while $step: $1" >&2
    [[ -n "${2:-}" && -f "$2" ]] && sed -n '1,$p' "$2" | tail -n 40 >&2
    exit 1
}
cleanup() {
    if [[ -n "$port" && -x "$app/jclaw.sh" ]]; then
        "$app/jclaw.sh" --backend-port "$port" stop > /dev/null 2>&1 || true
    fi
    if [[ -f "$app/server.pid" ]]; then
        kill -TERM "$(cat "$app/server.pid")" 2> /dev/null || true
    fi
    [[ -z "$provider_pid" ]] || kill -TERM "$provider_pid" 2> /dev/null || true
    if [[ -n "${JCLAW_REHEARSAL_LOGS:-}" ]]; then
        mkdir -p "$JCLAW_REHEARSAL_LOGS"
        cp -R "$app/logs" "$work"/*.log "$JCLAW_REHEARSAL_LOGS"/ 2> /dev/null || true
    fi
    rm -rf "$work"
}
trap cleanup EXIT

# The first port from $1 nothing answers on: a build host runs other services, and the test suite's own port.
free_port() {
    local p
    for p in $(seq "$1" 19499); do
        if ! (exec 3<> "/dev/tcp/127.0.0.1/$p") 2> /dev/null; then
            echo "$p"
            return 0
        fi
    done
    return 1
}

api() {
    local method=$1 path=$2
    shift 2
    curl -fsS --max-time 60 -X "$method" -c "$jar" -b "$jar" -H 'Content-Type: application/json' "$@" \
        "http://127.0.0.1:$port$path"
}

wait_ready() {
    local want=$1 status=""
    for _ in $(seq 1 120); do
        status=$(curl -fsS --max-time 5 "http://127.0.0.1:$port/api/status" 2> /dev/null) && break
        status=""
        sleep 2
    done
    jq -e --arg v "$want" '.status == "ok" and .applicationVersion == $v' <<< "${status:-null}" > /dev/null \
        || fail "/api/status did not report ok for $want within 240 s (it answered: ${status:-nothing})" "$app/logs/application.log"
}

# What the upgraded boot added to the log, which survives a rollback.
boot_log() {
    tail -n "+$((log_lines + 1))" "$app/logs/application.log" 2> /dev/null || true
}

# A failed schema change. Hibernate logs one and boots on regardless, so a boot that answers can still have lost it.
ddl_failure() {
    boot_log | grep -m 1 -E 'Error executing DDL|GenerationTarget encountered exception|SchemaManagementException' || true
}

# Why a boot that never answered failed: a failed schema change first, else its first error.
boot_failure() {
    local line
    line=$(ddl_failure)
    [[ -n "$line" ]] || line=$(boot_log | grep -m 1 -E ' ERROR ' || true)
    echo "${line:-nothing}"
}

login() {
    api POST /api/auth/login -d "$(jq -nc --arg p "$password" '{username: "admin", password: $p}')" > /dev/null \
        || fail "the admin login was refused"
}

# What the rehearsal seeded, as the API reads it back: a change in any of it is data the upgrade lost or altered.
snapshot() {
    local conversations
    conversations=$(api GET "/api/conversations?agentId=$agent_id&limit=200")
    {
        api GET /api/agents | jq -c '[.[] | select(.name == "rehearsal-agent") | {name, modelProvider, modelId}]'
        api GET /api/prompts | jq -c '[.[] | select(.title == "Rehearsal prompt") | {title, content, category}]'
        api GET /api/config/rehearsal.marker | jq -c '{key, value}'
        jq -r '.[].id' <<< "$conversations" | sort -n | while read -r id; do
            api GET "/api/conversations/$id/messages?limit=500" \
                | jq -c --arg id "$id" '{conversation: $id, messages: [.[] | {role, content}]}'
        done
    }
}

# The small leg's data, through the release's own API: an agent, a prompt, a config key and three conversations.
seed_api() {
    password=$(head -c 48 /dev/urandom | base64 | tr -dc 'A-Za-z0-9' | head -c 32)
    api POST /api/auth/setup -d "$(jq -nc --arg p "$password" '{password: $p}')" > /dev/null || fail "the admin password was refused"
    login
    # Chat turns need a provider, so an OpenAI-compatible stand-in answers each with invented text. The turns then run
    # through the release's own chat code and store real conversations, which nothing sweeps away afterwards.
    provider_port=$(free_port "$((port + 1))") || fail "no free port for the stand-in provider"
    cat > "$work/provider.py" <<'PY'
import json
import sys
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

REPLY = "An invented reply for the upgrade rehearsal."
USAGE = {"prompt_tokens": 10, "completion_tokens": 8, "total_tokens": 18}


class Provider(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def send_json(self, payload):
        body = json.dumps(payload).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        self.send_json({"object": "list", "data": [{"id": "rehearsal-model", "object": "model"}]})

    def do_POST(self):
        length = int(self.headers.get("Content-Length") or 0)
        request = json.loads(self.rfile.read(length) or b"{}")
        if not request.get("stream"):
            message = {"role": "assistant", "content": REPLY}
            self.send_json({"id": "r", "object": "chat.completion", "model": "rehearsal-model", "usage": USAGE,
                            "choices": [{"index": 0, "message": message, "finish_reason": "stop"}]})
            return
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.end_headers()
        for choice, extra in (({"index": 0, "delta": {"role": "assistant", "content": REPLY}}, {}),
                              ({"index": 0, "delta": {}, "finish_reason": "stop"}, {"usage": USAGE})):
            chunk = {"id": "r", "object": "chat.completion.chunk", "model": "rehearsal-model", "choices": [choice]}
            self.wfile.write(b"data: " + json.dumps({**chunk, **extra}).encode() + b"\n\n")
        self.wfile.write(b"data: [DONE]\n\n")


ThreadingHTTPServer(("127.0.0.1", int(sys.argv[1])), Provider).serve_forever()
PY
    python3 -I "$work/provider.py" "$provider_port" &
    provider_pid=$!
    api POST /api/config -d "$(jq -nc --arg u "http://127.0.0.1:$provider_port/v1" '{key: "provider.rehearsal.baseUrl", value: $u}')" \
        > /dev/null || fail "the provider's base URL was refused"
    api POST /api/config -d '{"key":"provider.rehearsal.apiKey","value":"rehearsal"}' > /dev/null || fail "the provider's key was refused"
    agent_id=$(api POST /api/agents -d '{"name":"rehearsal-agent","modelProvider":"rehearsal","modelId":"rehearsal-model"}' \
        | jq -er '.id') || fail "the agent was refused"
    category=$(api GET /api/prompts/categories | jq -r '.[0].value')
    api POST /api/prompts -d "$(jq -nc --arg c "$category" \
        '{title: "Rehearsal prompt", content: "Invented text for the upgrade rehearsal.", category: $c}')" > /dev/null \
        || fail "the prompt was refused"
    api POST /api/config -d '{"key":"rehearsal.marker","value":"seeded before the upgrade"}' > /dev/null \
        || fail "the config key was refused"
    # A send with no conversation joins the agent's live one, so /new opens each of the three, with its greeting.
    for n in 1 2 3; do
        conversation=$(api POST /api/chat/send -d "$(jq -nc --argjson a "$agent_id" '{agentId: $a, message: "/new"}')" \
            | jq -er '.conversationId') || fail "/new opened no conversation for turn $n"
        for m in "Invented question $n for the rehearsal." "A follow-up to question $n."; do
            api POST /api/chat/send -d "$(jq -nc --argjson a "$agent_id" --argjson c "$conversation" --arg m "$m" \
                '{agentId: $a, conversationId: $c, message: $m}')" > /dev/null \
                || fail "a chat turn in conversation $conversation was refused" "$app/logs/application.log"
        done
    done
    before=$(snapshot)
    counts=$(jq -sc '[.[] | select(type == "object" and has("messages")) | .messages | length]' <<< "$before")
    [[ "$counts" == "[5,5,5]" ]] || fail "the three conversations stored $counts messages, not five each: $before"
    say "Seeded $prev in $((SECONDS - started)) s: an agent, a prompt, a config key and three conversations of five messages."
}

read_back_api() {
    login
    after=$(snapshot)
    if [[ "$after" != "$before" ]]; then
        diff <(echo "$before") <(echo "$after") > "$work/diff.txt" || true
        fail "the upgraded $candidate reads back the seeded data differently (before < > after)" "$work/diff.txt"
    fi
}

# H2's own tools on the install's database, which a running server holds locked.
h2() {
    local tool=$1 java="${java_bin:+$java_bin/}java" jars
    shift
    jars=("$app"/framework/lib/h2-*.jar)
    "$java" -cp "${jars[0]}" "org.h2.tools.$tool" -url "jdbc:h2:file:$app/data/jclaw;MODE=MYSQL" -user "" -password "" "$@"
}

seeded_count() {
    echo "(SELECT COUNT(*) FROM $1 WHERE ID BETWEEN 1000001 AND 1000000 + $2)"
}

# The operator's seeded data as the database holds it, which an upgrade must keep whole.
readonly KEPT="conversations/messages/memories/tasks/task runs/task run messages/compactions/subagent runs/characters of message text"
history_counts() {
    h2 Shell -sql "SELECT $(seeded_count CONVERSATION 4000) || '/' || $(seeded_count MESSAGE 400000) || '/' ||
        $(seeded_count MEMORY 8500) || '/' || $(seeded_count TASK 300) || '/' || $(seeded_count TASK_RUN 3000) || '/' ||
        $(seeded_count TASK_RUN_MESSAGE 24000) || '/' || $(seeded_count SESSION_COMPACTION 700) || '/' ||
        $(seeded_count SUBAGENT_RUN 700) || '/' ||
        (SELECT SUM(LENGTH(CONTENT)) FROM MESSAGE WHERE ID BETWEEN 1000001 AND 1400000) AS SEEDED" \
        | sed -n '2p' | tr -d '[:space:]'
}

# The seeded logs and metrics, which the release's own retention and rollup jobs may thin: reported, not compared.
readonly LOAD="events/compression metrics/latency samples/compression rollups/their events"
load_counts() {
    h2 Shell -sql "SELECT $(seeded_count EVENT_LOG 800000) || '/' || $(seeded_count COMPRESSION_METRICS 2600000) || '/' ||
        $(seeded_count LATENCY_METRICS 340000) || '/' || (SELECT COUNT(*) FROM COMPRESSION_ROLLUPS) || '/' ||
        (SELECT COALESCE(SUM(EVENTS), 0) FROM COMPRESSION_ROLLUPS) AS SEEDED" \
        | sed -n '2p' | tr -d '[:space:]'
}

# The large leg's data, by SQL into the release's own schema: its first boot created that schema and the main agent
# the rows belong to.
seed_history() {
    "$app/jclaw.sh" --backend-port "$port" stop > "$work/stop.log" 2>&1 || fail "jclaw.sh stop exited non-zero" "$work/stop.log"
    h2 RunScript -script "$seed_sql" > "$work/seed.log" 2>&1 || fail "H2 refused the seed's SQL" "$work/seed.log"
    seeded=$(history_counts)
    [[ "$seeded" == 4000/400000/8500/300/3000/24000/700/700/* ]] \
        || fail "the seed stored $seeded $KEPT, not every row upgrade-rehearsal-seed.sql writes"
    local load
    load=$(load_counts)
    # A rollup short of its metrics is rebuilt whole at start, which no live install showed: it would test the seed.
    [[ "$load" == 800000/2600000/340000/*/2600000 ]] \
        || fail "the seed stored $load $LOAD: its rollup must count each of its 2,600,000 compression metrics once"
    say "Seeded $prev in $((SECONDS - started)) s, $(du -sh "$app/data" | cut -f1) on disk: $seeded $KEPT, and $load $LOAD."
}

# One seeded conversation as the candidate's API serves it, then the whole history as its database holds it.
read_back_history() {
    password=$(head -c 48 /dev/urandom | base64 | tr -dc 'A-Za-z0-9' | head -c 32)
    api POST /api/auth/setup -d "$(jq -nc --arg p "$password" '{password: $p}')" > /dev/null \
        || fail "the candidate refused an admin password"
    login
    served=$(api GET "/api/conversations/1000001/messages?limit=500") || fail "the candidate refused seeded conversation 1000001"
    # Its 100 rows as upgrade-rehearsal-seed.sql writes them, for X = 1 to 100.
    jq -e '[.[] | {id, role, content}] == [range(1; 101) as $x | {
            id: (1000000 + $x),
            role: (if $x % 4 == 0 then "user" elif $x % 4 == 2 then "tool" else "assistant" end),
            content: (if $x % 4 == 0 then "please look at this " * 15 + ($x | tostring)
                      elif $x % 4 == 1 then "Let me check that for you. " * 10
                      elif $x % 4 == 2 then "<div>fetched page text with plenty of words</div> " * 120
                      else "Here is what I found after reading the page. " * 33 end)}]' <<< "$served" > /dev/null \
        || fail "the candidate serves seeded conversation 1000001 otherwise than the seed wrote it: $(jq -c '[.[] | {id, role}]' <<< "$served" | head -c 600)"
    "$app/jclaw.sh" --backend-port "$port" stop > "$work/stop.log" 2>&1 || fail "jclaw.sh stop exited non-zero" "$work/stop.log"
    local after
    after=$(history_counts)
    [[ "$after" == "$seeded" ]] || fail "the upgraded database holds $after $KEPT, where the seed stored $seeded"
    say "The upgraded database holds every seeded row, and $(load_counts) $LOAD."
}

# How long each boot the upgrade ran took to start, as Play logs it: JPAPlugin's share is Hibernate's schema update, and
# afterApplicationStart the startup jobs.
boot_times() {
    boot_log | sed -n -E 's/.*Started in ([0-9]+) ms.* onApplicationStart\.play\.db\.jpa\.JPAPlugin=([0-9]+).* afterApplicationStart=([0-9]+).*/\1 ms (schema \2 ms, startup jobs \3 ms)/p' \
        | paste -s -d ';' - || true
}

# The seed writes past the search index, so the candidate rebuilds it once it answers (JF-900). Waits for the end, then
# prints that start's time beside the time of one that waits for the rebuild, as every start did before.
search_rebuild() {
    local ended="" start_ms took
    for _ in $(seq 1 600); do
        ended=$(boot_log | grep -m 1 -E 'Search index rebuild (finished|failed in)' || true)
        [[ -z "$ended" ]] || break
        sleep 1
    done
    [[ -n "$ended" ]] || fail "the search index was not rebuilt within 10 min of the start"
    took=$(sed -n -E 's/.*Search index rebuild finished: rows=[0-9]+ in ([0-9]+) s.*/\1/p' <<< "$ended")
    [[ -n "$took" ]] || fail "the search index was not rebuilt: $ended"
    # The last start's: the one before it is the AOT training run, which leaves the rebuild to the real start.
    start_ms=$(boot_log | sed -n -E 's/.*Started in ([0-9]+) ms.*/\1/p' | tail -n 1)
    [[ -n "$start_ms" ]] || fail "the upgraded boot logged no Started in line"
    say "The start took $start_ms ms and the search index's rebuild $took s after it (${ended##*finished: }):" \
        "a start that waits for the rebuild takes about $((start_ms + took * 1000)) ms."
}

if $large; then
    step="finding the oldest release"
    prev=${JCLAW_REHEARSAL_LARGE_BASE:-}
    if [[ -z "$prev" ]]; then
        # Ordered as the RELEASE build's cleanup prunes, so this is the oldest release it keeps: a pinned one was
        # deleted under the leg (JF-1039).
        prev=$(gh release list --repo "$repo" --limit 100 --json tagName,createdAt,isDraft,isPrerelease \
            --jq '[.[] | select((.isDraft or .isPrerelease) | not)] | sort_by(.createdAt) | .[0].tagName // empty') \
            || fail "gh could not list the releases of $repo"
        [[ -n "$prev" ]] || fail "$repo lists no published release to upgrade"
    fi
else
    prev=$(gh release view --repo "$repo" --json tagName --jq .tagName) || fail "gh could not read the latest release of $repo"
fi
candidate=$(unzip -p "$candidate_zip" jclaw/conf/application.conf | sed -n 's/^application\.version=//p')
[[ -n "$candidate" ]] || fail "$candidate_zip holds no jclaw/conf/application.conf with an application.version"
say "Upgrading $prev, as users install it, to the candidate's $candidate."

step="downloading $prev"
mkdir "$work/download"
gh release download "$prev" --repo "$repo" -p jclaw-bundle.zip -p install.sh -p SHA256SUMS -D "$work/download" > /dev/null \
    || fail "gh could not download $prev's jclaw-bundle.zip, install.sh and SHA256SUMS"
for asset in jclaw-bundle.zip install.sh; do
    # -m 1: a release's SHA256SUMS can list install.sh twice.
    (cd "$work/download" && grep -m 1 " $asset\$" SHA256SUMS | shasum -a 256 -c - > /dev/null 2>&1) \
        || fail "$prev's $asset does not match its published SHA256SUMS"
done

step="installing $prev"
# By the release's own install.sh, whose .jclaw-manifest lets the upgrade replace a conf/application.conf nobody edited;
# without it the candidate runs on the old release's conf. It takes the bundle checked above and the Java Play starts
# on, answers no to every question (on Linux, installing bubblewrap with sudo), and leaves the start to the rehearsal.
# The `jclaw` command and shell completion it and the upgrade write go to $work, not the host's home.
export JCLAW_BIN_DIR="$work/bin" XDG_DATA_HOME="$work/share"
JCLAW_HOME="$work" JCLAW_VERSION="$prev" JCLAW_BUNDLE_URL="file://$work/download/jclaw-bundle.zip" JCLAW_NO_JRE=1 \
    JCLAW_NO_START=1 JCLAW_NO_RC_EDIT=1 JCLAW_ASSUME_YES="" JCLAW_TTY="$work/no-tty" PATH="${java_bin:+$java_bin:}$PATH" \
    sh "$work/download/install.sh" > "$work/install.log" 2>&1 \
    || fail "$prev's install.sh exited non-zero" "$work/install.log"

step="booting $prev"
# Apart from the small leg's ports, since a build runs both legs side by side.
first_port=19400
$large && first_port=19450
port=$(free_port "$first_port") || fail "no free port between $first_port and 19499"
"$app/jclaw.sh" --backend-port "$port" start > "$work/start.log" 2>&1 || fail "jclaw.sh start exited non-zero" "$work/start.log"
wait_ready "${prev#v}"

step="seeding $prev"
if $large; then seed_history; else seed_api; fi

step="upgrading $prev to $candidate"
log_lines=$(wc -l < "$app/logs/application.log")
upgrading=$SECONDS
if ! JCLAW_UPGRADE_ASSET_URL="file://$candidate_zip" "$app/jclaw.sh" --backend-port "$port" upgrade --version "v$candidate" \
    --yes > "$work/upgrade.log" 2>&1; then
    # A start that never answered logs no error of its own, only the upgrader's verdict on it.
    verdict=$(grep -m 1 -E '^Error: .*(did not answer|did not come up)' "$work/upgrade.log" || true)
    fail "jclaw.sh upgrade exited non-zero${verdict:+ ($verdict)}, and the failed boot logged: $(boot_failure)" "$work/upgrade.log"
fi
holds_candidates() {
    [[ "$(unzip -p "$candidate_zip" "jclaw/$1" | shasum -a 256 | cut -d' ' -f1)" \
        == "$(shasum -a 256 < "$app/$1" | cut -d' ' -f1)" ]]
}
# The candidate may carry the release's own version, so the tree itself shows that the swap happened.
holds_candidates jclaw.sh || fail "the install still holds $prev's jclaw.sh, so the upgrade did not swap the tree" "$work/upgrade.log"
holds_candidates conf/application.conf \
    || fail "the upgrade kept $prev's conf/application.conf as the operator's, though nothing edited it" "$work/upgrade.log"
grep '^==> ' "$work/upgrade.log" | sed 's/^/[rehearsal]   /'
# jclaw.sh starts on without the cache when the AOT training boot dies, and the real start then redoes that boot's
# one-time work inside the time the upgrade waits, so a run of 2026-12-08 passed at 121 s after a training OOM.
if grep -q 'AOT cache: training failed' "$work/upgrade.log"; then
    fail "the first boot after the upgrade, the AOT training run, failed: $(grep -A 5 'AOT cache: training failed' "$work/upgrade.log" \
        | sed -n '2,6p' | sed -E 's/^ +//' | grep -v -E 'exec:|args:' | paste -s -d '|' -)" "$work/upgrade.log"
fi

step="booting the upgraded $candidate"
wait_ready "$candidate"
# Hibernate logs a failed schema update and boots on regardless, so its log says what /api/status cannot.
migration=$(ddl_failure)
[[ -z "$migration" ]] || fail "the upgraded boot logged a failed schema change: $migration"

if $large; then
    step="waiting for the search index's rebuild"
    search_rebuild
fi

step="reading back what $prev stored"
if $large; then read_back_history; else read_back_api; fi

# A file $prev shipped and the candidate does not goes with the upgrade, or, after one from a release that listed no
# files, with the candidate's first start (JF-522). Only an unchanged copy counts: one the install changed stays.
step="looking for what $prev shipped and $candidate does not"
entries() { unzip -Z1 "$1" | sed -n 's|^jclaw/||p' | grep -v '/$' | sort; }
entries "$candidate_zip" > "$work/candidate-files.txt"
left=$(entries "$work/download/jclaw-bundle.zip" \
    | grep -v -E '^(precompiled|lib|framework|modules|public/spa|workspace|data|logs|certs|tmp)/|^\.classpath$|^skills/[^/]+/credentials/' \
    | comm -23 - "$work/candidate-files.txt" \
    | while IFS= read -r rel; do
        [[ -f "$app/$rel" ]] || continue
        [[ "$(shasum -a 256 < "$app/$rel" | cut -d' ' -f1)" \
            == "$(unzip -p "$work/download/jclaw-bundle.zip" "jclaw/$rel" | shasum -a 256 | cut -d' ' -f1)" ]] && echo "$rel"
    done || true)
[[ -z "$left" ]] || fail "the upgraded install still holds, unchanged, files $prev shipped and $candidate does not: $(tr '\n' ' ' <<< "$left")"
say "$prev upgraded to $candidate in $((SECONDS - upgrading)) s ($(boot_times)) and read back everything it stored unchanged; $((SECONDS - started)) s in all."
