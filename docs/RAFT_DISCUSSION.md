# Raft discussion: WAL, checksums, snapshots, seeds and determinism

Questions and answers from the session of 2026-12-06. Short versions, with `file:line` references so
each answer can be checked against the code.

---

## 1. Where is the WAL checksum checked?

**Only at startup (recovery), never while running.** While running, the WAL is write-only: the core keeps
its own in-memory log (D1) and never reads storage. Nobody reads the WAL bytes until `FileWalStorage.open`
rebuilds state after a restart or crash.

```
Running:   event → encode → [len | crc | type+payload] → append → fsync      (write only, no check)
Restart:   FileWalStorage.open → recover() → WalCodec.scan() → CRC check per record → replay
```

`open` is called by `RaftServer.java:99` (real server) and `Simulation.java:299` (simulated restarts).

**Written:** `WalCodec.java:75-80`. CRC32C over `type + payload`, stored in the 8-byte header.

```
| length u32 | crc32c u32 | type u8 | payload ... |
              \__ crc covers type + payload __/
```

**Checked:** `WalCodec.scan` (`WalCodec.java:87-106`) recomputes the CRC for each record and stops at the
first bad one. It returns the good records, `validBytes` and `clean = false`. It doesn't throw, because
whether bad bytes are an error depends on where they are.

**Decided:** `FileWalStorage.recover()` (`FileWalStorage.java:78-107`):

| Bad record is in | Meaning | Action |
|---|---|---|
| The end of the **last** segment | Torn write: crash before the fsync finished, never acked | Cut it (`disk.truncate` + fsync), carry on |
| Any **earlier** segment | It was synced once (segments roll only after a sync), so it is corruption | `StorageException`: fail-stop |
| Good CRC, but it doesn't decode | Bytes are exactly as written, so the bug isn't a torn write | Corruption (`WalCodec.java:132`) |

**Snapshot file:** its own CRC32C over the whole file, written at `SnapshotStore.java:63-65` and checked
at `SnapshotStore.java:72-74`. It's valid or rejected; there is no tail cut, since temp file + rename
means a half-written snapshot never has the real name.

The `SKIP_TORN_TAIL_CUT` mutation (`FileWalStorage.java:92`) proves the cut is needed: without it, new
records are appended after the garbage and lost at the next recovery.

---

## 2. After the cut, does the leader resend from the follower's new last index?

Yes, through **one rejected AppendEntries**. The leader isn't told about the crash.

1. Recovery: the follower's log ends at the last good record.
2. The leader may still have `nextIndex = 9`, but `matchIndex` stayed at 5, because the follower never
   acked the torn entries (E1: persist + fsync **before** send).
3. The leader probes with `prevLogIndex = 8`. The follower is too short, so it rejects with
   `conflictTerm = 0, conflictIndex = lastIndex + 1` (`Message.java:61-64`).
4. `backedUpNextIndex` (`RaftNodeCore.java:681-687`) sets `nextIndex = conflictIndex`, clamped to
   `[matchIndex + 1, nextIndex - 1]`, and the leader resends (`RaftNodeCore.java:663`).

```mermaid
sequenceDiagram
    participant L as Leader (next[F]=9, match[F]=5)
    participant F as Follower (restarted, log ends at 5)
    L->>F: AppendEntries(prevLogIndex=8, ...)
    F-->>L: reject, conflictTerm=0, conflictIndex=6
    Note over L: nextIndex = 6 (clamped to [match+1, next-1])
    L->>F: AppendEntries(prevLogIndex=5, entries 6..8)
    F-->>L: success, matchIndex=8
```

- It's the same path as a follower that is simply behind; no special crash handling.
- A torn `SaveHardState` (term/vote) is also safe: a vote is sent only after its fsync.
- If the **leader** was the node that crashed, its torn entries were never sent or counted
  (`RaftNodeCore.java:692`: the leader counts itself only for durable entries).

---

## 3. Is the WAL append-only? Then how does truncation work?

**Yes.** A log truncation is a **record appended to the WAL**, not bytes erased from it.
`FileWalStorage.truncateFrom` (`FileWalStorage.java:158-160`) updates the in-memory image and appends
`WalRecord.Truncate(from)`. Every write ends in `disk.append` (`FileWalStorage.java:213`).

The Raft **log** can shrink; the **WAL** is the history of changes to it and only grows.

```
WAL file (only grows):
┌──────────────────┬──────────────────┬──────────────────┬──────────────────┐
│ Entries [1,2,3]  │ Entries [4,5]    │ Truncate(from 4) │ Entries [4',5']  │
│ term 1           │ term 2 (stale)   │                  │ term 3           │
└──────────────────┴──────────────────┴──────────────────┴──────────────────┘

Replay (FileWalStorage.java:131-138):
Entries[1,2,3]   → 1 2 3
Entries[4,5]     → 1 2 3 4 5
Truncate(4)      → 1 2 3
Entries[4',5']   → 1 2 3 4' 5'
```

Why: crash safety (only the unsynced tail can be damaged, which CRC + cut handles), one sequential write
per batch, and the record order *is* the meaning.

Bytes are physically removed in only two places, and neither breaks the rule for synced records:

| Where | What | Why it's fine |
|---|---|---|
| Torn-tail cut (`FileWalStorage.java:93`) | Bad bytes at the end of the last segment | Never finished syncing, so never really part of the WAL |
| Checkpoint (`FileWalStorage.java:233-237`) | New segment (RESET, hard state, snapshot mark, live entries), then old segments deleted whole | Files replaced via temp + fsync + rename; this stops dead records piling up |

---

## 4. Are Raft logs persisted on disk?

**Yes, and the WAL is how.** There's no separate log file. Figure 2 requires `currentTerm`, `votedFor`
and `log[]` on stable storage before answering any RPC:

| Figure 2 state | Here |
|---|---|
| `currentTerm`, `votedFor` | `SaveHardState` records in the WAL |
| `log[]` | `Entries` / `Truncate` records, plus the snapshot file for the compacted prefix |

Without it: a follower acks entry 7, the leader commits and replies OK, the follower restarts empty, a
majority no longer has entry 7, and a new leader without it erases an acknowledged write.

```
                 ┌─────────────────────────────┐
  running  ───►  │ In-memory log (RaftLog)     │  every read: termAt, entriesFrom, ...
                 └─────────────────────────────┘
                          │ every change is also a PersistOp
                          ▼
                 ┌─────────────────────────────┐
                 │ WAL on disk + snapshot file │  write-only while running, read at restart
                 └─────────────────────────────┘
```

On disk per node: `wal-<seq>.log` segments (entries after the snapshot index) and `snapshot.snap` (the
state machine up to that index). The M3 `DurabilityChecker` compares what each node recovers with what it
acked before the crash; the lying-disk mutation shows it catches a missing fsync.

---

## 5. Are snapshots numbered (snapshot1, 2, 3...)?

**No. There is one file, `snapshot.snap`** (`SnapshotStore.java:22`), replaced each time. WAL segments are
numbered because several are alive at once and must be replayed in order; snapshots aren't.

A snapshot's identity is **inside** the file:

```
┌─────────┬─────────┬───────────┬──────────┬─────────┬───────────────┬──────────┐
│ "RSNP"  │ version │ index u64 │ term u64 │ length  │ data (KV map  │ crc32c   │
│ magic   │   1     │  e.g. 900 │  e.g. 4  │  u32    │ + sessions)   │ of all   │
└─────────┴─────────┴───────────┴──────────┴─────────┴───────────────┴──────────┘
```

`index 900, term 4` means "state after entries 1..900; entry 900 had term 4", so the log continues at 901.
One file is enough because a newer snapshot includes everything an older one has.

---

## 6. Is the old snapshot deleted before the rename?

**No. The rename replaces it.** Save order (`SnapshotStore.java:40-50`):

```
1. write   snapshot.snap.tmp
2. fsync   snapshot.snap.tmp      bytes durable before any name points at them
3. rename  .tmp → snapshot.snap   atomic: old replaced in one step, the name is never missing
4. fsync   directory              makes the rename itself durable
```

"Delete, then rename" would be a bug. A crash between them leaves only a `.tmp`, which `load()` deletes
as an unfinished save (`SnapshotStore.java:54`), so the node has no snapshot. The WAL already dropped the
entries the old snapshot covered, so that data is gone.

| Crash after step | On restart |
|---|---|
| 1 or 2 | `.tmp` deleted; old snapshot still there |
| 3 (no dir fsync yet) | Either name may survive; both files are complete |
| 4 | New snapshot |

Rule on top: the snapshot must be durable (after step 4) **before** `CompactLog` drops WAL entries.
The `SKIP_SNAPSHOT_DATA_FSYNC` mutation removes step 2, and the M3 tests catch it.

---

## 7. What do "5,000 runs" mean?

**5,000 seeds, each a complete independent simulation of the whole cluster**, not 5,000 requests or
events. One seed means 3 or 5 nodes, clients, faulty network and crashes over 13 s of virtual time:

```
0 s ────────── chaos (chaosMs = 10,000) ──────────► 10 s ── quiet (quietMs = 3,000) ──► 13 s
     faults + clients the whole time                         faults stop; cluster must settle
then: every invariant checker must report 0 violations
```

**Measured 2026-12-06** (`ChaosTest.invariantsHoldUnderChaos -Psim.seeds=100`, 0 violations, ~4 s):

| | 3 nodes, 100 seeds | ≈ per seed | 5 nodes, 100 seeds | ≈ per seed |
|---|---|---|---|---|
| Client operations | 52,308 | ~523 | 72,593 | ~726 |
| Client attempts (incl. retries) | 106,261 | ~1,063 | 117,890 | ~1,179 |
| Leaders elected | 653 | ~6.5 | 615 | ~6.2 |
| Crashes (during fsync) | 871 (394) | ~8.7 (3.9) | 936 (449) | ~9.4 (4.5) |
| Torn WAL tails cut | 149 | ~1.5 | 181 | ~1.8 |
| Partitions | 924 | ~9.2 | 921 | ~9.2 |
| Snapshots taken | 1,752 | ~17.5 | 3,922 | ~39 |

The M6 gate was 5,000 seeds × 8 configurations ({3, 5} nodes × {chaos, crash loop} × {with, without
group commit}), which is 40,000 histories. More seeds means more rare **interleavings**, which is where
bugs like seed 4811 hide.

---

## 8. What is a seed?

**The starting number for a random number generator.** The same seed gives the same sequence of
"random" numbers, so results are unpredictable but repeatable.

Every random choice in a simulation comes from one seed (`Simulation.java:154-160`):

```java
SplittableRandom root = new SplittableRandom(seed);
netRng    = root.split();   // message delays, drops, duplicates
faultRng  = root.split();   // crashes, partitions, pauses
nodeRng   = root.split();   // election timeouts
clientRng = root.split();   // keys, reads/writes, think time
diskRng   = root.split();   // what a crash tears on each disk
linkRng   = root.split();   // lossy client links
```

With virtual time (no real clock, threads or network), the seed is the only source of randomness, so the
same seed and config give the same run (`Simulation.java:40`). `Seeds.java:13` just counts 1..N.

- **Many scenarios for free:** each seed is a different pattern of crashes, partitions and delays.
- **Exact reproduction:** `./gradlew :raft-sim:test -Psim.seed=4811` replayed the M4 ReadIndex bug
  exactly, so it could be traced, fixed and confirmed.

This is called **deterministic simulation testing** (FoundationDB, TigerBeetle).

---

## 9. Is the real server (gRPC, real disks, processes) deterministic?

**No. The core is; the system isn't.** `RaftCore.java:4-5`: no threads, no I/O, no clock, so
`(config, recovered state, RNG seed, event sequence) → same outputs`. But in production the **event
sequence** comes from the physical world:

| Source | Simulator | Real server |
|---|---|---|
| Election-timeout RNG | Split from the seed | `new SplittableRandom()`, unseeded (`RaftServer.java:110`) |
| Ticks | Virtual clock | Wall-clock `scheduleAtFixedRate` (`RaftServer.java:129`), GC and OS jitter |
| Messages | Seeded delay, drop or duplicate | gRPC/TCP: real latency, kernel buffers |
| Threads | One thread, one event at a time | Ticker, gRPC and HTTP threads race into the mailbox |
| Disk | `SimDisk`, seeded tearing | Real fsync (~3 ms on macOS), varies |
| Crashes | Seed picks the exact event | kill -9 lands wherever the wall clock happens to be |

| | Simulator | kill -9 integration test |
|---|---|---|
| Replay a failure | Yes, by seed | No: a rerun is a different history |
| Debug with | Replay + more trace | Logs, metrics, the recorded client history |
| Covers | Protocol logic under rare interleavings | The glue: gRPC mapping, threads + mailbox, real fsync, restart, HTTP |

**The trap:** "0 violations over 5,000 seeds" proves the protocol logic. It says nothing about
`GrpcTransport`, `ProtoMapping` or the `RaftServer` loop, which the simulator doesn't run. The kill -9
test covers that code with the same `LinearizabilityChecker`, but as a sample, not a replayable search.

**The design response:** keep the nondeterministic shell thin.

```
          deterministic, simulator-tested                     nondeterministic, kill -9 tested
┌──────────────────────────────────────────────┐   ┌──────────────────────────────────────────┐
│ RaftNodeCore · NodeDriver · FileWalStorage   │◄──│ RaftServer loop · ticker thread · gRPC    │
│ KvStateMachine · ClientSession               │   │ RealDisk · ClientApi (HTTP) · Main        │
└──────────────────────────────────────────────┘   └──────────────────────────────────────────┘
```

FoundationDB goes further and runs its real network and disk code inside the simulator.

**Interview one-liner:** "The Raft core is a pure function of its inputs, so it's deterministic. The real
deployment isn't, because thread scheduling, network timing, wall-clock ticks and unseeded election
timeouts change the input order. The simulator gives replayable coverage of the protocol; real-process
kill -9 tests cover the glue but can't be replayed."
