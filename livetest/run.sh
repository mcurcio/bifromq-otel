#!/usr/bin/env bash
# Live test of bifromq-otel: the official BifroMQ image, unmodified, with a pod-like plugins folder
# holding bifromq-k8s (the logins, from a real Kubernetes API server in k3s) and bifromq-otel's image
# mounted as a plugin directory. Real MQTT clients (mosquitto) log in and publish. Three broker runs:
# A without bifromq-otel, B with it, C with it failing at start. Needs only Docker; CI runs it on
# every pull request. See README.md for what each check proves and how to read the results.
#
# Usage: livetest/run.sh        (from anywhere)
#   PLUGIN_IMAGE=<ref>  test that image instead of building one from this checkout
#   LIVETEST_DIR=<dir>  where results and logs go (default: livetest/.work, gitignored)
#   STATUS_PORT=<port>  host port for bifromq-k8s's status server, which says when a broker is
#                       ready (default 19190)
#   KEEP=1              leave the containers running afterwards (remove with: run.sh clean)
set -euo pipefail

here=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$here/.." && pwd)
work=${LIVETEST_DIR:-$here/.work}
status_port=${STATUS_PORT:-19190}

# Pinned images: the broker release the plugin is built for; k3s stands in for a cluster's API; a
# JDK for jcmd; bifromq-k8s, whose release also supplies the MqttLogin type below.
broker_image=apache/bifromq:4.0.1-incubating@sha256:4f1e0f617d7666e4c218e8dfc9de4ca36fd6cd674c372017b5ec75e6b9fdfe95
k3s_image=rancher/k3s:v1.36.7-k3s1@sha256:554a006738a9a290295ac4bcd3c14ec850e75da3bec7b112da4131d5f9ab202f
mqtt_image=eclipse-mosquitto:2.0.23@sha256:6a332cc7a8dbe011cbc076180cbb76b37c6f0f55809682ea08e7980ef0112ad9
jdk_image=eclipse-temurin:17-jdk@sha256:1d0ac6d98a063ae0e3971141faa815077dbf7a76aff7759fd1123d7256307ca9
logins_image=ghcr.io/mcurcio/bifromq-k8s:3.0.0@sha256:ebaafede0dc5bcf29414d9d231c0880901870c91a59bc24408ddabe3e26ec36d
plugin_image=${PLUGIN_IMAGE:-bifromq-otel:livetest}

# The bifromq-k8s release the pinned image comes from, and its MqttLogin type.
logins_version=${logins_image#*:}
logins_version=${logins_version%@*}
logins_release=https://github.com/mcurcio/bifromq-k8s/releases/download/v$logins_version

net=bifromq-otel-livetest
k3s=otel-livetest-k3s
broker=otel-livetest-bifromq
tools=otel-livetest-mqtt
sub=otel-livetest-sub
stalled=otel-livetest-stalled
load=otel-livetest-load
tmp_volume=otel-livetest-tmp
namespace=livetest
group=mqtt.mcurcio.github.io
# bifromq-k8s's required broker options (its README): the protocols off until its setting provider
# switches them on, and no grant when a permission check fails.
extra_jvm_opts="-DMQTT3Enabled=false -DMQTT4Enabled=false -DMQTT5Enabled=false -Dsetting_provide_init_value=true -DByPassPermCheckError=false"
heap_opts="-Xms256m -Xmx512m -XX:MaxDirectMemorySize=256m"
page_port=9464
otel_prefix='io\.github\.mcurcio\.bifromq\.otel'
listener=io.github.mcurcio.bifromq.otel.ActivityListener

passed=0
failed=0
results=$work/results.txt

# ---------------------------------------------------------------- helpers

log() { printf '%s\n' "$*" | tee -a "$results"; }
evidence() { sed 's/^/      | /' | tee -a "$results"; }
pass() { passed=$((passed + 1)); log "  PASS $*"; }
fail() { failed=$((failed + 1)); log "  FAIL $*"; }
# check <description> <command...>: one PASS or FAIL line.
check() {
  local what=$1
  shift
  if "$@"; then pass "$what"; else fail "$what"; fi
}
has() { grep -q -E -- "$2" <<<"$1"; }
lacks() { ! grep -q -i -E -- "$2" <<<"$1"; }
count() { grep -c -E -- "$2" <<<"$1" || true; }
same() { [ "$1" = "$2" ]; }
all_set() { local v; for v in "$@"; do [ -n "$v" ] || return 1; done; }

kc() { docker exec -i "$k3s" kubectl "$@"; }
mq() { docker exec "$tools" "$@"; }

sha256_file() {
  if command -v sha256sum >/dev/null; then sha256sum "$1" | cut -d' ' -f1; else shasum -a 256 "$1" | cut -d' ' -f1; fi
}
sha256_text() {
  if command -v sha256sum >/dev/null; then printf %s "$1" | sha256sum | cut -d' ' -f1; else printf %s "$1" | shasum -a 256 | cut -d' ' -f1; fi
}

# Every login's password is pw-<client id>.
password() { printf 'pw-%s' "$1"; }

# create_login <client id> <action>[,<action>] <filter>: one MqttLogin object with one allow entry.
create_login() {
  local actions="\"${2//,/\",\"}\""
  {
    printf '{"apiVersion":"%s/v2","kind":"MqttLogin","metadata":{"name":"%s","namespace":"%s"},' "$group" "$1" "$namespace"
    printf '"spec":{"clientId":"%s","passwordHash":"sha256:%s","acl":[{"filter":"%s","actions":[%s],"effect":"allow"}]}}' \
      "$1" "$(sha256_text "$(password "$1")")" "$3" "$actions"
  } | kc create -f - >/dev/null
}

# wait_until <seconds> <command...>: retries once a second.
wait_until() {
  local limit=$1 i
  shift
  for ((i = 0; i < limit; i++)); do
    if "$@" >/dev/null 2>&1; then return 0; fi
    sleep 1
  done
  return 1
}

running() { [ "$(docker inspect -f '{{.State.Running}}' "$1" 2>/dev/null)" = true ]; }
stopped() { ! running "$1"; }
is_ready() { [ "$(curl -s -o /dev/null -w '%{http_code}' "http://127.0.0.1:$status_port/ready" || true)" = 200 ]; }
canary_ok() { mq mosquitto_pub -h "$broker" -V mqttv311 -i canary -u canary -P "$(password canary)" -t canary/up -m up; }

# wait_subscriptions <run>: waits until the broker grants the canary a subscription. A fresh broker makes
# its session store and its subscription store separately, each after its own random delay, so it can
# accept logins for many seconds while it still refuses every subscription. Over MQTT 5 that refusal is
# 128 and "not allowed" is 135: only 128, or no answer, is waited on. The filter is new each time: the
# broker can refuse one that another client is just leaving.
wait_subscriptions() {
  local run=$1 refused=0 i out code
  for ((i = 0; i < 90; i++)); do
    out=$(mq mosquitto_sub -d -E -W 5 -V 5 -h "$broker" -i canary -u canary -P "$(password canary)" \
      -t "canary/ready/$i" 2>&1) || true
    code=$(sed -n -E 's/.*Subscribed \(mid: 1\): ([0-9]+).*/\1/p' <<<"$out" | head -1)
    case "$code" in
      0)
        log "run $run: subscriptions granted after $refused refusals"
        return 0
        ;;
      128) refused=$((refused + 1)) ;;
      '') ;;
      *)
        log "run $run: the broker answered the canary's subscription with $code"
        return 1
        ;;
    esac
    sleep 1
  done
  log "run $run: the broker never granted the canary's subscription ($refused refusals)"
  return 1
}

# The broker's plugin manager lines (pf4j and BifroMQ's plugin.manager log to logs/plugin.log) and its
# standard output, where the root logger, and so bifromq-otel's own logger, writes.
plugin_log() { docker exec "$broker" sh -c 'cat logs/plugin.log logs/info.log 2>/dev/null' || true; }
broker_out() { docker logs "$broker" 2>&1 || true; }
# Every file under the plugins folder, as the broker sees it.
plugin_files() { docker exec "$broker" sh -c 'cd /home/bifromq/plugins && find . -type f | sort' || true; }

# The plugin's page, fetched from inside the network (busybox wget in the MQTT image).
page() { mq wget -q -T 5 -O - "http://$broker:$page_port/metrics" 2>&1 || true; }
# The published-messages counter of one user on the page; 0 while the series does not exist yet.
published_by() {
  page | awk -v u="user=\"$1\"" '/^bifromq_published_messages_total\{/ && index($0, u) { v = $2 } END { print (v == "" ? 0 : v + 0) }'
}
published_is() { [ "$(published_by "$1")" = "$2" ]; }

# page_gone <page output>: refused now, and served to the same client in run B.
page_gone() { [ "${page_seen_in_b:-0}" -gt 0 ] && has "$1" 'Connection refused'; }

# stall: ten requests to the page that never end, from their own container (its clients hold their
# connections open for a minute, far longer than the page's 10 s deadline).
stall() {
  docker run -d --name "$stalled" --network "$net" --entrypoint sh "$mqtt_image" -c "
    for i in 1 2 3 4 5 6 7 8 9 10; do
      { printf 'GET /metrics HTTP/1.1\r\nHost: x\r\nX: '; sleep 60; } | nc $broker $page_port &
    done
    wait" >/dev/null
}
# page_load <command...>: PageLoad.java against the broker, from its own container.
page_load() {
  docker run --rm --name "$load" --network "$net" -v "$here/PageLoad.java:/PageLoad.java:ro" \
    -v "$work/load-names:/load-names:ro" "$jdk_image" java /PageLoad.java "$broker" "$page_port" "$@" 2>&1 || true
}
page_answers() { has "$(page)" '^bifromq_published_messages_total\{'; }

# probes: the login outcomes every run must share. One line per probe, the CONNACK the client got.
probe() {
  local out code
  out=$(mq mosquitto_pub -d -h "$broker" -V "$2" -i "$3" -u "$3" -P "$4" -t canary/probe -m probe 2>&1) || true
  code=$(grep -o -E 'received CONNACK \([0-9]+\)' <<<"$out" | head -1 || true)
  printf '%s: %s\n' "$1" "${code:-no CONNACK}"
}
probes() {
  local version
  for version in mqttv311 5; do
    probe "right password, $version" "$version" canary "$(password canary)"
    probe "wrong password, $version" "$version" canary wrong
    probe "unknown login, $version" "$version" stranger "$(password stranger)"
  done
}

# delivers <tag>: a granted publish (writer on w/#) reaches a subscriber (reader on w/#). Published
# again once a second until it arrives: a subscription reaches the broker's routing just after its SUBACK.
delivers() {
  local msg="delivered-$1" i
  docker rm -f "$sub" >/dev/null 2>&1 || true
  docker run -d -t --name "$sub" --network "$net" "$mqtt_image" mosquitto_sub -d -v -V mqttv311 \
    -h "$broker" -i reader -u reader -P "$(password reader)" -t 'w/#' -C 1 -W 30 >/dev/null
  wait_until 15 bash -c "docker logs $sub 2>&1 | grep -q -E 'Subscribed \\(mid: 1\\): 0'" || true
  for ((i = 0; i < 10; i++)); do
    mq mosquitto_pub -q 1 -h "$broker" -V mqttv311 -i writer -u writer -P "$(password writer)" -t w/delivery -m "$msg" >/dev/null 2>&1 || true
    if wait_until 2 bash -c "docker logs $sub 2>&1 | grep -q 'w/delivery $msg'"; then break; fi
  done
  docker logs "$sub" 2>&1 | evidence
  has "$(docker logs "$sub" 2>&1)" "w/delivery $msg"
}

# measure: heap and metaspace used (MB) after a full collection, from a jcmd sidecar that shares the
# broker's process namespace and /tmp (where the JVM's attach socket lives) and runs as its user.
measure() {
  docker run --rm --pid "container:$broker" --user 1000:1000 -v "$tmp_volume:/tmp" "$jdk_image" \
    sh -c 'jcmd 1 GC.run >/dev/null && jcmd 1 GC.heap_info && jcmd 1 VM.classloader_stats | grep BifroMQPluginClassLoader' 2>&1
}
# used_mb <heap|metaspace|plugins> <measure's output>. "plugins" is the part of metaspace that the
# plugins' own class loaders hold: the whole-JVM number also moves with whatever else the broker loaded.
used_mb() {
  python3 -c '
import re, sys
want, text = sys.argv[1], sys.argv[2]
units = {"K": 1 / 1024, "M": 1, "G": 1024}
if want == "plugins":
    # Columns: loader, parent, CLD, classes, chunk size, block size (both in 8-byte words), type.
    rows = [line.split() for line in text.splitlines() if line.strip().endswith("BifroMQPluginClassLoader")]
    if rows:
        print("%.1f" % (sum(int(row[5]) for row in rows) * 8 / 1024 / 1024))
    sys.exit()
for line in text.splitlines():
    s = line.strip()
    is_meta = s.startswith("Metaspace")
    is_heap = not is_meta and not s.startswith("class space") and "heap" in s.lower()
    if (want == "metaspace" and is_meta) or (want == "heap" and is_heap):
        m = re.search(r"used (\d+)([KMG])", s)
        if m:
            print("%.1f" % (int(m.group(1)) * units[m.group(2)]))
            break
' "$1" "$2"
}
minus() { awk -v a="$1" -v b="$2" 'BEGIN { printf "%.1f", a - b }'; }

# start_broker <run> <plugins folder> [docker run options...]: a fresh broker, waited on through
# bifromq-k8s's /ready, then a first accepted login, then a first granted subscription.
start_broker() {
  local run=$1 plugins=$2
  shift 2
  docker rm -f "$broker" >/dev/null 2>&1 || true
  docker volume rm -f "$tmp_volume" >/dev/null 2>&1 || true
  docker volume create "$tmp_volume" >/dev/null
  docker run -d --name "$broker" --hostname bifromq --network "$net" \
    -p "127.0.0.1:$status_port:9180" \
    -v "$plugins:/home/bifromq/plugins:ro" \
    "$@" \
    -v "$here/standalone.yml:/home/bifromq/conf/standalone.yml:ro" \
    -v "$work/sa:/var/run/secrets/kubernetes.io/serviceaccount:ro" \
    -v "$tmp_volume:/tmp" \
    -e KUBERNETES_SERVICE_HOST=k3s -e KUBERNETES_SERVICE_PORT=6443 \
    -e EXTRA_JVM_OPTS="$extra_jvm_opts" -e JVM_HEAP_OPTS="$heap_opts" \
    "$broker_image" >/dev/null
  wait_until 180 is_ready || { log "run $run: bifromq-k8s never became ready"; return 1; }
  wait_until 120 canary_ok || { log "run $run: the broker never accepted the canary's login"; return 1; }
  wait_subscriptions "$run" || return 1
  log "run $run: broker ready"
}

save_logs() {
  local run=$1
  mkdir -p "$work/logs"
  docker logs -t "$broker" >"$work/logs/$run-broker-stdout.log" 2>&1 || true
  docker exec "$broker" sh -c 'cat logs/plugin.log logs/info.log logs/warn.log logs/error.log' \
    >"$work/logs/$run-broker-files.log" 2>/dev/null || true
  # The broker's stores: when each began to serve.
  docker exec "$broker" sh -c 'tail -n +1 logs/basekv/*.log' >"$work/logs/$run-broker-stores.log" 2>/dev/null || true
  page >"$work/logs/$run-page.txt"
  docker logs -t "$sub" >"$work/logs/$run-subscriber.log" 2>&1 || true
}

clean() {
  local c
  for c in $(docker ps -aq --filter "name=^otel-livetest-"); do docker rm -f "$c" >/dev/null 2>&1 || true; done
  docker volume rm -f "$tmp_volume" >/dev/null 2>&1 || true
  docker network rm "$net" >/dev/null 2>&1 || true
}

current_run=setup
finish() {
  local status=$?
  save_logs "$current_run"
  if [ "${KEEP:-}" != 1 ]; then
    clean
    # The service-account token: never left behind, so the work folder holds only results and logs.
    rm -rf "$work/sa"
  fi
  log ""
  log "passed=$passed failed=$failed (results: $results, logs: $work/logs)"
  if [ "$failed" -gt 0 ] || [ "$status" -ne 0 ]; then exit 1; fi
}

if [ "${1:-}" = clean ]; then
  clean
  exit 0
fi

# ---------------------------------------------------------------- setup

rm -rf "$work"
mkdir -p "$work/sa" "$work/logins" "$work/plugins-a" "$work/plugins-b/bifromq-otel" "$work/logs"
: >"$results"
clean
trap finish EXIT

log "== setup"
server=$(docker version --format '{{.Server.Version}}')
if [ "${server%%.*}" -lt 28 ]; then
  log "Docker Engine $server: image mounts (--mount type=image) need 28 or later"
  exit 1
fi
if [ -z "${PLUGIN_IMAGE:-}" ]; then
  log "building $plugin_image from $repo (runs the plugin's unit tests)"
  # BUILDX_CACHE_FROM (optional): a buildx --cache-from value, as in scripts/release-build.sh.
  cache=()
  if [ -n "${BUILDX_CACHE_FROM:-}" ]; then cache=(--cache-from "$BUILDX_CACHE_FROM"); fi
  docker buildx build -q ${cache[@]+"${cache[@]}"} --load -t "$plugin_image" "$repo" >/dev/null
fi
for image in "$broker_image" "$k3s_image" "$mqtt_image" "$jdk_image"; do docker pull -q "$image" >/dev/null; done
# Only a file is copied out of bifromq-k8s's image, the same on every platform, and a digest-pinned
# image never changes: a local copy of any platform will do (pulling over one can fail).
docker image inspect "$logins_image" >/dev/null 2>&1 || docker pull -q "$logins_image" >/dev/null
docker network create "$net" >/dev/null

# bifromq-k8s's MqttLogin type, from the release its image comes from, checked against its SHA256SUMS.
curl -fsSL -o "$work/logins/mqttlogin-crd.yaml" "$logins_release/mqttlogin-crd.yaml"
curl -fsSL -o "$work/logins/SHA256SUMS" "$logins_release/SHA256SUMS"
want_sum=$(awk '$2 == "mqttlogin-crd.yaml" { print $1 }' "$work/logins/SHA256SUMS")
if [ -z "$want_sum" ] || [ "$(sha256_file "$work/logins/mqttlogin-crd.yaml")" != "$want_sum" ]; then
  log "bifromq-k8s $logins_version: mqttlogin-crd.yaml does not match its release's SHA256SUMS"
  exit 1
fi
log "bifromq-k8s $logins_version: MqttLogin type matches its release's SHA256SUMS"

# The pod-like plugins folders. bifromq-k8s's image is one jar at its root, so the jar is copied in;
# bifromq-otel's image is a plugin directory, mounted over the empty bifromq-otel/ folder in runs B and C.
c=$(docker create "$logins_image" /none 2>/dev/null)
docker cp "$c:/bifromq-k8s.jar" "$work/plugins-a/bifromq-k8s.jar" >/dev/null
docker rm "$c" >/dev/null
cp "$work/plugins-a/bifromq-k8s.jar" "$work/plugins-b/bifromq-k8s.jar"
otel_mount=(--mount "type=image,source=$plugin_image,target=/home/bifromq/plugins/bifromq-otel")

docker run -d --name "$k3s" --hostname k3s --network "$net" --privileged \
  -v "$work/logins:/livetest-logins:ro" \
  --tmpfs /run --tmpfs /var/run "$k3s_image" server --tls-san k3s \
  --disable traefik,servicelb,metrics-server,local-storage,coredns >/dev/null
wait_until 120 kc get --raw /readyz || { log "the API server never became ready"; exit 1; }
kc apply -f /livetest-logins/mqttlogin-crd.yaml >/dev/null
kc wait --for=condition=Established "crd/mqttlogins.$group" --timeout=60s >/dev/null
kc create namespace "$namespace" >/dev/null
# The broker's identity: a service account that may only read MqttLogin objects (bifromq-k8s's README).
kc -n "$namespace" create serviceaccount bifromq >/dev/null
kc -n "$namespace" create role mqttlogin-reader --verb=get,list,watch --resource="mqttlogins.$group" >/dev/null
kc -n "$namespace" create rolebinding bifromq-mqttlogin-reader --role=mqttlogin-reader \
  --serviceaccount="$namespace:bifromq" >/dev/null
# What Kubernetes mounts in a pod: the token, the API server's CA and the pod's namespace.
kc -n "$namespace" create token bifromq --duration=2h >"$work/sa/token"
docker exec "$k3s" cat /var/lib/rancher/k3s/server/tls/server-ca.crt >"$work/sa/ca.crt"
printf %s "$namespace" >"$work/sa/namespace"

create_login canary publish,subscribe 'canary/#'
create_login writer publish,subscribe 'w/#'
create_login reader subscribe 'w/#'
log "logins: $(kc -n "$namespace" get mqttlogins -o name | tr '\n' ' ')"
# One login more than a metric's series limit (2000), with the longest names an MqttLogin may have, for
# a big page. Made in one call, as one list.
python3 - "$work/load-names" "$group" "$namespace" >"$work/logins/load.json" <<'PY'
import hashlib, json, sys

path, group, namespace = sys.argv[1:]
names = ["load-%04d-%s" % (i, "x" * 118) for i in range(2001)]
with open(path, "w") as out:
    out.write("\n".join(names) + "\n")
items = [{
    "apiVersion": group + "/v2", "kind": "MqttLogin",
    "metadata": {"name": name, "namespace": namespace},
    "spec": {"clientId": name, "passwordHash": "sha256:" + hashlib.sha256(("pw-" + name).encode()).hexdigest(),
             "acl": [{"filter": "load/#", "actions": ["publish"], "effect": "allow"}]},
} for name in names]
json.dump({"apiVersion": "v1", "kind": "List", "items": items}, sys.stdout)
PY
kc create -f /livetest-logins/load.json >/dev/null
log "and $(wc -l <"$work/load-names" | tr -d ' ') logins with long names, for the page's load"
docker run -d --name "$tools" --network "$net" --entrypoint sleep "$mqtt_image" infinity >/dev/null

# ---------------------------------------------------------------- A. baseline: bifromq-k8s only

log ""
log "== A. baseline: bifromq-k8s only"
current_run=A
start_broker A "$work/plugins-a"
files=$(plugin_files)
loaded=$(plugin_log | grep -E 'Loaded plugin:|Event collector loaded' || true)
printf 'plugins folder:\n%s\n%s\n' "$files" "$loaded" | evidence
check "A: the plugins folder holds only bifromq-k8s.jar" same "$files" "./bifromq-k8s.jar"
check "A: one plugin loaded, bifromq-k8s" \
  same "$(grep -o -E 'Loaded plugin: [^@ ]+' <<<"$loaded" | sort)" "Loaded plugin: bifromq-k8s"
outcomes_a=$(probes)
evidence <<<"$outcomes_a"
check "A: the right password is admitted (MQTT 3.1.1 and 5)" \
  test "$(count "$outcomes_a" '^right password.*CONNACK \(0\)$')" = 2
check "A: a wrong password and an unknown login are refused (MQTT 3.1.1 and 5)" \
  test "$(grep -E '^(wrong password|unknown login)' <<<"$outcomes_a" | grep -c -E 'CONNACK \([1-9][0-9]*\)$' || true)" = 4
check "A: a granted publish reaches the subscriber" delivers A
heap_a=$(measure)
evidence <<<"$heap_a"
heap_used_a=$(used_mb heap "$heap_a")
meta_used_a=$(used_mb metaspace "$heap_a")
plugins_used_a=$(used_mb plugins "$heap_a")
check "A: heap and metaspace measured" all_set "$heap_used_a" "$meta_used_a" "$plugins_used_a"
save_logs A

# ---------------------------------------------------------------- B. healthy: both plugins

log ""
log "== B. healthy: bifromq-k8s and bifromq-otel"
current_run=B
start_broker B "$work/plugins-b" "${otel_mount[@]}"
files=$(plugin_files)
loaded=$(plugin_log | grep -E 'Loaded plugin:|Event collector loaded|demo' || true)
printf 'plugins folder:\n%s\n%s\n' "$files" "$loaded" | evidence
check "B: the plugins folder holds bifromq-k8s.jar and bifromq-otel's plugin directory, nothing else" \
  same "$files" "$(printf './bifromq-k8s.jar\n./bifromq-otel/lib/bifromq-otel.jar\n./bifromq-otel/plugin.properties')"
check "B: the plugins loaded are exactly bifromq-k8s and bifromq-otel" \
  same "$(grep -o -E 'Loaded plugin: [^@ ]+' <<<"$loaded" | sort)" "$(printf 'Loaded plugin: bifromq-k8s\nLoaded plugin: bifromq-otel')"
check "B: one event collector loaded, bifromq-otel's ActivityListener" \
  same "$(grep -o -E 'Event collector loaded: [^ ]+' <<<"$loaded")" "Event collector loaded: $listener"
check "B: nothing names the image's demo plugin" lacks "$loaded$(broker_out)" demo
outcomes_b=$(probes)
evidence <<<"$outcomes_b"
check "B: logins are admitted and refused exactly as in A" same "$outcomes_b" "$outcomes_a"
check "B: a granted publish reaches the subscriber" delivers B
before=$(published_by writer)
printf 'm1\nm2\nm3\n' | docker exec -i "$tools" mosquitto_pub -l -q 1 -h "$broker" -V mqttv311 \
  -i writer -u writer -P "$(password writer)" -t w/count
want=$(awk -v a="$before" 'BEGIN { print a + 3 }')
wait_until 15 published_is writer "$want" || true
sleep 2
after=$(published_by writer)
{ page | grep -E '^(# (HELP|TYPE) )?bifromq_published_messages_total' || true; } | evidence
# Run C's refusal means something only if this same client can read a healthy plugin's page.
page_seen_in_b=$(page | grep -c '^bifromq_published_messages_total{' || true)
log "  observed: writer's counter $before before the 3 publishes, $after after"
check "B: publishing 3 messages as writer raises its counter on the page by exactly 3" same "$after" "$want"
stall
# Not answering is the proof that the stalled requests do hold the page, and so that its return means something.
check "B: ten stalled requests keep the page from answering" wait_until 5 bash -c "! docker exec $tools wget -q -T 2 -O /dev/null http://$broker:$page_port/metrics"
check "B: the broker still admits a login meanwhile" canary_ok
# At most 4 tries of 6 s: well within the minute those clients last.
check "B: the page answers again while those clients still hold on (its request deadline)" wait_until 4 page_answers
check "B: those clients had not given up" running "$stalled"
docker rm -f "$stalled" >/dev/null
heap_b=$(measure)
evidence <<<"$heap_b"
heap_used_b=$(used_mb heap "$heap_b")
meta_used_b=$(used_mb metaspace "$heap_b")
plugins_used_b=$(used_mb plugins "$heap_b")
check "B: heap and metaspace measured" all_set "$heap_used_b" "$meta_used_b" "$plugins_used_b"
# Clients that mean harm, on the biggest page: last, because the measurements above are for a few series.
filled=$(page_load publish /load-names)
series=$(page | grep -c '^bifromq_published_messages_total{' || true)
evidence <<<"$filled; series on the page: $series; its size: $(page | wc -c | tr -d ' ') bytes"
check "B: the page holds its limit of series" same "$series" 2000
hung_up=$(page_load hang-up 600)
evidence <<<"$hung_up"
check "B: 600 clients that ask for the page and hang up were served, and the broker still runs" \
  bash -c "[ '$hung_up' = 'hung-up=600 of 600' ] && [ \"\$(docker inspect -f '{{.State.Running}}' $broker)\" = true ]"
read_load=$(page_load read 16 20 canary)
evidence <<<"$read_load"
check "B: no login is refused while 16 clients read the page in a loop" has "$read_load" ' accepted=[1-9][0-9]* refused=0$'
evidence <<<"$(measure)"
save_logs B

# ---------------------------------------------------------------- C. failed start

log ""
log "== C. bifromq-otel fails at start (OTEL_EXPORTER_PROMETHEUS_PORT=not-a-port)"
current_run=C
start_broker C "$work/plugins-b" "${otel_mount[@]}" -e OTEL_EXPORTER_PROMETHEUS_PORT=not-a-port
loaded=$(plugin_log | grep -E 'Loaded plugin:|Event collector loaded' || true)
evidence <<<"$loaded"
check "C: both plugins loaded" \
  same "$(grep -o -E 'Loaded plugin: [^@ ]+' <<<"$loaded" | sort)" "$(printf 'Loaded plugin: bifromq-k8s\nLoaded plugin: bifromq-otel')"
outcomes_c=$(probes)
evidence <<<"$outcomes_c"
check "C: logins are admitted and refused exactly as in A" same "$outcomes_c" "$outcomes_a"
check "C: a granted publish reaches the subscriber" delivers C
# Every ERROR line, in the broker's output and its log files, that names bifromq-otel or its classes.
errors=$({ broker_out; plugin_log; docker exec "$broker" sh -c 'cat logs/error.log 2>/dev/null' || true; } |
  grep -E 'ERROR' | grep -E "bifromq-otel|$otel_prefix" || true)
evidence <<<"$errors"
check "C: exactly one ERROR line from bifromq-otel" test "$(count "$errors" .)" = 1
check "C: it says the plugin records nothing and the broker is not affected" \
  has "$errors" 'bifromq-otel could not start and records nothing; the broker, its logins and message delivery are not affected'
check "C: it names the port setting" has "$errors" 'otel\.exporter\.prometheus\.port'
out=$(page)
evidence <<<"$out"
# Run C differs from B only in the port setting, so after B served the page to this same client a
# refusal here can only mean that the failed start left no page.
check "C: nothing serves the page that run B served to this client on :$page_port (connection refused)" \
  page_gone "$out"
check "C: the broker is still running, never restarted" \
  same "$(docker inspect -f '{{.State.Running}} {{.RestartCount}}' "$broker")" "true 0"

# ---------------------------------------------------------------- measurements

log ""
log "== memory with bifromq-otel loaded (after a full GC; -Xmx512m)"
log "MEASURE heap_used_mb A=$heap_used_a B=$heap_used_b B-A=$(minus "${heap_used_b:-0}" "${heap_used_a:-0}")"
log "MEASURE metaspace_used_mb A=$meta_used_a B=$meta_used_b B-A=$(minus "${meta_used_b:-0}" "${meta_used_a:-0}")"
log "MEASURE plugin_classes_metaspace_mb A=$plugins_used_a B=$plugins_used_b B-A=$(minus "${plugins_used_b:-0}" "${plugins_used_a:-0}")"
