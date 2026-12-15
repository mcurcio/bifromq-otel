# Live test

`run.sh` runs the plugin in the official broker on local Docker and checks what the unit tests cannot:
that the broker loads it from its image, that a real MQTT publish raises the counter on the page, and
that a plugin which fails at start changes nothing for the broker's clients. CI runs it on every pull
request; it takes a few minutes.

```bash
livetest/run.sh                                         # builds the plugin from this checkout
PLUGIN_IMAGE=ghcr.io/<owner>/bifromq-otel:<version> \
  livetest/run.sh                                       # tests a published image instead
KEEP=1 livetest/run.sh                                  # leave the containers up to poke at
livetest/run.sh clean                                   # remove them
```

Needs Docker Engine 28 or later (image mounts), `python3`, `curl` and `awk` on the host. Results go to
`livetest/.work/results.txt` (each check as PASS or FAIL, with its evidence) and logs to
`livetest/.work/logs/` (the broker's output, log files and store logs, the page, the subscriber, per run);
`LIVETEST_DIR` moves both. The service-account token the broker uses is deleted when the run ends
(unless `KEEP=1`). The exit status is 0 only when every check passes.

## What runs

| Container | Image (pinned in `run.sh`) | Stands in for |
|---|---|---|
| `otel-livetest-bifromq` | `apache/bifromq:4.0.1-incubating`, unmodified | one broker |
| `otel-livetest-k3s` | `rancher/k3s` | the Kubernetes API the logins come from |
| `otel-livetest-mqtt`, `otel-livetest-sub`, `otel-livetest-stalled` | `eclipse-mosquitto` | MQTT clients, the reader of the page, and clients that stall on it |
| `otel-livetest-load` | `eclipse-temurin` (JDK) | `PageLoad.java`: clients that load the page, and the logins meanwhile |
| a short-lived one | `eclipse-temurin` (JDK) | `jcmd`, to measure the broker's memory |

Logins need an auth provider. The test uses
[bifromq-k8s](https://github.com/mcurcio/bifromq-k8s), which reads them from Kubernetes objects, so
"admitted and refused" means real passwords; bifromq-otel itself does not need it. The plugins folder is
a folder of the test's own that holds bifromq-k8s's jar and an empty `bifromq-otel/`, with the plugin's
image mounted over the latter. It hides the demo plugin the broker's image ships.

## What each run checks

The broker starts three times, with the same logins and the same checks on them. A run begins once the
broker accepts a login and grants a subscription: a fresh broker can accept logins for many seconds
before it can route a subscription. The test waits only on the answer that means "not ready" (MQTT 5 code
128); any other refusal fails the run.

- **A, without bifromq-otel**: the baseline. A right password is admitted; a wrong one and an unknown
  login are refused (MQTT 3.1.1 and 5); a publish reaches a subscriber.
- **B, with it, no settings**: the broker loads exactly the two plugins and one event collector; logins
  and delivery as in A; three publishes raise that login's counter by exactly 3 on the page, read from
  another container. Ten clients that each send half a request to the page and stop hold it for about
  10 s, then it answers again; logins work meanwhile. Last, 2001 logins with long names fill the series
  limit. Then 600 clients ask for the page and reset the connection, and 16 read it in a loop for 20 s:
  the broker must survive the first (its heap is 512 MB) and refuse no login during the second.
- **C, with a port that is not a number**: the plugin fails at start. It logs one ERROR line that names
  the setting; the broker keeps running; logins and delivery as in A; nothing serves the page. That
  last check passes only if the same client could read the page in run B.

## Reading the memory numbers

The `MEASURE` lines give memory used in runs A and B after a full garbage collection (in B, after the
page has been read and before it is loaded), and the difference, which is the plugin's cost with a handful of series. They are
recorded, not judged.

| Line | What it is | How steady |
|---|---|---|
| `plugin_classes_metaspace_mb` | metaspace held by the class loaders of both plugins | moves between runs: it counts bifromq-k8s's classes too, and how many of those are loaded varies. For bifromq-otel's own, read the smaller of the two `BifroMQPluginClassLoader` lines in run B's evidence (its sixth number, in 8-byte words) |
| `metaspace_used_mb` | the whole JVM's metaspace, the JDK classes the page uses included | also moves with whatever else the broker loaded |
| `heap_used_mb` | the whole JVM's heap | moves by a few MB, about as much as the difference itself |

## Not covered

- OTLP export to a real collector (the unit tests cover its start and its stop).
- More than one broker, and an image volume in a real pod.
- The cost of an event on the broker's thread.
