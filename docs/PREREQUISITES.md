# Prerequisites: everything you need before reading EXPLANATION

This is the background for [EXPLANATION.md](EXPLANATION.md). It starts from how a computer stores and sends
bytes and climbs to consensus, linearizability and deterministic simulation. Every idea is explained in
plain words with a small example, and ends with where it shows up in this project.

You don't need to read it front to back. The table below says which parts each EXPLANATION chapter
leans on. Each part ends with self-check questions with answers.

| EXPLANATION chapter | Read these parts first |
|---|---|
| M1 Leader election | 1 (processes, threads), 7 (time, failures), 8 (quorums), 9 (consensus), 11 (Raft words), 14 (simulation, seeds) |
| M2 Log replication | 3 (bytes, encoding), 5 (hashing), 9 (state machines), 11, 15 (testing ideas) |
| M3 Durability | 2 (disks, fsync), 4 (CRC), 12 (WAL, snapshots, recovery) |
| M4 Clients and reads | 10 (linearizability, exactly-once), 11.6 (ReadIndex), 15.5 (linearizability checking) |
| M5 Hardening | 6 (networks, HTTP, gRPC), 11.7 (PreVote, CheckQuorum), 13 (Java concurrency), 17 (Docker, metrics) |
| M6 Benchmarks | 16 (performance), 2.4 (group commit) |
| Interview prep | everything, especially 8, 9, 10, 12 |

## Contents

- Part I: The machine
  - 1. Programs, processes, threads, memory
  - 2. Disks, files and fsync
  - 3. Bytes, numbers, text and encoding
  - 4. Checksums and CRC32C
  - 5. Hash functions
  - 6. Networks: TCP, HTTP, RPC, protobuf, gRPC
- Part II: Distributed systems theory
  - 7. Failures and time
  - 8. Majorities and quorums
  - 9. Consensus and replicated state machines
  - 10. Consistency: linearizability and exactly-once
- Part III: Raft and storage
  - 11. Raft vocabulary
  - 12. Logs, WALs, snapshots and recovery
- Part IV: How the code is built
  - 13. Java features and concurrency used here
  - 14. Randomness, seeds and deterministic simulation
  - 15. Testing ideas: invariants, properties, mutations, checkers
  - 16. Performance: latency, throughput, percentiles
  - 17. Running it: Gradle, Docker, signals, metrics
  - 18. Design patterns in this codebase
- 19. Glossary A–Z
- 20. Where to read more

---

# Part I: The machine

## 1. Programs, processes, threads, memory

### 1.1 Process

A **program** is a file of instructions. A **process** is a running copy of it, with its own memory. The
operating system (OS) keeps processes apart: one process cannot read another's memory.

Each Raft node in this project is **one process** (one JVM, started by `java ...` or by Docker). Three
nodes = three processes, on one laptop or three machines; the code doesn't care.

### 1.2 Memory (RAM) vs disk

| | RAM (memory) | Disk (SSD) |
|---|---|---|
| Speed | ~100 nanoseconds | ~0.1–3 milliseconds for a durable write |
| Survives a crash or power loss? | **No** | **Yes**, but only what was really written (see fsync, 2.3) |
| In Java | objects, fields, `ArrayList` | files |

This one table is the reason M3 exists. Everything a node keeps only in memory (its role, the leader it
follows, the commit index, waiting clients) is gone after a crash. Anything that must survive (its term,
its vote, its log) must be on disk **before** the node tells anyone about it.

### 1.3 Crash, kill -9, restart

- **Crash:** the process stops at an arbitrary instruction. Memory is lost.
- **kill -9 (SIGKILL):** the OS ends the process at once; no cleanup code runs. This is how the project
  tests crashes with real processes (`raft-server` integration test, `raft-bench failover`).
- **Power loss:** worse than kill -9: even data the OS was still holding in its page cache (2.2) is lost.
- **Restart:** a new process starts with empty memory and reads its files back. This is **recovery**.

### 1.4 Threads

A **thread** is a sequence of instructions running inside a process. One process can have many threads
sharing the same memory. Sharing is fast but dangerous: if two threads change the same object at the same
time, the result can be garbage (a **race condition**). The usual fixes are locks, or what this project
does: **only one thread ever touches the Raft state** (the event loop, 18.2). Other threads (HTTP, gRPC,
the ticker) only put messages in a queue for it.

### 1.5 Event loop

A loop on one thread: take the next event from a queue, handle it completely, repeat. No locks are needed
because nothing runs in parallel with the handler. Browsers, Node.js, Redis and our `RaftServer.runLoop`
all work this way.

```mermaid
flowchart LR
  H[HTTP threads] --> Q[(mailbox queue)]
  G[gRPC threads] --> Q
  T[ticker thread] --> Q
  Q --> L[event loop thread: one event at a time]
```

### Self-check

1. What does a node lose when it crashes, and what does it keep?
2. Why does the project use one event-loop thread instead of locks?

<details><summary>Answer</summary>

1. It loses everything in memory: role, leader, commit index, waiting client requests, buffers. It keeps
   only what was fsynced to disk: term, vote, log entries, snapshot.
2. With one thread owning all Raft state, no two pieces of code can change it at the same time, so there
   are no races and no locks to get wrong. Other threads communicate with it only through the mailbox.

</details>

---

## 2. Disks, files and fsync

### 2.1 Files and directories

A **file** is a named sequence of bytes. A **directory** is itself a small file that maps names to files.
So creating, renaming or deleting a file changes the **directory**, not the file. That matters in 2.5.

### 2.2 The page cache: why `write()` is not enough

When a program writes to a file, the OS usually copies the bytes into memory (the **page cache**) and
returns at once. The real disk write happens later. That makes writes fast, but:

```
program: write("vote = n2")  → returns OK
OS:      bytes sit in the page cache (RAM)
         ... power fails here ...
disk:    never got them. After restart the vote is gone.
```

### 2.3 fsync

`fsync(file)` means: "don't return until every byte of this file is on durable storage." In Java it is
`FileChannel.force(true)`. It is slow (about 3 ms on the Mac's SSD, measured in M6) because it waits for
the device. A **durable** write is one that has been fsynced.

Rule used everywhere in this project (decision E1): **persist, fsync, and only then send.** A node never
says "I voted for you" or "I have entry 43" before that fact is fsynced.

On macOS, a plain `fsync` may leave data in the drive's own cache; `F_FULLFSYNC` really flushes it. Java's
`force(true)` uses `F_FULLFSYNC` on macOS (measured in M6, DEVIATIONS S1).

### 2.4 Group commit

fsync costs about the same for 100 bytes as for 10 KB. So instead of one fsync per request, collect all
requests that arrived meanwhile and fsync once for the whole batch. That is **group commit**
(`NodeDriver.handleBatch`). It raised throughput many times over in M6 without changing safety, because
nothing from the batch is sent before that one fsync.

### 2.5 Atomic rename, and fsyncing a directory

To replace a file safely (all old or all new, never half):

1. write the new content to `snapshot.snap.tmp`;
2. fsync the temp file (its bytes are durable);
3. `rename(tmp → snapshot.snap)`: the OS guarantees a rename is **atomic** (readers see the old name or
   the new one, never a mix);
4. fsync the **directory**, because the rename changed the directory, and that change must be durable too.

A crash before step 3 leaves the old file plus a `.tmp` leftover, which recovery deletes.

### 2.6 Torn writes

If power fails in the middle of a write, the file can end with half a record: a **torn write** (or torn
tail). The program must detect it on restart (with a length and a checksum, 4) and cut it off. Since it
was never fsynced, nobody was ever told about it, so cutting it loses nothing promised.

### 2.7 Append-only files

Writing only at the end of a file (never in the middle) is fast on every device and makes crashes simple:
the only damage possible is at the end. The WAL (12.1) is append-only.

### Self-check

1. A program writes a record and the OS returns OK. Is the record safe from power loss?
2. Why fsync the directory after a rename?

<details><summary>Answer</summary>

1. No. It may still be in the page cache. Only after fsync returns is it durable.
2. The rename changed the directory's contents (the name now points at the new file). Without fsyncing the
   directory, a crash could bring back the old name.

</details>

---

## 3. Bytes, numbers, text and encoding

### 3.1 Bits and bytes

A **bit** is 0 or 1. A **byte** is 8 bits (0–255, written in **hex** as `00`–`FF`). Disks and networks
only move bytes, so every object must be turned into bytes to be stored or sent.

| Java type | Bytes | Range |
|---|---|---|
| `byte` | 1 | −128..127 |
| `int` | 4 | about ±2.1 billion |
| `long` | 8 | about ±9.2 × 10¹⁸ |

### 3.2 Endianness

A 4-byte number can be stored most-significant byte first (**big-endian**, also called network order) or
last (little-endian). Java's `DataOutputStream` and `ByteBuffer` use big-endian:

```
int 258 = 0x00000102  →  big-endian bytes: 00 00 01 02
```

### 3.3 Text: UTF-8

Text is turned into bytes by a **character encoding**. UTF-8 uses 1 byte for ASCII (`x` = `78`, `1` = `31`)
and 2–4 bytes for other characters (`é` = `C3 A9`). Not every byte sequence is valid UTF-8; `KvCodec`
rejects invalid ones.

### 3.4 Serialization (encoding)

**Serialization** = object → bytes; **deserialization** = bytes → object. Two questions every format must
answer: where does a field end, and what type comes next? Common tricks:

- **fixed size** for numbers (a `long` is always 8 bytes);
- **length prefix** for variable data (write the length, then the bytes);
- a **tag** byte saying which variant follows (1 = Put, 2 = Get, ...);
- a **version** byte first, so the format can change later.

Example, `KvCodec.encode(KvRequest(clientId 7, seq 3, PUT x=1))`, 28 bytes:

```
01                        version 1
00 00 00 00 00 00 00 07   clientId = 7   (long, big-endian)
00 00 00 00 00 00 00 03   seq = 3        (long)
01                        tag 1 = PUT
00 00 00 01  78           key: length 1, "x"
00 00 00 01  31           value: length 1, "1"
```

### 3.5 Canonical encoding

An encoding is **canonical** if every value has exactly **one** byte form, and the decoder rejects every
other form. Why it matters: Raft compares replicas, and the simulator compares state hashes. If the same
state could be written two ways, equal replicas could look different. `KvCodec` is canonical (no trailing
bytes, flags only 0 or 1, sorted snapshot keys), and a jqwik property test checks it (15.3).

### 3.6 Hand-written codec vs protobuf

This project uses two formats on purpose:

- **hand-written** (`KvCodec`, `WalCodec`): for what is stored and replicated (commands, WAL records,
  snapshots), because exact canonical bytes matter;
- **protobuf** (6.5): only for node-to-node messages over gRPC, where convenience matters more.

### Self-check

1. Why does a string need a length prefix but a `long` does not?
2. What does "canonical" buy us?

<details><summary>Answer</summary>

1. A `long` is always 8 bytes, so the reader knows where it ends. A string can be any length, so the reader
   must be told how many bytes to take.
2. Equal values always produce equal bytes, so byte or hash comparison of replicas and snapshots is valid,
   and the decoder cannot be fooled by an odd but "equivalent" encoding.

</details>

---

## 4. Checksums and CRC32C

### 4.1 What a checksum is

A **checksum** is a small number computed from data and stored with it. On reading, compute it again: if
it differs, the data changed (a torn write, a flipped bit, a bad sector). It catches **accidents**, not
attackers: anyone can recompute it.

### 4.2 How a CRC works, in one small example

A **CRC** (cyclic redundancy check) treats the bits as a long binary number and divides it by a fixed
"generator" using XOR instead of subtraction. The **remainder** is the checksum.

Tiny 3-bit CRC, generator `1011`, message `1101`:

```
append 3 zeros:  1101 000
1101 XOR 1011 = 0110   → bring down 0 → 1100
1100 XOR 1011 = 0111   → bring down 0 → 1110
1110 XOR 1011 = 0101   → bring down 0 → 1010
1010 XOR 1011 = 0001   → remainder 001

stored: 1101 001  (message + CRC)
check:  dividing 1101001 by 1011 leaves 000 → OK
flip one bit → 1111001 → remainder 110 ≠ 000 → corruption detected
```

**CRC32C** does the same with a 32-bit remainder and a generator chosen by Castagnoli (the "C"). It
detects every error burst up to 32 bits long, and misses random damage only about 1 time in 4 billion.
Modern CPUs compute it in hardware. Java: `java.util.zip.CRC32C`.

### 4.3 How the WAL uses it

Every WAL record is a **frame**:

```
+-------------+-------------+---------+-----------+
| length  u32 | crc32c  u32 | type u8 | payload   |
+-------------+-------------+---------+-----------+
               \____ CRC covers type + payload ___/
```

On recovery, `WalCodec.scan` reads frames until one is incomplete (not enough bytes for its length) or its
CRC is wrong. Where that happens decides what it means (12.5): in the last segment it is a torn tail; in
an older segment it is corruption.

### Self-check

1. Can a CRC protect against someone who changes the file on purpose?
2. Why put the length first?

<details><summary>Answer</summary>

1. No. They can recompute the CRC. Protection against attackers needs a cryptographic MAC or signature.
2. So the reader knows how many bytes belong to this record, can tell when the file ends mid-record (torn
   tail), and knows exactly which bytes to run the CRC over.

</details>

---

## 5. Hash functions

### 5.1 What a hash is

A **hash function** maps data of any size to a fixed-size number (here a 64-bit `long`). Good ones spread
inputs evenly, so different inputs almost never get the same hash (a **collision**). Uses here:

- `HashMap` buckets (Java's `hashCode`);
- comparing big things cheaply: two replicas with equal **state hashes** almost certainly have equal states;
- the simulator's **prefix hashes** of logs.

### 5.2 Prefix (chained) hashes

To check Log Matching (two logs agree on everything up to an index where they agree), the simulator keeps,
for each log, a hash of the prefix ending at every index:

```
h[0] = 0
h[i] = chain(h[i-1], entry i)        // depends on ALL entries 1..i
```

If `h[i]` is equal on two nodes, entries 1..i are equal (barring a 1-in-2⁶⁴ collision). One comparison
instead of i. `NodeLogTracker.chain` mixes with the SplitMix64 finalizer (multiply, shift, XOR steps
that scramble every input bit into every output bit).

### 5.3 Hash vs CRC vs cryptographic hash

| | Purpose | Example |
|---|---|---|
| CRC | detect accidental damage, fast | CRC32C in the WAL |
| Non-crypto hash | fast equality and spreading | SplitMix64 in the trackers, `hashCode` |
| Cryptographic hash | resist attackers | SHA-256 (not used here) |

### Self-check

Why can't the simulator just compare the logs entry by entry after every event?

<details><summary>Answer</summary>

It could, but it would be slow: logs of thousands of entries on 5 nodes, after every one of millions of
events. Prefix hashes turn "do these logs agree up to i?" into one number comparison, and they are updated
only from the first changed index.

</details>

---

## 6. Networks: TCP, HTTP, RPC, protobuf, gRPC

### 6.1 IP, ports, TCP

- **IP address:** which machine. **Port:** which program on it (in compose: the client HTTP API is
  published on 8081–8083, and node-to-node gRPC uses port 7000 on Docker's internal network).
- **TCP:** a reliable, ordered byte stream between two programs. It retransmits lost packets and keeps
  order **within one connection**.
- But TCP can't promise delivery if the connection breaks or the other side dies. After a reconnect,
  messages can be lost or seem duplicated at the application level. That's why Raft assumes the network
  can **lose, delay, duplicate and reorder** messages, and the simulator injects all four.

### 6.2 Latency vs bandwidth

- **Latency:** how long one message takes (here < 1 ms on localhost; fsync dominates).
- **Bandwidth/throughput:** how much data per second.

### 6.3 Nagle's algorithm and delayed ACK (the 40 ms bug)

TCP's **Nagle** algorithm holds small writes back until earlier data is acknowledged. The receiver's
**delayed ACK** waits up to ~40 ms before acknowledging. Together, a small response can stall 40 ms.
M6 found exactly this in Docker (Linux): 20 ops/s instead of 543 for one client. The fix is
**TCP_NODELAY** (turn Nagle off), set in `ClientApi`.

### 6.4 HTTP

A text protocol on top of TCP: the client sends a **request** (method, path, headers, body), the server
sends a **response** (status code, headers, body). **Keep-alive** reuses one TCP connection for many
requests. Status codes this project uses:

| Code | Meaning | Here |
|---|---|---|
| 200 | OK | write committed / read served |
| 409 | Conflict | stale request (seq older than the session's) |
| 421 | Misdirected | not the leader; body has `leaderId` |
| 503 | Unavailable | overloaded, or "retry" (outcome lost) |
| 504 | Gateway timeout | no outcome within 3 s |

**JSON** is a text format for data (`{"leaderId": 2}`). The `/kv/` API speaks JSON; `/v1/*` speaks the
binary `KvCodec` format.

### 6.5 RPC, protobuf, gRPC

- **RPC (remote procedure call):** calling a function on another machine as if it were local. Raft's
  messages are named after RPCs: RequestVote, AppendEntries, InstallSnapshot.
- **Protocol Buffers (protobuf):** Google's serialization format. You describe messages in a `.proto`
  file (`raft-proto/.../raft.proto`); a compiler generates Java classes with `toByteArray()` and
  `parseFrom()`. Compact and evolvable (new fields don't break old readers).
- **gRPC:** an RPC framework over HTTP/2 using protobuf. It supports **streams**: one long-lived call
  carrying many messages. This project uses one client-streaming call per peer (`GrpcTransport`).
  `ProtoMapping` converts between our Java records and the generated protobuf classes.
- **Flow control / backpressure:** a fast sender must not overwhelm a slow receiver. gRPC's `isReady()`
  tells the sender to wait; our per-peer queue is bounded and **drops** when full, which Raft tolerates
  because a dropped message looks like a lost one.

### Self-check

1. TCP is reliable. Why does Raft still assume lost and duplicated messages?
2. Why protobuf between nodes but a hand-written codec for log entries?

<details><summary>Answer</summary>

1. TCP is reliable only within one connection. Connections break, nodes crash and restart, senders retry
   and queues drop, so at the level of Raft messages, loss, duplication and reordering all happen.
2. Log entries, WAL records and snapshots must have one exact byte form (canonical) because they are
   stored and compared. Network messages only need to be decoded correctly; protobuf is convenient for
   that and generates the gRPC stubs.

</details>

---

# Part II: Distributed systems theory

## 7. Failures and time

### 7.1 What "distributed" means

Several computers cooperate over a network, and **any of them can fail independently**. Leslie Lamport:
"a distributed system is one in which the failure of a computer you didn't even know existed can render
your own computer unusable."

### 7.2 Failure models

| Model | What can happen | Raft handles it? |
|---|---|---|
| **Crash-stop** | a node stops forever | yes |
| **Crash-recovery** | a node stops, later restarts with its disk | **yes (our model)** |
| **Fail-stop** | a node that detects a problem stops on purpose rather than continue wrongly | we do this on fsync failure or WAL corruption |
| **Omission** | messages are lost | yes |
| **Byzantine** | a node lies or is malicious | **no** (needs PBFT-style protocols, 3f+1 nodes) |

### 7.3 Asynchronous networks: you can't tell slow from dead

There is no upper bound on how long a message may take. If n1 hasn't answered for 300 ms, it may be dead,
or slow, or cut off. **"No answer yet" never proves a node is dead.** Every distributed algorithm must be
safe even when its guesses about who is alive are wrong.

The **FLP result** (Fischer, Lynch, Paterson, 1985) proves that in a fully asynchronous system with even
one crash, no algorithm can guarantee consensus is reached in bounded time. Raft's way out: it is **always
safe**, and it **makes progress when timing behaves** (messages arrive faster than election timeouts).

### 7.4 No global clock

Each machine's clock drifts, and clocks can jump. You can't order events across machines by their
timestamps. Instead, systems use **logical clocks**: counters that only go up. Raft's **term** is one: a
message with an older term is out of date, whatever any clock says.

### 7.5 Timeouts

A **timeout** is a guess: "if nothing arrives in T, assume something is wrong." Raft uses an **election
timeout** (150–300 ms here, random) and a **heartbeat interval** (50 ms). Timeouts affect only liveness
(how fast things happen), never safety (whether something wrong can happen).

### 7.6 Network partitions

The network splits into groups that can't reach each other. A **one-way (asymmetric)** partition lets A
reach B but not B reach A. The simulator creates both kinds.

### 7.7 Safety vs liveness

- **Safety:** nothing bad ever happens ("never two leaders in one term"). One counterexample proves it
  broken.
- **Liveness:** something good eventually happens ("a leader is eventually elected"). Can only be checked
  within a window ("within 1 s of the faults stopping").

In Raft, safety never depends on timing; liveness does.

### 7.8 Invariants

An **invariant** is a statement that must be true in **every** state the system can reach. Raft's paper
lists five (Figure 3); this project checks those plus durability and linearizability.

### Self-check

1. Why is "n1 hasn't replied for a second, so it's dead" a dangerous conclusion?
2. Is "at most one leader per term" safety or liveness?

<details><summary>Answer</summary>

1. n1 might be alive but slow or partitioned. If the system acted as if it were dead in an unsafe way
   (say, two nodes both believing they lead), n1 coming back could cause conflicting decisions. Raft only
   uses timeouts to start elections, and elections are safe even when the guess is wrong.
2. Safety: it says something bad never happens, and a single bad state would violate it.

</details>

---

## 8. Majorities and quorums

### 8.1 The key fact: two majorities always overlap

A **majority (quorum)** of N nodes is more than half: 2 of 3, 3 of 5. Any two majorities share at least
one node, because together they count more than N.

```
5 nodes: A B C D E
majority 1: A B C
majority 2:     C D E      → C is in both
```

### 8.2 Why it matters

- **Elections:** each node votes once per term. Two candidates would each need a majority, the majorities
  overlap, and the shared node voted only once, so at most one wins.
- **Commit:** an entry stored on a majority will be on at least one node of any future majority, including
  the majority that elects the next leader. So the next leader can always find it.

### 8.3 How many failures can a cluster survive?

With **N = 2f + 1** nodes, a majority still exists after **f** failures:

| Nodes | Majority | Failures tolerated |
|---|---|---|
| 3 | 2 | 1 |
| 4 | 3 | 1 (no better than 3) |
| 5 | 3 | 2 |

That's why clusters have odd sizes. The project tests 3 and 5.

### 8.4 Split brain

**Split brain** = two parts of a cluster both act as leader and accept conflicting writes. Majorities
prevent it: only one side of a partition can have a majority.

### Self-check

A 5-node cluster splits into {A, B} and {C, D, E}. Which side can elect a leader and commit?

<details><summary>Answer</summary>

Only {C, D, E}: 3 of 5 is a majority. {A, B} can't get 3 votes or 3 copies of an entry, so even if A was
the old leader, nothing it accepts can commit.

</details>

---

## 9. Consensus and replicated state machines

### 9.1 State machine

A **state machine** is something with a current state that changes only by applying inputs (commands) one
at a time: `state + command → new state + result`. A key-value map is one:

```
state {}         + PUT x=1   → {x=1}       result OK
state {x=1}      + GET x     → {x=1}       result "1"
state {x=1}      + CAS x 1→2 → {x=2}       result swapped
```

Here: `KvStateMachine` (data map + client sessions).

### 9.2 Deterministic

A state machine is **deterministic** if the same commands in the same order always give the same state
and results. No randomness, no clocks, no iteration over unordered hash sets. Then:

> If every replica starts equal and applies the **same commands in the same order**, every replica ends
> equal.

### 9.3 Replicated state machine (RSM)

So replication reduces to one problem: make every node agree on **the same sequence of commands** (a
**log**). That is what Raft does. The state machine itself knows nothing about Raft.

```mermaid
flowchart LR
  C[client command] --> R[consensus module: Raft]
  R --> L1[log on n1]
  R --> L2[log on n2]
  R --> L3[log on n3]
  L1 --> S1[state machine n1]
  L2 --> S2[state machine n2]
  L3 --> S3[state machine n3]
```

### 9.4 Consensus

**Consensus:** several nodes agree on one value, even with failures. Properties:

- **Agreement:** no two nodes decide different values.
- **Validity:** the decided value was proposed by someone.
- **Termination:** nodes eventually decide (only under good timing, per FLP).

Raft solves consensus over and over: once per log index.

### 9.5 Commit vs apply

- **Committed:** the entry is stored on a majority and will never be lost or changed.
- **Applied:** the node has run it through its state machine.

A node applies only committed entries, in index order. Committing happens first; applying follows.

### 9.6 Paxos vs Raft

**Paxos** (Lamport, 1989/1998) was the classic consensus algorithm, proven correct but famously hard to
understand and to turn into a full system (logs, leaders, membership were left as exercises). **Raft**
(Ongaro & Ousterhout, 2014) gives the same guarantees, but is designed for understandability: one strong
leader, a log that only flows leader → followers, and election rules that guarantee the winner already
has every committed entry.

### Self-check

Why must the state machine be deterministic?

<details><summary>Answer</summary>

Raft only guarantees the same commands in the same order. If applying a command depended on time,
randomness or hash-set iteration order, replicas would diverge even with identical logs.

</details>

---

## 10. Consistency: linearizability and exactly-once

### 10.1 Consistency models

A **consistency model** says what results clients may see when several clients read and write
concurrently. From strongest to weakest (simplified):

| Model | Promise |
|---|---|
| **Linearizable** (this project) | behaves like a single copy; each operation takes effect at one instant between its start and its end |
| Sequential | some single order consistent with each client's own order, but not with real time |
| Eventual | replicas converge if writes stop; reads may be stale meanwhile |

### 10.2 Linearizability with a timeline

Each operation has an **invocation** (sent) and a **response** (answer received). Linearizable means you
can place a dot (the moment it "took effect") inside each operation's bar so that the results make sense
for one copy in dot order.

```
time →
client A:  |---- PUT x=1 ----|
client B:                        |-- GET x → 0 --|     ✗ not linearizable
                                                       (PUT finished before GET began,
                                                        so GET must see 1)

client A:  |---- PUT x=1 -------------|
client B:        |-- GET x → 0 --|                     ✓ fine: they overlap, GET's dot
                                                         can come before PUT's dot
```

The danger in Raft is a **stale read**: an old leader that doesn't know it was replaced answers from its
old state. M4's **ReadIndex** prevents it (11.6).

### 10.3 Delivery guarantees

| | Meaning | Risk |
|---|---|---|
| At-most-once | send once, never retry | operation may be lost |
| At-least-once | retry until answered | operation may run **twice** |
| Exactly-once | retry, and the server deduplicates | what we want |

Why retries cause duplicates: the client sends PUT, the leader commits it, then crashes before replying.
The client times out and retries on the new leader. Without dedup, the PUT runs twice (bad for CAS or
increments).

### 10.4 Idempotence and sessions

An operation is **idempotent** if doing it twice equals doing it once (`PUT x=1` is; `x = x + 1` isn't).
To make every command safe to retry, each client gets a **clientId** and numbers its requests with a
**seq**. The state machine remembers, per client, the last seq applied and its reply (a **session**). A
retry with the same seq gets the saved reply instead of running again. Dedup happens **at apply time**, on
every replica identically (because the session table is part of the replicated state).

### 10.5 CAP, briefly

During a network **P**artition a system must choose between **C**onsistency (linearizability) and
**A**vailability (every node answers). Raft chooses C: the minority side refuses requests. (PACELC adds:
even without partitions, there's a latency vs consistency trade-off; ReadIndex pays a round of messages
for consistent reads.)

### Self-check

1. A client's PUT times out. Did it happen?
2. Why is dedup done at apply time, not when the leader receives the request?

<details><summary>Answer</summary>

1. Unknown: it may or may not have committed. The client must retry with the **same** seq; dedup makes
   that safe either way.
2. A retry may reach a different leader, which has no memory of what the old leader received. Only
   committed, applied state is the same on every replica, so the session table must live in the state
   machine.

</details>

---

# Part III: Raft and storage

## 11. Raft vocabulary

This is a preview so EXPLANATION's chapters don't hit you with new words. EXPLANATION explains each one in
depth.

### 11.1 Roles

```mermaid
stateDiagram-v2
  [*] --> Follower
  Follower --> PreCandidate: election timeout (PreVote on)
  PreCandidate --> Candidate: majority would vote
  Follower --> Candidate: election timeout (PreVote off)
  Candidate --> Leader: majority of votes
  Candidate --> Follower: sees a leader or higher term
  Leader --> Follower: sees higher term, or CheckQuorum fails
  PreCandidate --> Follower: sees a leader
```

- **Follower:** passive; answers the leader and candidates.
- **Candidate:** asking for votes for a new term.
- **Leader:** accepts client commands, replicates them, decides commits. At most one per term.

### 11.2 Terms

Numbered periods, each starting with an election. At most one leader per term. Every message carries the
sender's term; seeing a higher term makes a node adopt it and step down to follower.

### 11.3 The log

```
index:  1     2     3     4     5
term:   1     1     2     3     3
cmd:   PUT  PUT   no-op  CAS   PUT
                          ↑ commitIndex = 4, lastApplied = 4 (entry 5 not committed yet)
```

Each **entry** = (index, term, command). An **index** is a position; the **term** is when the leader
created it.

### 11.4 Persistent vs volatile state (Raft paper Figure 2)

| Persistent (on disk before replying) | Volatile (rebuilt after restart) |
|---|---|
| `currentTerm`, `votedFor`, log entries | `commitIndex`, `lastApplied`, role, leader; on the leader `nextIndex[]`, `matchIndex[]` |

`currentTerm` + `votedFor` = the **hard state**.

### 11.5 The main messages

| Message | From → to | Purpose |
|---|---|---|
| RequestVote | candidate → all | "vote for me in term T; my log ends at (index, term)" |
| AppendEntries | leader → follower | new entries + commit index; empty = **heartbeat** |
| InstallSnapshot | leader → follower | send a snapshot in chunks to a follower that's too far behind |
| PreVote | pre-candidate → all | "would you vote for me?", changes nothing |

### 11.6 The important rules, one line each

- **Up-to-date check:** vote only for a candidate whose log is at least as up to date as yours (higher
  last term, or same last term and at least as long).
- **Log Matching:** if two logs have an entry with the same index and term, they are identical up to it.
  AppendEntries enforces it by sending `prevLogIndex`/`prevLogTerm` and rejecting on mismatch.
- **Commit rule (Figure 8):** a leader commits by counting replicas **only for entries of its own term**;
  older entries commit along with them. That's why a new leader appends a **no-op**.
- **Fast backup:** on mismatch, the follower says which term conflicts and where it starts, so the leader
  skips back a whole term at a time instead of one entry.
- **ReadIndex:** to serve a read, the leader notes its commit index (the **read index**), confirms it is
  still leader by a round of heartbeats acknowledged by a majority (a **read round**), waits until it has
  applied up to the read index, then reads locally. No log entry, no fsync.

### 11.7 Hardening words (M5)

- **PreVote:** ask "would you vote for me?" before raising the term, so a node cut off from the cluster
  doesn't keep raising its term and later disrupt a healthy leader.
- **CheckQuorum:** a leader that hasn't heard from a majority in an election timeout steps down by itself.
- **Leader stickiness:** a follower that heard from a live leader recently ignores vote requests.

### 11.8 The five Raft safety properties (Figure 3)

1. **Election Safety:** at most one leader per term.
2. **Leader Append-Only:** a leader never overwrites or deletes its own entries.
3. **Log Matching:** same index + term ⇒ same prefix.
4. **Leader Completeness:** a committed entry is in the log of every later leader.
5. **State Machine Safety:** no two nodes apply different commands at the same index.

This project adds **6. Durability** (a committed entry survives crashes on a majority; recovery returns
only what was synced) and **7. Linearizability** of client histories.

### 11.9 Not built here (so you know the words)

- **Membership change:** adding/removing nodes safely (joint consensus or one-at-a-time).
- **Lease reads:** serve reads without a heartbeat round, trusting clocks (rejected: clocks lie).
- **Follower reads:** followers serving reads after asking the leader for a read index.

---

## 12. Logs, WALs, snapshots and recovery

### 12.1 Write-ahead log (WAL)

**Write-ahead logging:** before changing state, append a description of the change to a log on disk and
fsync it. After a crash, replay the log to rebuild the state. Databases (PostgreSQL, SQLite) do this.

Here, the WAL stores **record types**: `SaveHardState`, `Entries`, `Truncate`, `SnapshotMark`, `Reset`.
Replaying them in order rebuilds the hard state and the Raft log.

> The Raft **log** (the replicated list of commands) and the **WAL** (one node's file of changes) are
> different things. The WAL is how one node stores its Raft log and hard state. WALs are never sent
> between nodes.

### 12.2 Segments

One endless file is awkward to clean up. The WAL is split into **segment** files
(`wal-0000000000000001.log`, ...). A new segment starts ("**rolls**") once the current one is past a size
limit (64 MB by default), and only right after a successful fsync. So every segment except the last is
fully durable.

### 12.3 Snapshot and log compaction

The log grows forever unless trimmed. A **snapshot** is the state machine's full state at some index N
(plus N's term). Once it is durable, entries 1..N are no longer needed: **log compaction**. Here the
driver takes one every 10,000 applied entries (`RAFT_SNAPSHOT_EVERY`). A **SnapshotMark(N)** record in the
WAL says "the log now starts after N".

### 12.4 Checkpoint

After compaction, old segments are still on disk full of dead entries. A **checkpoint** writes one fresh
segment with just: Reset, the hard state, the SnapshotMark, and the entries after N. It is written as
`.tmp`, fsynced, renamed, the directory fsynced, and only then are older segments deleted.

### 12.5 Recovery

```mermaid
flowchart TD
  A[start] --> B[delete .tmp leftovers]
  B --> C[scan each WAL segment, check length + CRC]
  C -->|bad frame in last segment| D[torn tail: cut it off, fsync]
  C -->|bad frame in an older segment| E[corruption: halt]
  C -->|all good| F[replay records]
  D --> F
  F --> G[load snapshot, align with the log base]
  G --> H[restore state machine from snapshot]
  H --> I[new core as follower]
```

### 12.6 InstallSnapshot

If a follower is so far behind that the leader has already compacted the entries it needs, the leader
sends its snapshot instead, in chunks. The follower saves it durably, compacts its log onto it, and
replaces its state machine.

### 12.7 Fail-stop on storage errors

If fsync fails, you can't know what reached the disk. Continuing might mean promising things that aren't
durable. So the node **halts** (`NodeHaltedException` → process exits). A crashed node is something Raft
handles; a node that lies about its disk is not.

### Self-check

1. Is the WAL replicated to other nodes?
2. Why must the snapshot be durable before the SnapshotMark?

<details><summary>Answer</summary>

1. No. Each node has its own WAL. What's replicated is the Raft log (entries via AppendEntries) and, when
   needed, a snapshot (InstallSnapshot).
2. The SnapshotMark lets the WAL forget entries 1..N. If the mark were durable but the snapshot not, a
   crash would leave neither the entries nor the snapshot: data lost. Recovery treats that as
   corruption (snapshot index < log base → halt).

</details>

---

# Part IV: How the code is built

## 13. Java features and concurrency used here

### 13.1 Language features

| Feature | What it is | Where |
|---|---|---|
| `record` | an immutable data class: fields, constructor, `equals`, `hashCode`, `toString` generated | `LogEntry`, every `Message`, `Ready` |
| `sealed interface` | an interface whose implementations are a fixed, known list | `Message`, `Event`, `RoleState`, `PersistOp` |
| pattern-matching `switch` | `switch (m) { case Message.PreVote pv -> ... }`; with sealed types, the compiler checks every case is handled | `RaftNodeCore.onMessage` |
| `Optional<T>` | a value that may be absent, instead of `null` | `votedFor`, `leaderHint` |
| `final` class | can't be subclassed | most classes (also avoids the `this-escape` lint) |
| immutability | objects never change after creation, so they can be shared between threads safely | records, `View` |

Why a sealed `RoleState` instead of an enum: each role carries different data (a Candidate has its
votes, a Leader has `nextIndex`/`matchIndex`, reads and transfers). A sealed type makes "leader-only data
exists only while leader" a compile-time fact.

### 13.2 Concurrency tools

| Tool | Meaning | Where |
|---|---|---|
| `Thread` | a separate line of execution | loop, ticker, per-peer sender |
| `ArrayBlockingQueue` | a bounded thread-safe queue; `offer` fails when full, `poll` waits for an item | the mailbox (50,000), peer queues (10,000) |
| `drainTo` | take everything queued at once | group commit batches |
| `CompletableFuture` | a box for a result that arrives later; one thread waits, another completes it | client requests waiting for commit |
| `AtomicBoolean` | a boolean that threads can test-and-set safely | tick coalescing (`tickPending`) |
| `volatile` / happens-before | rules for when one thread's writes become visible to another | published immutable `View` for /status |

### 13.3 Build and test tools

- **Gradle multi-module build:** each `raft-*` folder is a module with its own dependencies; `buildSrc`
  holds shared settings (Java 21, `-Werror -Xlint:all`: every warning is an error).
- **JUnit 5:** test framework (`@Test`). **AssertJ:** readable assertions (`assertThat(x).isEqualTo(3)`).
- **jqwik:** property-based testing for Java (15.3).

---

## 14. Randomness, seeds and deterministic simulation

### 14.1 Pseudo-random number generators (PRNG)

A computer's "random" numbers come from a formula: a **PRNG** starts from a number called the **seed** and
produces a sequence that looks random but is **fully determined by the seed**. Same seed → same sequence,
every time, on every machine. Java: `java.util.SplittableRandom` (used by the simulator and `SimDisk`).

### 14.2 Determinism

A program is **deterministic** if the same inputs always give the same outputs and the same steps. Real
clusters are not: thread timing, network delays and clocks vary every run, so a bug seen once may never
appear again.

### 14.3 Discrete-event simulation

Instead of real time and real threads, keep a **priority queue of future events** ordered by (virtual
time, sequence number). Repeatedly take the earliest, set "now" to its time, run it. Running an event may
schedule new ones (a message delivery 3 ms later, a timeout, a crash). No waiting: a 13-second run takes
a fraction of a second.

```mermaid
flowchart LR
  Q[(event queue by time, seq)] --> P[pop earliest, now = its time]
  P --> R[run it on the real Raft code]
  R --> S[schedule new events: deliveries, ticks, faults]
  S --> Q
  R --> C[run invariant checkers]
```

### 14.4 Deterministic simulation testing

Combine the two: every random choice (message delays, drops, duplicates, which node crashes, timeouts,
client operations) comes from one seeded PRNG. Then **a seed is a complete description of a run.** If seed
4811 fails, `./gradlew :raft-sim:test -Psim.seed=4811` replays exactly the same run, event for event, so
you can add logging and find the bug. FoundationDB and TigerBeetle made this approach well known.

The simulator runs the **real** core, driver, state machine and WAL code; only the clock, network, disk
and threads are simulated.

### 14.5 What "0 failures over 5,000 seeds" means

Each seed is a different random scenario (crashes, partitions, losses). 0 failures doesn't prove there are
no bugs, but statistics bounds how common an undetected failing scenario can be: by the **rule of three**,
0 failures in n independent trials means the failure rate is below about 3/n with 95% confidence. For
5,000 seeds: below 0.06% per seed, for the kinds of scenarios the simulator generates. Mutation testing
(15.4) checks that the checkers would have noticed.

---

## 15. Testing ideas: invariants, properties, mutations, checkers

### 15.1 Unit, integration, end-to-end

- **Unit test:** one class in isolation (`RaftNodeCore` with handcrafted events).
- **Integration test:** several real parts together (3 JVMs with gRPC and kill -9).
- **Simulation test:** the whole cluster under random faults, checked by invariants.

### 15.2 Invariant checkers

Code that watches the system and fails the run the moment an invariant breaks. The simulator runs them
after **every** event (Election Safety, Log Matching, Durability...) and some at the end (liveness,
linearizability). A failure prints the seed and the last few hundred events (the **trace**).

### 15.3 Property-based testing (jqwik)

Instead of writing examples by hand, state a **property** that must hold for all inputs and let the
library generate hundreds of random inputs. If one fails, it **shrinks** it to a minimal counterexample.

```java
@Property
void anyAcceptedBytesAreCanonical(@ForAll byte[] bytes) {
    // if decode accepts these bytes, encoding the result must give back exactly these bytes
}
```

jqwik draws new random inputs each run, so a new failure on untouched code is a **new input**, not a
flake: pin it as a regular test.

### 15.4 Mutation testing

How do you know the checkers would catch a bug? **Plant one on purpose** (a mutation): skip the
up-to-date check in voting, apply snapshots naively, send before fsync, skip dedup... and check the
simulator fails. If a mutation is never caught, the tests have a blind spot. Here each mutation is one line
marked `// MUTATION (test only)`, enabled only by tests.

### 15.5 Checking linearizability

Record every client operation's invocation time, response time and result (a **history**). Then search for
an order of the operations that (a) respects real time (if A finished before B started, A comes first) and
(b) matches what a single copy would return. The **Wing & Gong** algorithm searches these orders with
backtracking; **Lowe's memoization** avoids re-exploring the same states. The general problem is
NP-complete, so the checker splits the history **per key** (operations on different keys are independent)
and has a step budget. Operations whose result never arrived (timed out) are "unknown": they may or may
not have taken effect.

### 15.6 Shadow model

The `DurabilityChecker` keeps its own simple copy (a **shadow**) of what each node has synced. At each
restart, the recovered state must equal the shadow plus some prefix of the unsynced writes. Anything else
means the storage lost or invented data.

---

## 16. Performance: latency, throughput, percentiles

| Word | Meaning |
|---|---|
| **Latency** | time for one operation, from send to answer |
| **Throughput** | operations completed per second (ops/s) |
| **Percentile** | p50 (median): half are faster; p99: 99% are faster |
| **Tail latency** | the slow end (p99, p99.9). With many requests, users hit the tail often |
| **Closed-loop client** | sends the next request only after the previous answer (our benchmark clients) |
| **Open-loop client** | sends at a fixed rate regardless of answers (models real traffic) |
| **Little's law** | in-flight requests = throughput × latency. Closed loop with C clients: throughput ≈ C / latency |
| **Batching** | doing many things for the cost of one (group commit) |
| **Saturation** | the point where adding clients raises latency but not throughput |
| **Failover time** | from leader death to the next successful write (about 200 ms here: detection + election + commit) |

Benchmarking traps: a warm-up period (JIT compilation), noise from other programs, one run being a fluke
(repeat and take medians), and measuring the client instead of the server. BENCHMARKS.md lists the limits
of ours (BM1–BM5), e.g. all nodes on one machine.

---

## 17. Running it: Gradle, Docker, signals, metrics

- **Gradle tasks:** `./gradlew build` (compile + test), `:raft-dashboard:run`, `:raft-server:installDist`.
  `./gradlew` is the **wrapper**: run it from the project folder.
- **Docker:** packages a program with its runtime into an **image**; a running image is a **container**.
  **Docker Compose** starts several containers from `compose.yaml` (our 3-node cluster on 8081–8083), each
  with its own **volume** (persistent disk folder).
- **Signals:** `kill -9` = SIGKILL (no cleanup, simulates a crash); `kill` = SIGTERM (polite stop).
- **Exit status:** a number a process returns; 0 = success. A halted node exits with 1.
- **Metrics:** numbers a server exposes for monitoring. **Micrometer** collects them in Java;
  **Prometheus** format is plain text at `/metrics` (the gauge `raft.commit.index` appears as
  `raft_commit_index 42.0`). **Counter** only goes up;
  **gauge** goes up and down; **timer/histogram** records durations.

---

## 18. Design patterns in this codebase

### 18.1 Functional core, imperative shell

Keep the logic **pure**: no I/O, no threads, no clock. It takes an input and returns a description of what
to do. Around it, a thin shell actually does it. Here:

- **core:** `RaftNodeCore.step(event) → Ready` (pure Raft rules);
- **shell:** `NodeDriver` executes the Ready (persist → fsync → send → apply → notify);
- **outer shell:** `RaftServer` (threads, HTTP, gRPC) or `Simulation` (virtual everything).

The pure core is what makes deterministic simulation and simple unit tests possible. (etcd's Raft library
uses the same `Ready` idea.)

### 18.2 Single-threaded event loop with a mailbox

See 1.5. Also called the **actor** pattern: an object that owns its state and processes messages one at a
time.

### 18.3 Interfaces as seams

`Storage`, `Transport`, `Disk`, `StateMachine` are interfaces. Production plugs in `FileWalStorage` +
`RealDisk` + `GrpcTransport`; the simulator plugs in `FileWalStorage` + `SimDisk` + a simulated network,
and wraps storage in `TrackedStorage` so checkers can watch. Swapping implementations without touching
the core is what lets one codebase run in both worlds.

### 18.4 Decorator

`TrackedStorage` wraps a real `Storage`, passes every call through, and also reports it to the trackers.
`TimedDisk` wraps a `Disk` to time fsyncs for metrics.

### 18.5 Fail-fast and fail-stop

Unimplemented paths **throw** instead of silently doing nothing; impossible states throw
`IllegalStateException`. A storage failure stops the process. Errors surface early instead of corrupting
data quietly.

---

# 19. Glossary A–Z

| Term | Meaning |
|---|---|
| **AppendEntries** | leader → follower message carrying entries and the commit index; empty = heartbeat |
| **apply** | run a committed entry through the state machine |
| **atomic** | all or nothing; nobody sees a half-done state |
| **backpressure** | a slow consumer making producers slow down or drop |
| **batch** | several events handled together (one fsync for all) |
| **Byzantine fault** | a node that lies; not handled by Raft |
| **CAS** | compare-and-swap: set x to new only if it currently equals expected |
| **canonical** | one exact byte form per value |
| **checkpoint** | a fresh WAL segment holding just the live state, replacing older segments |
| **CheckQuorum** | leader steps down if a majority hasn't answered within an election timeout |
| **chunk** | a piece of a snapshot sent in InstallSnapshot |
| **client session** | per-client record of last seq + reply, for dedup |
| **cluster** | the group of nodes acting as one service |
| **commit index** | highest log index known to be committed |
| **committed** | stored on a majority; will never be lost |
| **consensus** | agreeing on a value despite failures |
| **CRC32C** | 32-bit checksum that detects accidental corruption |
| **dedup** | recognizing a retried request and not running it again |
| **deterministic** | same input, same output and same steps, every time |
| **driver** | `NodeDriver`: executes the core's `Ready` (I/O side) |
| **durable** | fsynced; survives power loss |
| **election timeout** | random wait (150–300 ms) before a follower starts an election |
| **event loop** | one thread handling one event at a time from a queue |
| **fail-stop** | stopping on purpose rather than continuing in an unknown state |
| **fast backup** | follower hints (conflictTerm, conflictIndex) so the leader skips back a term at a time |
| **Figure 8** | Raft paper scenario showing why old-term entries can't be committed by counting |
| **fsync** | force a file's data to durable storage |
| **gRPC** | RPC framework over HTTP/2 with protobuf |
| **group commit** | one fsync for many requests |
| **hard state** | `currentTerm` + `votedFor` |
| **hash** | fixed-size fingerprint of data |
| **heartbeat** | periodic AppendEntries keeping followers from electing |
| **history** | recorded client operations with times and results, for linearizability checking |
| **idempotent** | doing it twice equals doing it once |
| **index** | position of an entry in the log |
| **InstallSnapshot** | leader sends a snapshot to a far-behind follower |
| **invariant** | must hold in every reachable state |
| **jqwik** | property-based testing library |
| **leader** | the node that accepts writes and replicates them; at most one per term |
| **lease read** | read without a heartbeat round, trusting clocks (not used) |
| **linearizable** | behaves like one copy; each op takes effect at an instant within its duration |
| **liveness** | something good eventually happens |
| **log** | ordered list of commands (Raft) |
| **Log Matching** | same index + term ⇒ identical prefixes |
| **mailbox** | the event loop's input queue |
| **majority / quorum** | more than half the nodes |
| **matchIndex** | leader's view: highest index known replicated on a follower |
| **mutation** | a bug planted on purpose to test the checkers |
| **Nagle** | TCP batching of small writes; disabled with TCP_NODELAY |
| **nextIndex** | leader's view: next index to send a follower |
| **no-op** | empty entry a new leader appends to commit older entries |
| **node** | one server process in the cluster |
| **page cache** | OS memory holding file data before it reaches disk |
| **partition** | network split; one-way partitions block only one direction |
| **percentile** | p99 = 99% of operations were faster |
| **persist** | write to storage (then fsync to make it durable) |
| **PreVote** | dry-run election that changes nothing unless a majority agrees |
| **PRNG** | pseudo-random generator, determined by its seed |
| **property-based test** | test a rule over many generated inputs |
| **protobuf** | Google's binary serialization format |
| **ReadIndex** | linearizable reads via a heartbeat round, without a log entry |
| **read round** | number echoed by followers to confirm the leader for a batch of reads |
| **Ready** | the core's output for one event: persist, messages, apply, notices |
| **recovery** | rebuilding a node from its files after a restart |
| **replica** | one copy of the data |
| **RequestVote** | candidate's request for a vote |
| **role** | follower, pre-candidate, candidate or leader |
| **safety** | nothing bad ever happens |
| **seed** | number that fixes a PRNG's whole sequence; replays a simulation exactly |
| **segment** | one file of the WAL |
| **seq** | client's request number, for dedup |
| **serialization** | object → bytes |
| **shadow model** | a checker's simple copy of expected state |
| **snapshot** | full state machine state at an index, replacing earlier log entries |
| **SnapshotMark** | WAL record saying the log now starts after index N |
| **split brain** | two leaders accepting conflicting writes (prevented by majorities) |
| **split vote** | no candidate gets a majority; retried after new random timeouts |
| **stale read** | reading old data after a newer write completed |
| **state hash** | hash of a state machine's state, to compare replicas |
| **state machine** | state changed only by applying commands in order |
| **step down** | leader/candidate becomes follower (higher term, or lost quorum) |
| **stickiness** | followers ignore vote requests while a leader is alive |
| **tail latency** | the slowest few percent of operations |
| **term** | election number; a logical clock |
| **throughput** | operations per second |
| **tick** | a 10 ms unit of logical time |
| **torn write** | half-written record at the end of a file after a crash |
| **trace** | recent events printed when a simulation fails |
| **tracker** | simulator component following each node's log via hashes |
| **TrackedStorage** | storage wrapper reporting writes to trackers and checkers |
| **WAL** | write-ahead log: append changes to disk before relying on them |

---

# 20. Where to read more

- **Raft paper:** Ongaro & Ousterhout, "In Search of an Understandable Consensus Algorithm" (2014), in
  this repo at `references/raft-paper-ongaro-ousterhout-2014.pdf`. Figure 2 is the whole algorithm on one
  page.
- **Ongaro's PhD thesis** (2014): sessions (§6.3), ReadIndex (§6.4), PreVote (§9.6), CheckQuorum (§6.2).
- **The Raft visualization:** raft.github.io (watch elections and replication interactively).
- **Martin Kleppmann, *Designing Data-Intensive Applications*:** chapters 5 (replication), 8 (trouble with
  distributed systems), 9 (consistency and consensus). The best single background book for this project.
- **Herlihy & Wing (1990), "Linearizability":** the original definition.
- **Jepsen (jepsen.io):** real databases tested for linearizability; great examples of what goes wrong.
- **FoundationDB's simulation testing talk** ("Testing Distributed Systems w/ Deterministic Simulation",
  Will Wilson): the idea behind `raft-sim`.
