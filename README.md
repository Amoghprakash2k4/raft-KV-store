# Raft KV Store

**A fault-tolerant, linearizable key-value store built on the Raft consensus algorithm, written from scratch
in Java 21: no consensus library, no framework.**

🌐 **Website: [amoghprakash2k4.github.io/raft-KV-store](https://amoghprakash2k4.github.io/raft-KV-store/)**:
the project overview, the [illustrated request flow](https://amoghprakash2k4.github.io/raft-KV-store/flow.html)
and all the documents.

▶️ **[Try it in your browser](https://amoghprakash2k4.github.io/raft-KV-store/playground/)**: save data, crash the
leader, cut the network, and watch the cluster recover. Or
**[plant a bug and see if the checkers catch it](https://amoghprakash2k4.github.io/raft-KV-store/playground/lab/#sim)**.
Nothing to install: it runs this repository's own Java code, compiled to JavaScript, on a simulated network and disk.

![Java 21](https://img.shields.io/badge/Java-21-orange)
![Gradle](https://img.shields.io/badge/build-Gradle-02303A)
![Tests](https://img.shields.io/badge/tests-427%20passing-brightgreen)
![Gate](https://img.shields.io/badge/simulation%20gate-40%2C000%20runs%2C%200%20violations-blue)

Three or five nodes keep identical copies of the data. When the leader crashes, the others elect a new one
in about 200 ms and no acknowledged write is lost. Correctness is checked, not assumed: a deterministic
simulator runs tens of thousands of seeded disaster scenarios against the real protocol code and checks every
Raft safety property after every event, plus linearizability of everything clients observed.

## Start here

New to the project? Read these in order. Each PDF has rendered diagrams; the Markdown sources are in
[`docs/`](docs/).

| | What it is | Read it when |
|---|---|---|
| 🧭 **[Request flow (web page)](https://amoghprakash2k4.github.io/raft-KV-store/flow.html)** | One illustrated page that follows a write and a read through the whole system: HTTP, mailbox, event loop, WAL and fsync, gRPC, commit and reply. Then leader election, PreVote, snapshots, crash recovery, and the simulator with its checkers | First: the 10-minute overview of how everything connects |
| 📘 **[PREREQUISITES.pdf](PREREQUISITES.pdf)** | The background from scratch: processes and threads, fsync, bytes and encoding, CRC32C, hashing, TCP/HTTP/gRPC, failures and time, quorums, consensus, state machines, linearizability, exactly-once, seeds and deterministic simulation, testing ideas, a glossary | Before EXPLANATION, if any of those words are new |
| 📗 **[EXPLANATION.pdf](EXPLANATION.pdf)** | The main learning notes: one chapter per milestone (election, replication, durability, clients and reads, hardening, benchmarks) with concepts, diagrams, code walkthroughs, real simulator traces and study questions with answers | To understand each part in depth |
| 📐 **[DESIGN.pdf](DESIGN.pdf)** | Every design decision, the options considered and why the others were rejected | To know *why* it is built this way |
| 📊 **[BENCHMARKS.pdf](BENCHMARKS.pdf)** | Throughput, latency and failover measurements, with method and limits | For the numbers behind the claims |
| ⚠️ **[DEVIATIONS.pdf](DEVIATIONS.pdf)** | Every shortcut and every feature skipped on purpose | To know what this project does *not* do |
| ✅ **[MILESTONES.pdf](MILESTONES.pdf)** | Exit criteria, gate results and bug catch rates per milestone | To see how each phase was verified |
| 🎤 **[INTERVIEW_PREP.pdf](INTERVIEW_PREP.pdf)** | Likely interview questions with answers, bug stories, a demo script | Before presenting the project |
| 📄 **[Raft paper](references/raft-paper-ongaro-ousterhout-2014.pdf)** | Ongaro and Ousterhout, 2014: the algorithm this project implements | Figure 2 is the whole protocol on one page |

**Main source files**, if you want to read the code:

| File | What it does |
|---|---|
| [`RaftNodeCore.java`](raft-core/src/main/java/com/projects/raftkv/core/RaftNodeCore.java) | The whole Raft protocol as a pure function `step(event) → Ready`: election, replication, commit, snapshots, ReadIndex, PreVote, CheckQuorum |
| [`NodeDriver.java`](raft-node/src/main/java/com/projects/raftkv/node/NodeDriver.java) | Executes each `Ready` in a fixed order: persist, one fsync, send, apply, answer; group commit |
| [`FileWalStorage.java`](raft-storage/src/main/java/com/projects/raftkv/storage/wal/FileWalStorage.java) | The write-ahead log: CRC32C records, segments, checkpoints, crash recovery |
| [`KvStateMachine.java`](raft-statemachine/src/main/java/com/projects/raftkv/statemachine/KvStateMachine.java) | The key-value store itself, with client sessions for exactly-once writes |
| [`RaftServer.java`](raft-server/src/main/java/com/projects/raftkv/server/RaftServer.java) | The real node: mailbox, single event-loop thread, HTTP API, gRPC, metrics |
| [`Simulation.java`](raft-sim/src/main/java/com/projects/raftkv/sim/Simulation.java) | The deterministic simulator: virtual time, fault injection, invariant checkers after every event |

---

## Highlights

| | |
|---|---|
| **Consensus** | Leader election, log replication with fast backup, Figure 8 commit rule, PreVote, CheckQuorum, leader stickiness |
| **Durability** | Write-ahead log with CRC32C records, torn-write detection, crash recovery, snapshots, chunked InstallSnapshot |
| **Clients** | Exactly-once writes (client sessions + deduplication), linearizable reads via ReadIndex, leader redirects and retries |
| **Runtime** | Single-threaded event loop per node, gRPC between nodes, HTTP/JSON API, CLI, Prometheus metrics, Docker Compose |
| **Performance** | Group commit: **14× write throughput** (148 → 2,075 writes/s) and p99 latency **541 → 50 ms**, every write fsynced on a majority |
| **Verification** | Deterministic simulation with fault injection, 8 invariant checkers, a linearizability checker, 11 planted bugs that must be caught, `kill -9` tests on real processes |
| **Tooling** | A localhost dashboard to run simulations, blind bug-detection tests and live benchmarks |

## Architecture

```mermaid
flowchart TB
    CL["raft-client<br/>ClientSession: clientId, seq,<br/>retries, leader redirect"]
    subgraph NODE["one node (single-threaded event loop)"]
        DRV["raft-node: NodeDriver<br/>persist + fsync → send → apply → notify"]
        CORE["raft-core: RaftNodeCore (pure)<br/>election, replication, snapshots, ReadIndex"]
        SM["raft-statemachine: KvStateMachine<br/>PUT / GET / DELETE / CAS + client sessions"]
        ST["raft-storage: FileWalStorage<br/>CRC32C WAL, torn-tail cut, atomic snapshots"]
    end
    NET["raft-transport<br/>gRPC streams, one per peer"]
    SIM["raft-sim: deterministic simulator<br/>virtual time, faults, invariant checkers,<br/>linearizability checker"]
    CL -- "requests / answers" --> DRV
    DRV -- "events" --> CORE
    CORE -- "Ready: effects" --> DRV
    DRV --> ST
    DRV --> SM
    DRV <--> NET
    SIM -. "drives N nodes on a simulated disk and network" .-> NODE
```

The protocol core is a **pure function**: `step(event) → Ready` (what to persist, send and apply). It never
touches threads, clocks, sockets or files. A driver executes each `Ready` in a fixed order (persist and fsync,
then send, then apply, then answer). Because of that split, the exact same core runs inside the real server
and inside the deterministic simulator, so every failure the simulator finds is reproducible from one seed.

## Results

Measured on one MacBook (Apple silicon), every write durably flushed on a majority before it is acknowledged.
Full method, charts and limits: [BENCHMARKS.md](docs/BENCHMARKS.md).

| Measurement | Result |
|---|---|
| Write throughput, 3 nodes, 64 clients | **2,075 writes/s** with group commit (148 without) |
| Write latency p99, same | **50 ms** (541 ms without group commit) |
| Linearizable read, idle | **0.4 ms** p50 (ReadIndex: no log entry, no disk write) |
| Leader failover, 100 × `kill -9`, 3 nodes | election **p50 199 ms, p99 386 ms** |
| Leader failover, 100 × `kill -9`, 5 nodes | election **p50 186 ms, p99 247 ms** |
| Simulation gate | 5,000 seeds × 8 configurations = **40,000 runs, 0 safety violations** |
| Planted bugs | **11 of 11 caught**, 0 false alarms |

## Try it in your browser

**[Open the playground](https://amoghprakash2k4.github.io/raft-KV-store/playground/)**. There is nothing to install.

| Tab | What you can do |
|---|---|
| [Cluster playground](https://amoghprakash2k4.github.io/raft-KV-store/playground/) | Save and read data on 3 or 5 servers, crash them, cut the network, and watch every message in slow motion. Six guided steps |
| [Simulator](https://amoghprakash2k4.github.io/raft-KV-store/playground/lab/#sim) | Run seeded chaos scenarios. Pick a deliberate bug such as `SKIP_DEDUP` and see which checker catches it |
| [Blind bug test](https://amoghprakash2k4.github.io/raft-KV-store/playground/lab/#blind) | Hide 11 kinds of bug among clean runs, then compare the answer key with what the checkers flagged |
| [Throughput](https://amoghprakash2k4.github.io/raft-KV-store/playground/lab/#load), [Failover](https://amoghprakash2k4.github.io/raft-KV-store/playground/lab/#failover), [Compare](https://amoghprakash2k4.github.io/raft-KV-store/playground/lab/#compare), [Benchmarks](https://amoghprakash2k4.github.io/raft-KV-store/playground/lab/#bench) | Explore recorded measurements of real clusters |

**How it works.** The page is static, with no server behind it. [TeaVM](https://teavm.org) compiles this repository's
Java to JavaScript: the Raft core, write-ahead log, crash recovery, state machine, client and safety checkers. That is
possible because the core is a pure function and the simulator runs on one thread with virtual time.

**What is simulated.** The network, the disk and the clock. A browser cannot start servers, `fsync` a disk or
`kill -9` a process, so the throughput and failover tabs show recorded runs. To measure them live, use the
[dashboard](#dashboard) below.

**How it is checked.** Tests run the published JavaScript in Node.js and compare it with the JVM on the same seeds,
for every fault mix and every planted bug. The results must match.

After changing the Java, `./gradlew :raft-playground:site` rebuilds the pages in `docs/playground/`.

## Quick start

**Requirements:** JDK 21 (the Gradle toolchain finds or downloads it). Docker is optional.

```bash
./gradlew build                          # compile everything and run the 427 tests (~1.5 min)
```

### Run a 3-node cluster

```bash
docker compose up -d --build             # clients on :8081, :8082, :8083

curl -X PUT localhost:8081/kv/x -d '{"value":"1"}'   # a follower answers 421 {"leaderId":N}
curl -X PUT localhost:808N/kv/x -d '{"value":"1"}'   # the leader answers {"previous":null}
curl localhost:8081/kv/x                             # linearizable read
curl -X POST localhost:808N/kv/x/cas -d '{"expected":"1","value":"2"}'
curl localhost:8081/status                           # role, term, commitIndex
curl localhost:8081/metrics                          # Prometheus metrics

docker compose kill node2                # SIGKILL a node...
docker compose start node2               # ...and it recovers from its write-ahead log
docker compose down -v                   # stop and delete the data volumes
```

The CLI follows leader redirects and retries with the same sequence number (exactly-once):

```bash
./gradlew :raft-server:installDist
cli() { raft-server/build/install/raft-server/bin/raft-cli \
          --cluster 1=http://localhost:8081,2=http://localhost:8082,3=http://localhost:8083 "$@"; }   # zsh and bash
cli put demo hello
cli get demo
cli cas demo hello world
cli status
```

Without Docker, start `raft-server/build/install/raft-server/bin/raft-server` three times with
`RAFT_NODE_ID`, `RAFT_PEERS`, `RAFT_PEER_PORT`, `RAFT_CLIENT_PORT` and `RAFT_DATA_DIR` set (see `ServerConfig`).

### Dashboard

```bash
./gradlew :raft-dashboard:run            # opens http://localhost:8090
```

| Tab | What it does |
|---|---|
| **Simulator** | Run thousands of seeded chaos scenarios; plant a bug and click a failing seed to see which checker caught it |
| **Blind bug test** | Hide chosen bugs among clean seeds; the answer key (caught, missed, false alarms) is revealed at the end |
| **Throughput & latency** | Benchmark a real 3- or 5-node cluster live |
| **Leader failover** | `kill -9` the leader repeatedly and measure the time to recover |
| **Compare runs** | Put saved runs side by side |
| **Benchmarks** | The measured results, explained |

## Demo walkthrough

A 10-minute demo, in order. Run every command from the project folder.

### 1. Build and test (do this before the demo)

```bash
./gradlew build                          # compiles all modules and runs the 427 tests (~1.5 min)
./gradlew :raft-server:installDist       # builds the raft-server and raft-cli launchers used below
```

### 2. The dashboard: simulation, bugs, benchmarks (no Docker needed)

```bash
./gradlew :raft-dashboard:run            # web page on http://localhost:8090; Ctrl+C stops it
```

The dashboard starts its own local clusters on free ports for the Throughput and Failover tabs.

| Step | Tab and settings | What it shows |
|---|---|---|
| 1 | **Simulator**: 500 seeds, bug = none, Run | 500 chaos scenarios (crashes, partitions, lost messages), every one passes all safety checks |
| 2 | **Simulator**: 100 seeds, bug = `SKIP_DEDUP`, Run, then click a red seed | A planted bug is caught in every run; the drawer names the checker (Linearizability) and the seed |
| 3 | **Blind bug test**: 300 seeds, Random, Run | Bugs hidden among clean seeds; the answer key shows caught, missed and 0 false alarms |
| 4 | **Throughput & latency**: 64 clients, group commit on, 8 s | A real 3-node cluster: about 2,000 fsynced writes/s, p99 about 50 ms |
| 5 | **Leader failover**: 5 kills | `kill -9` on the leader; a new leader is elected in about 200 ms |
| 6 | **Benchmarks** | The full measured results, explained |

### 3. A real cluster in Docker (optional)

Start Docker Desktop first.

```bash
docker compose down -v                   # clean start: removes old containers and data
docker compose up -d --build             # 3 nodes; client APIs on :8081, :8082, :8083
curl localhost:8081/status               # role, term, leader and commitIndex of node 1 (try :8082, :8083)
```

Talk to it with `curl` (replace `808L` with the leader's port and `808F` with a follower's):

```bash
curl -X PUT localhost:808F/kv/x -d '{"value":"1"}'                  # follower refuses: 421 {"leaderId":N}
curl -X PUT localhost:808L/kv/x -d '{"value":"1"}'                  # leader accepts: {"previous":null}
curl localhost:808L/kv/x                                            # linearizable read (ReadIndex)
curl -X POST localhost:808L/kv/x/cas -d '{"expected":"1","value":"2"}'   # compare-and-swap
curl localhost:8081/metrics | head -40                              # Prometheus metrics
```

Or with the CLI, which finds the leader and retries by itself (exactly-once):

```bash
cli() { raft-server/build/install/raft-server/bin/raft-cli \
          --cluster 1=http://localhost:8081,2=http://localhost:8082,3=http://localhost:8083 "$@"; }   # zsh and bash
cli put demo hello                       # write
cli get demo                             # read
cli cas demo hello world                 # compare-and-swap
cli status                               # every node's role and term
```

Crash the leader and watch the cluster recover:

```bash
docker compose kill node1                # SIGKILL a node (use the leader's number)
cli status                               # a new leader, in a higher term
cli get demo                             # the acknowledged write is still there
docker compose start node1               # restarts; recovers from its WAL and snapshot, catches up
docker compose down                      # stop the cluster (add -v to delete the data)
```

### 4. Tests from the command line

```bash
./gradlew :raft-sim:test --tests '*ChaosTest*' -Psim.seeds=5000   # the full gate: 40,000 runs (~8 min)
./gradlew :raft-sim:test -Psim.seed=1234                          # replay one scenario exactly
./gradlew :raft-server:integrationTest                            # 3 real JVMs, kill -9 loop, history checked
./gradlew :raft-bench:run --args="matrix --repeat 3"              # the full benchmark matrix (~37 min)
```

## How correctness is verified

1. **Unit tests** on the pure core: one event in, check the effects out.
2. **Deterministic simulation.** All nodes run in one thread on virtual time, a simulated network (loss,
   duplication, long delays, one-way partitions) and a simulated disk (crashes in the middle of an fsync, torn
   writes). After every event, checkers verify Election Safety, vote durability, Log Matching, Leader
   Append-Only, Leader Completeness, State Machine Safety and durability of acknowledged writes. At the end of
   each run a Wing & Gong search verifies the client history is linearizable, and liveness checks verify the
   cluster recovers.
3. **Mutation testing.** Eleven deliberate one-line bugs (the Figure 8 commit rule, a lying fsync, skipped
   deduplication, reads without a leadership check, and more) are switched on in test runs. Each must be caught.
4. **Real processes.** Three JVMs on real files, nodes killed with `kill -9` in a loop while clients write;
   the history is then checked for linearizability.

```bash
./gradlew :raft-sim:test --tests '*ChaosTest*' -Psim.seeds=5000   # the full gate (~8 min)
./gradlew :raft-sim:test -Psim.seed=1234                          # replay one seed exactly
./gradlew :raft-server:integrationTest                            # kill -9 test on real processes
```

## Project layout

| Module | Responsibility |
|---|---|
| `raft-core` | The pure Raft protocol: roles, log, election, replication, snapshots, ReadIndex, PreVote, CheckQuorum |
| `raft-storage` | Write-ahead log (typed records, CRC32C, torn-tail recovery), snapshot files, real and simulated disks |
| `raft-statemachine` | The key-value state machine with client sessions and a canonical binary codec |
| `raft-node` | `NodeDriver`: executes the core's effects in order; group commit |
| `raft-proto`, `raft-transport` | Protobuf schema and gRPC transport between nodes |
| `raft-client` | `ClientSession` (retries, sequence numbers, redirects), HTTP client, CLI |
| `raft-server` | The runnable node: event loop, HTTP API, metrics, Dockerfile |
| `raft-sim` | Deterministic simulator, fault injection, invariant and linearizability checkers |
| `raft-bench` | Benchmarks on real processes: load, failover, the full matrix |
| `raft-dashboard` | The localhost dashboard |
| `raft-playground` | The browser playground: the simulated cluster compiled to JavaScript with TeaVM (`./gradlew :raft-playground:site` rebuilds `docs/playground/raft.js`) |

## Documentation

The Markdown sources live in [`docs/`](docs/); each one also has a PDF with rendered diagrams in the
repository root.

| Document | Contents | PDF |
|---|---|---|
| [Request flow](https://amoghprakash2k4.github.io/raft-KV-store/flow.html) | One illustrated web page: a write and a read through every component, election, snapshots, recovery, the simulator ([source](docs/flow.html)) | – |
| [PREREQUISITES.md](docs/PREREQUISITES.md) | Background from scratch, needed to read EXPLANATION: storage, encoding, networks, consensus theory, linearizability, simulation | [PDF](PREREQUISITES.pdf) |
| [EXPLANATION.md](docs/EXPLANATION.md) | Learning notes for every milestone: concepts, diagrams, study questions | [PDF](EXPLANATION.pdf) |
| [INTERVIEW_PREP.md](docs/INTERVIEW_PREP.md) | Likely interview questions with answers, bug stories, a demo script | [PDF](INTERVIEW_PREP.pdf) |
| [BENCHMARKS.md](docs/BENCHMARKS.md) | Throughput, latency and failover numbers, with method and limits | [PDF](BENCHMARKS.pdf) |
| [DESIGN.md](docs/DESIGN.md) | Every design decision and the alternatives rejected | [PDF](DESIGN.pdf) |
| [MILESTONES.md](MILESTONES.md) | Exit criteria, gate results and mutation catch rates per milestone | [PDF](MILESTONES.pdf) |
| [DEVIATIONS.md](docs/DEVIATIONS.md) | Every shortcut and every feature skipped on purpose | [PDF](DEVIATIONS.pdf) |
| [PROJECT_BRIEF.md](docs/PROJECT_BRIEF.md) | The original brief | [PDF](PROJECT_BRIEF.pdf) |

## Milestones

| | Milestone | Delivered |
|---|---|---|
| M1 | Leader election | Terms, randomized timeouts, durable votes, the simulator and first checkers |
| M2 | Log replication | AppendEntries, commit rules (Figure 8), fast backup, the KV state machine |
| M3 | Durability | Write-ahead log, crash recovery, snapshots, InstallSnapshot |
| M4 | Clients and reads | Sessions and exactly-once writes, ReadIndex, the linearizability checker |
| M5 | Hardening | PreVote, CheckQuorum, gRPC, the real server, HTTP API, CLI, metrics, `kill -9` tests, Docker |
| M6 | Benchmarks | Group commit, the benchmark suite, the dashboard |

## Known limitations

Fixed cluster membership (no add/remove of nodes at runtime), an unbounded client-session table, reads served
only by the leader, and benchmarks run on a single machine. Each is documented with its cost and how it would
be added in [DEVIATIONS.md](docs/DEVIATIONS.md).

## References

- Diego Ongaro and John Ousterhout, *In Search of an Understandable Consensus Algorithm (Extended Version)*, 2014.
  A copy is included in [`references/`](references/) under
  [CC BY 3.0](https://creativecommons.org/licenses/by/3.0/), unmodified; credits and source in
  [`references/README.md`](references/README.md).
- Diego Ongaro, *Consensus: Bridging Theory and Practice*, PhD thesis, Stanford University, 2014
