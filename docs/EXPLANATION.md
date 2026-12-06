# Explanation: learning notes

These notes explain what was built in each milestone and why, so you can re-learn it later without
the original conversation. Each milestone gets its own section, added when that milestone is done.

Reference: *In Search of an Understandable Consensus Algorithm (Extended Version)*, Ongaro &
Ousterhout, 2014 (written "§5.2" or "Figure 2" below), plus Ongaro's PhD thesis (written "thesis §6.4").

**About the diagrams:** flow, sequence and state diagrams use [Mermaid](https://mermaid.js.org), which
GitHub renders automatically. In IntelliJ, enable it under Settings → Languages & Frameworks → Markdown
→ Markdown Extensions → Mermaid. Diagrams of logs (rows of entries) are plain text so the columns line
up everywhere.

---

# M1: Leader Election

**Status:** done (2026-11-22). Election Safety held over 5,000 chaos seeds each on 3-node and 5-node
clusters.

## Contents
0. [Words you need first](#m1-0-words)
1. [The big picture](#1-the-big-picture)
2. [Project setup decisions](#2-project-setup-decisions)
3. [The two core design decisions (D1, E1)](#3-the-two-core-design-decisions-d1-e1)
4. [Raft leader election: concepts](#4-raft-leader-election-concepts)
5. [How the code implements it](#5-how-the-code-implements-it)
6. [The simulator](#6-the-simulator)
7. [Invariant checkers](#7-invariant-checkers)
8. [Mutation testing: proving the checkers work (seed 9 walkthrough)](#8-mutation-testing-proving-the-checkers-work)
9. [Tests written](#9-tests-written)
10. [Results](#10-results)
11. [Shortcuts taken and what M2 must fix](#11-shortcuts-taken-and-what-m2-must-fix)
12. [Study questions (with answers)](#12-study-questions-with-answers)
13. [Glossary](#13-glossary)

---

<a id="m1-0-words"></a>
## 0. Words you need first

| Term | Meaning |
|---|---|
| **distributed system** | several computers working together over a network, which can fail independently of each other |
| **node (server)** | one of those computers, running one copy of our program |
| **cluster** | the fixed group of nodes (3 or 5 here) that together act as one key-value store |
| **replication** | keeping a copy of the same data on several nodes, so losing one node loses nothing |
| **consensus** | getting nodes to agree on one value (here: one sequence of commands) even when some crash or messages get lost |
| **Raft** | a consensus algorithm designed to be easy to understand (Ongaro & Ousterhout, 2014). It works by electing one leader that makes all the decisions |
| **crash-recovery fault** | a node stops (power loss, kill -9) and may later restart with whatever was on its disk. Raft tolerates these |
| **Byzantine fault** | a node that lies or acts maliciously. Raft does **not** handle these, and neither do we |
| **asynchronous network** | messages can be delayed by any amount, lost, duplicated or arrive out of order. There is no upper bound on delay, so "no answer yet" never proves a node is dead |
| **network partition** | the network splits into groups that can't reach each other. A **one-way** (asymmetric) partition lets A reach B but not B reach A |
| **role** | what a node is doing right now: **follower** (listens), **candidate** (asking for votes) or **leader** (in charge) |
| **leader** | the one node that accepts client commands and tells the others what to store. At most one per term |
| **term** | an election number: 1, 2, 3… Each election starts a new term. Terms only go up, and act as a **logical clock**: a message with an older term is out of date |
| **election** | a follower that hears nothing from a leader becomes a candidate, raises the term by 1, votes for itself and asks the others for votes |
| **RequestVote** | the message a candidate sends to ask for a vote (Figure 2) |
| **vote / votedFor** | each node votes for at most **one** candidate per term and remembers whom (`votedFor`) |
| **quorum / majority** | more than half the nodes: 2 of 3, 3 of 5. A candidate needs a majority of votes to win |
| **heartbeat** | an empty AppendEntries the leader sends regularly to say "I'm still here", which stops followers from starting elections |
| **election timeout** | how long a follower waits without hearing from a leader before starting an election. **Random** (in [T, 2T)) so nodes rarely time out together |
| **split vote** | several candidates split the votes and nobody gets a majority. Random timeouts make the next try likely to succeed |
| **step down** | a node that sees a higher term in any message updates its term and becomes a follower |
| **Election Safety** | invariant 1: at most one leader per term, ever |
| **hard state** | `currentTerm` and `votedFor`: what must survive a crash, or a restarted node could vote twice in one term |
| **fsync** | the call that forces written data from memory onto the physical disk. Only then is it safe to reply |
| **tick** | one unit of logical time (10 ms in the simulator). Timeouts are counted in ticks, not read from a clock |
| **safety vs liveness** | safety: nothing bad ever happens (two leaders). Liveness: something good eventually happens (a leader gets elected). In Raft, **safety never depends on timing**; only liveness does |
| **deterministic simulation** | running all nodes in one program with a fake clock and fake network, driven by a seeded random generator |
| **seed** | the number that starts the random generator. Same seed, same run, so any failure can be replayed exactly |
| **invariant** | a property that must hold in every state the system can ever reach |
| **mutation test** | breaking one rule on purpose to prove the checkers notice |

### Why a majority makes two leaders in one term impossible: an example

```
5 nodes: A B C D E. Term 7. Each node votes at most once in term 7.

  candidate A gets votes from:  A B C        (3 of 5: wins)
  candidate E would need 3:     E D + ???    (A, B, C already voted for A)

Any two majorities of 5 overlap in at least one node. That node voted only once,
so it can't have helped both A and E win term 7.
```

That's why `votedFor` must be on disk (fsynced) before the vote is sent. A node that forgot its vote
after a crash could vote again, and the overlap argument would break.

---

## 1. The big picture

We are building a **replicated key-value store**: several servers (3 or 5) that each keep a copy of the
same data. Any server can crash, and the network can lose, delay, duplicate or reorder messages, but
the cluster must keep behaving like **one correct server**. **Raft** is the consensus algorithm that
makes the copies agree.

Raft works by electing **one leader**. All writes go through the leader, which copies them to the
others. M1 builds only the election part: how servers agree on who the leader is.

### Architecture: strict layering

```
          client library (M4)
                 │
   ┌─────────────▼─────────────┐
   │        raft-node          │  driver: one thread, executes effects in order
   │   (NodeDriver)            │  persist + fsync → send → apply → notify
   └──┬──────────┬──────────┬──┘
      │          │          │
┌─────▼───┐ ┌────▼─────┐ ┌──▼──────────────┐
│ storage │ │transport │ │ statemachine    │
│ (disk)  │ │(network) │ │ (KV store, M2)  │
└─────────┘ └──────────┘ └─────────────────┘
      ▲ none of these are called by the core
┌─────┴─────────────────────────────────────┐
│ raft-core: PURE state machine             │
│ input: Event → output: Ready (effects)    │
│ no threads, no I/O, no clock, seeded RNG  │
└───────────────────────────────────────────┘
```

**Why a pure core?** If the core never touches a clock, the disk, the network or threads, then the same
inputs always produce the same outputs. That makes it **deterministic**, which means:
- unit tests are simple: feed events in, check the `Ready` that comes out;
- the simulator can run thousands of chaotic scenarios in seconds of virtual time, and any failure can
  be **replayed exactly** from its seed number.

The core gets time only as `Tick` events (one tick = 10 ms in the simulator) and gets randomness only
from a `RandomGenerator` passed in at construction (seeded in tests).

### The 7 Gradle modules

| Module | What lives there | Depends on |
|---|---|---|
| `raft-core` | Raft rules, message/event/effect types | nothing |
| `raft-storage` | `Storage` interface, `InMemoryStorage` (file WAL in M3) | core |
| `raft-transport` | `Transport` interface (gRPC in M5) | core |
| `raft-statemachine` | KV store + client session table (M2/M4) | core |
| `raft-node` | `NodeDriver`: runs the core and executes its effects | core, storage, transport, statemachine |
| `raft-client` | client library (M4) | transport |
| `raft-sim` | deterministic simulator, fault injection, invariant checkers | all of the above |

Separate Gradle modules (instead of packages in one module) mean **the compiler enforces the layering**:
`raft-core` physically cannot import storage or gRPC code.

---

## 2. Project setup decisions

### Why the Spring Initializr scaffold was removed
The original project was generated by Spring Initializr with about 62 dependencies and a compose file
starting 12 databases. Problems:
1. The only test (`contextLoads`) started a dozen Docker containers through Testcontainers, so every
   test run needed Docker and took minutes, which is fatal for running 1,000+ simulation seeds.
2. Spring Boot auto-configures JPA, Mongo, Cassandra and so on, so the app crashes on startup without
   those databases.
3. The brief says plain Java, no Spring. Spring would also hide the threading and event loop we want to
   learn.
4. Lombok generates hidden code; records do the same job visibly.
5. A single module can't enforce layering.
6. Unused build plugins (Hibernate, GraalVM, GraphQL codegen, Asciidoctor) slow the build and can break it.

### Java 21 (not 17)
The brief said Java 17, and you chose 21. Java 21 has **pattern-matching `switch` over sealed types**, so:
```java
switch (event) {
    case Event.Tick t -> onTick();
    case Event.MessageReceived(Message m) -> onMessage(m);
    ...
}
```
If a new event type is added later, **every such switch stops compiling** until it handles the new
case. That's the "exhaustive switch" rule from the brief. In Java 17 this was only a preview feature.

### compose.yaml
The Raft store *is* the database (each node keeps its own write-ahead log on disk), so no external
database is needed. `compose.yaml` defines a **3-node cluster of our own nodes** for M5 real-process
tests:
- each node has its **own named volume** (bind mounts on macOS can weaken fsync guarantees);
- `restart: "no"`, so a crash test decides when a node comes back;
- `docker compose kill node2` sends SIGKILL, the same as `kill -9`.

It can't run until M5 adds the node's `main` class, gRPC and a Dockerfile.

---

## 3. The two core design decisions (D1, E1)

Full text is in `DESIGN.md`.

### D1: each node persists its own state; the core keeps an in-memory copy of the log
Each node saves to its own disk:
- **hard state**: `currentTerm` and `votedFor` (who it voted for in that term)
- **log entries**
- **snapshots** of the state machine (from M3)

On restart, `Storage.loadAll()` returns everything, and the core is rebuilt from it. While running, the
core reads only its **in-memory copy** of the log, never the disk. Storage is write-only until the next
restart.

*Rejected alternative:* the core reads the log from storage on demand (as etcd does). It uses less
memory but puts I/O inside the pure core.

### E1: `step(event)` returns a `Ready`, and the driver executes it before the next event
```
event ──► core.step(event) ──► Ready { persist, messages, toApply, notices, softState }
                                  │
              driver executes, IN THIS ORDER:
              1. persist all ops, then ONE fsync
              2. send messages
              3. apply committed entries to the state machine   (M2)
              4. notify waiting clients                          (M4)
```
The core has **already updated its memory** as if the `Ready` were done. That's safe only because the
driver is **single-threaded** and won't call `step()` again until the `Ready` is fully executed.

*Rejected alternative:* etcd's `Ready()`/`Advance()` handshake. It is more flexible (it can send while
an fsync is still in progress), but it has more states and more ways to misuse it.

### D1a: snapshot boundary rules (needed in M3)
- Compact the log only up to `lastApplied` (applied means committed, so nothing needed is thrown away).
- `termAt(snapshotIndex)` returns `snapshotTerm`, so the AppendEntries consistency check still works at
  the boundary.
- A follower receiving `prevLogIndex < snapshotIndex` has received a **stale** message, not a conflict.
  It skips the entries it already has and **never truncates below the snapshot**.
- A leader whose follower needs entries that were compacted away sends **InstallSnapshot**.
- InstallSnapshot handling follows Figure 13: ignore stale snapshots, keep the log suffix if it matches,
  otherwise discard the log.

### E1a: driver rules
1. **One mailbox:** network threads and timers only enqueue events. Nothing calls the core directly.
2. **A failed fsync stops the node** (fail-stop). Don't just "skip sending and carry on", because:
   - the core's memory already says the vote is saved, so memory and disk now disagree;
   - on Linux, after a failed fsync the OS may drop the unwritten data, and a later fsync can report
     success anyway ("fsyncgate", PostgreSQL 2018).

   The only safe recovery is to crash and reload from what is really on disk.
3. **Every message waits for the fsync**, even heartbeats.
4. **Deterministic state machine:** no clock, no randomness, sorted (canonical) snapshot serialization.
   Then two nodes at the same `lastApplied` produce byte-identical snapshots.
5. **Snapshots are taken at exactly `lastApplied`,** between two `Ready`s.

---

## 4. Raft leader election: concepts

### 4.1 Which algorithm?
Not a separate choice: this is **Raft's own leader election (§5.2)**, not Bully, Ring or Paxos. Its
ingredients are:
- **terms** (a logical clock),
- **randomized election timeouts**,
- **majority voting**,
- **one vote per node per term, first come first served**,
- the **election restriction** (§5.4.1): a node won't vote for a candidate whose log is behind its own.

PreVote (M5) is an *extension* of Raft, not a different algorithm.

### 4.2 Terms
A **term** is a number that only goes up. It acts as a **logical clock**:
- each term starts with an election;
- each term has **at most one leader** (or none, if the vote split);
- every message carries the sender's term.

**The term rule (§5.1, Figure 2 "All Servers"):** if a node sees any message with a term **higher** than
its own, it:
1. sets `currentTerm` to that term,
2. clears `votedFor` (a new term means a fresh vote),
3. becomes a **follower**.

A message with a **lower** term is stale. It gets rejected (and the reply carries the current term, so
the sender learns it's behind) or ignored.

### 4.3 Roles
```
             timeout, start election
 ┌──────────┐ ─────────────────────► ┌───────────┐  wins majority  ┌────────┐
 │ FOLLOWER │                        │ CANDIDATE │ ──────────────► │ LEADER │
 └──────────┘ ◄───────────────────── └───────────┘                 └────────┘
      ▲   sees higher term, or a leader     │ timeout again:            │
      │   of its own term                   └─► new election,           │
      │                                         term + 1                │
      └──────────────────── sees higher term ───────────────────────────┘
```

### 4.4 An election, step by step
1. A follower hears nothing from a leader for its **election timeout** (random, 100–190 ms here).
2. It becomes a **candidate**:
   - `currentTerm += 1`
   - `votedFor = self`
   - **persist both to disk (fsync)**
   - reset its election timer with a new random timeout
   - send `RequestVote(term, lastLogIndex, lastLogTerm)` to every other node
3. Each receiver decides whether to vote (rules in 4.5) and replies `RequestVoteResponse(term, granted)`.
4. If the candidate collects votes from a **majority** (2 of 3, or 3 of 5, counting itself), it becomes
   **leader** and immediately sends heartbeats.
5. If it hears from a valid leader of its term, or sees a higher term, it becomes a follower.
6. If its timer fires again with no winner (a **split vote**), it starts a new election in term + 1.

**The same election as a message diagram** (3 nodes; n1's timer fires first):

```mermaid
sequenceDiagram
    participant N1 as n1
    participant N2 as n2
    participant N3 as n3
    Note over N1: election timeout fires<br/>term 1 → 2, votedFor = n1<br/>fsync, new random timeout
    N1->>N2: RequestVote(term 2, lastLogIndex, lastLogTerm)
    N1->>N3: RequestVote(term 2, lastLogIndex, lastLogTerm)
    Note over N2: term 2 > 1 → adopt term 2<br/>log check OK, not voted yet<br/>votedFor = n1, fsync, reset timer
    N2-->>N1: granted (term 2)
    Note over N1: 2 votes of 3 (itself + n2)<br/>= majority → LEADER of term 2
    N1->>N2: AppendEntries (heartbeat)
    N1->>N3: AppendEntries (heartbeat)
    N3-->>N1: granted (term 2), arrives late: ignored, already leader
    Note over N2,N3: heartbeats every 20 ms keep resetting<br/>their timers, so no new election starts
```

### 4.5 Voting rules (Figure 2, RequestVote receiver)
A node grants its vote only if **all three** hold:
1. **Term OK:** the request's term equals its `currentTerm` (after applying the term rule: a higher
   term was already adopted, and a lower one means reject).
2. **Hasn't voted for someone else:** `votedFor` is empty or already this candidate.
3. **Candidate's log is at least as up to date** (§5.4.1). Compare the **last entries**:
   - higher last term wins;
   - with the same last term, the longer (or equal) log wins.

Granting a vote means: set `votedFor = candidate`, **persist it before replying**, and reset the
election timer.

Examples (my log vs. the candidate's):

| My log (last term, length) | Candidate (last term, length) | Grant? | Why |
|---|---|---|---|
| (3, 2) | (2, 5) | ❌ | candidate's last term is lower, so length doesn't matter |
| (3, 3) | (3, 2) | ❌ | same last term but the candidate is shorter |
| (1, 3) | (2, 1) | ✅ | candidate's last term is higher, even though it's shorter |

**Why rule 3 exists:** it guarantees a new leader already has every committed entry (Leader
Completeness, §5.4). M1 logs stay empty during simulation, so this rule only gets real chaos coverage
in M2.

### 4.6 Why two leaders in the same term are impossible
- A leader needs a **majority** of votes.
- Any two majorities of the same cluster **overlap** in at least one node. With 3 nodes, two groups of 2
  must share someone.
- That shared node **votes only once per term**.
- So two candidates can't both get a majority **in the same term**.

This depends on the vote being **durable**. A node that forgets its vote after a crash can vote twice,
and then two leaders become possible (shown for real in section 8).

### 4.7 Duplicate votes: how we detect and handle them
The network can duplicate messages. There are two places this matters, and neither needs message IDs.

**(a) The candidate receives the same "yes" twice.**
- Votes are stored as a **`Set<NodeId>` of voters**, not a counter (`RoleState.Candidate.withVote`).
- Each response carries `from` (the voter's ID). Adding node 2 twice still leaves one entry.
- With a counter, `votes++` twice would count one node as two votes. With 3 nodes, that would wrongly
  make the candidate leader.
- A response also counts **only if its term equals the candidate's current term**, so a "yes" from an
  earlier election can't be reused.

**(b) The voter receives the same request twice.**

| `votedFor` | Action |
|---|---|
| empty | grant, and persist `votedFor = candidate` |
| this same candidate | grant again (a harmless repeat, nothing new to persist) |
| a different node | refuse |

So "is this a duplicate?" means: is the voter already in the set (candidate side), or does `votedFor`
already name this candidate (voter side)?

### 4.8 Stepping down: three situations
"A higher term makes the candidate step down" does **not** mean two winners compare terms. It means any
node that sees a higher term knows it's out of date.

**A. An outdated candidate.**
1. n1 and n3 both time out. n1 starts term 5, but its messages are delayed.
2. n3's timer fires again, so it starts term 6 and wins with votes from n2 and itself.
3. n1, still a term-5 candidate, gets n3's heartbeat stamped **term 6**.
4. n1 adopts term 6 and becomes a follower.

**B. Someone else won the same term.** n1 and n2 both run in term 5, and n2 wins. n2's term-5
heartbeat reaches n1, so n1 steps down (§5.2). Its vote for itself in term 5 stays recorded.

**C. A deposed leader.** Old leader n1 is partitioned. The others elect n2 in term 8. When the partition
heals, n1 sees a term-8 message and steps down. This is why a paused or partitioned old leader can't
keep acting as leader once it's back in contact.

### 4.9 The election timer
- It's a **tick counter**, not a clock. The driver sends a `Tick` event every 10 ms (virtual time in the
  simulator).
- Each follower or candidate has `electionElapsed` and `randomizedElectionTimeout`, a random value in
  `[T, 2T)` = 10..19 ticks = 100–190 ms.
- On each tick: `electionElapsed++`. When it reaches the timeout, start an election.

**Reset rule** (set the counter to 0 and draw a NEW random timeout). This happens only when the node:
1. receives a **valid heartbeat from the current leader**,
2. **grants a vote**,
3. **starts its own election**, or
4. **was leader and steps down** (its election timer wasn't running while it was leader, so it needs
   a fresh one).

**Never** on a stale or rejected message. Otherwise an old leader's delayed messages could stop the
cluster from replacing it.

**Leaders don't run an election timer.** They run a **heartbeat timer**: every 2 ticks (20 ms), send an
empty AppendEntries to everyone.

**When is a new leader chosen? Only when followers stop hearing from the leader, never on a schedule.**
While heartbeats arrive every 20 ms, followers keep resetting their 100–190 ms timers and never time out.
A healthy leader stays leader indefinitely. The quiet-cluster test confirms that leadership never changes
once a leader is elected. Elections happen when the leader crashes, is partitioned, is paused (for
example by garbage collection), or when enough heartbeats are lost or delayed.

**Why random?** If everyone used exactly 150 ms, they'd all become candidates at the same moment, split
the votes, and repeat forever. With random timeouts, one node usually fires first and wins before the
others wake up.

**Why a new random value on every reset (not once per term)?** Two nodes that timed out together once
are then unlikely to collide again. This is what etcd does, and it fits §5.2.

### 4.10 Persistence and fsync
- `write()` puts data into the **operating system's in-memory page cache**. It looks saved, but a power
  loss or machine crash wipes it.
- `fsync()` forces the cache to the **physical disk** and returns only once the data is really there.
- **fsync is an operation, not data.** What is stored is `currentTerm`, `votedFor` and log entries.
  fsync is how we make sure they're on disk **before** we tell anyone about them.

**Why it matters:** if a node replies "yes, I vote for you", crashes before the fsync, and restarts
without the vote, it can vote again in the same term. That's two leaders.

In the code:
- `Storage.sync()` is fsync. The driver always does: write ops → `sync()` → send.
- `InMemoryStorage` simulates it with a "working" copy and a "durable" copy. `sync()` copies working
  into durable, and `crash()` throws the working copy away.
- M3's file storage will call `FileChannel.force()`, Java's fsync.

**Nuance:** if only the *process* is killed (`kill -9`), the OS still holds the written data and flushes
it later. The data is lost only if the *machine* crashes or loses power. The simulator models the worst
case.

---

## 5. How the code implements it

### 5.1 The types (`raft-core`)

| Type | What it is |
|---|---|
| `NodeId(int)` | a node's identity |
| `HardState(currentTerm, votedFor)` | the persistent part of Figure 2 (excluding the log) |
| `LogEntry(index, term, payload)` | one log entry. Payload is `Noop` or `Command(Bytes)` |
| `Bytes` | an immutable byte string that compares **by content**. A record holding a raw `byte[]` compares by reference, which would silently break log comparisons. |
| `PersistentState(hardState, entries)` | what storage returns on restart. Validates that the log is contiguous from 1, terms never decrease, and no entry's term exceeds `currentTerm`. |
| `Message` (sealed) | `RequestVote`, `RequestVoteResponse`, `AppendEntries`, `AppendEntriesResponse` |
| `Event` (sealed) | `Tick`, `MessageReceived`, `ProposeCommand`, `ReadRequested` |
| `PersistOp` (sealed) | `SaveHardState`, `TruncateSuffix`, `AppendEntries`: an **ordered list**, so several Readys can share one fsync (group commit, M6) |
| `ClientNotice` (sealed) | proposal accepted/rejected, read ready/rejected (M2/M4) |
| `Ready` | the effects of one step, executed in order: persist → messages → toApply → notices |
| `SoftState(role, term, leader)` | the volatile observable state, emitted only when it changes |
| `RaftConfig` | self, members (3 or 5), election timeout ticks, heartbeat ticks. Validates `election > 2 × heartbeat`. |
| `RaftCore` | interface: `step(Event) → Ready`, `status()`, `log()` |

### 5.2 `RoleState`: one object per role
```java
sealed interface RoleState {
    record Follower(Optional<NodeId> leader)  implements RoleState {}
    record Candidate(Set<NodeId> votes)       implements RoleState {}
    record Leader()                           implements RoleState {}  // M2 adds per-peer progress
}
```
Changing role **replaces the whole object**, so a new leader can't inherit stale votes, and a follower
can't keep stale leader-only fields. The rejected alternative (one class with a role enum and all fields
side by side) needs manual resets on every transition, and forgetting one is a classic Raft bug.

### 5.3 `RaftNodeCore`: the rules
| Method | Rule |
|---|---|
| `tickElection` | count ticks; when the timeout is reached, `startElection` |
| `tickHeartbeat` | leader: every `heartbeatIntervalTicks`, broadcast heartbeats |
| `resetElectionTimer` | counter = 0, new random timeout in `[T, 2T)` |
| `startElection` | term + 1, vote for self, become candidate, reset timer, send RequestVote |
| `becomeLeader` | become leader, send heartbeats immediately |
| `onMessage` | validates `to == self` and the sender is a member; applies the term rule; dispatches |
| `stepDownToHigherTerm` | adopt the term, clear the vote, become follower; only a former leader gets a fresh timer |
| `onRequestVote` | the three voting rules; persist the vote; reset the timer only when granting |
| `onRequestVoteResponse` | only as candidate, only for the current term, only "yes"; add to the set; check majority |
| `onAppendEntries` | stale term → reject, no timer reset. Same term: candidate steps down; a follower records the leader; the timer resets; the prevLog check runs |
| `drainReady` | builds the `Ready`, including `SaveHardState` **only if** the term or vote changed in this step |

**Built-in safety alarms:** if a leader receives AppendEntries from another node in its own term, or a
follower sees two different leaders in one term, the core throws `IllegalStateException("Election Safety
violated ...")`. It fails loudly instead of continuing in a broken state.

### 5.4 `NodeDriver` (`raft-node`)
```java
Ready r = core.step(event);
if (r.mustSync()) { for (op : r.persist()) persist(op); storage.sync(); }  // a failure here: halt
for (m : r.messages()) transport.send(m);
```
- If `sync()` throws a `StorageException`, the driver marks itself **halted**, sends nothing, and every
  later `handle()` throws `NodeHaltedException`. The node must be restarted from disk.
- `NodeDriver.recover(config, storage, transport, rng)` builds a node from whatever is durable, which
  covers both a fresh start and crash recovery.
- It's synchronous. The real multi-threaded event loop comes with gRPC in M5.

---

## 6. The simulator

`raft-sim/.../Simulation.java` is a **discrete-event simulation**:
- **Virtual time:** a priority queue of events ordered by `(time, sequence number)`. The sequence number
  breaks ties deterministically. No real sleeping happens, so a 13-second scenario takes milliseconds.
- **Real code under test:** each node runs the real `NodeDriver` over an `InMemoryStorage`, so the
  driver's persist-then-send order is actually tested.
- **Seeds:** one seed is split into independent random streams for the network, the faults and the
  nodes. **Same seed means the identical run**, which is checked by comparing a hash over every event.

**One simulated run, as a loop:**

```mermaid
flowchart LR
    Q[("event queue<br/>ordered by (time, seq)")] -->|"pop the earliest"| E{"what kind<br/>of event?"}
    E -->|"tick / message arrives"| D["NodeDriver.handle"]
    E -->|"fault"| F["partition, heal,<br/>crash, restart, pause"]
    D --> C["RaftNodeCore.step<br/>returns a Ready"]
    C --> S[("InMemoryStorage<br/>persist + fsync")]
    C --> N["simulated network<br/>delay, drop, duplicate"]
    N -->|"schedule delivery<br/>at a later time"| Q
    F -->|"schedule restart, next fault"| Q
    D --> K["invariant checkers<br/>(after every event)"]
    K -->|"violation"| X[["FAIL: print seed,<br/>replay command, last 300 events"]]
```

### Network model (`NetworkConfig.chaotic()`)
| Behaviour | Value |
|---|---|
| normal delay | uniform 1–10 ms (different delays reorder messages naturally) |
| long delay | 1% of messages are delayed 10–50× (up to 500 ms), which delivers very stale messages from old terms |
| drop | 5% |
| duplicate | 2% |
| partitions | **directed** links, so one-way partitions are possible |

### Fault schedule (`FaultConfig.chaos()`)
Every 100–600 ms during the 10-second chaos phase, one random fault is injected:
- **symmetric partition:** split the nodes into two groups that can't talk;
- **one-way partition:** block 1–2 directed links (A can send to B, but B can't send to A);
- **heal:** remove all link blocks;
- **crash:** power loss (unsynced data lost); restart after 100–2,000 ms;
- **pause:** freeze a node for 100–800 ms, like a long garbage-collection pause. Messages to it queue up
  and are delivered when it resumes, and it gets no ticks while frozen.

Then a 3-second **quiet phase**: links healed, all nodes up (network loss and delay continue). The
**liveness check** requires a current-term leader within the last 1 second of the run.

### Commands
```
./gradlew build                                  # everything (300 seeds per chaos test)
./gradlew :raft-sim:test -Psim.seeds=5000        # the milestone gate
./gradlew :raft-sim:test -Psim.seed=1234         # replay one seed
```
A failing run prints its **seed**, the **replay command**, the config and the **last 300 events**.

---

## 7. Invariant checkers

Both run after **every** event, on every node, after the fsync.

### `ElectionSafetyChecker`: invariant 1
- Keeps a map `term → leader` for the **whole run**.
- If a second, different node is ever leader of a term already in the map, it fails.
- It remembers history, not just current leaders, because the first leader may have stepped down long
  ago (see seed 9 in section 8).

### `VoteDurabilityChecker`: the precondition of invariant 1
A detector for **forgotten promises**. For each node it remembers the last `(currentTerm, votedFor)` it
saw, and fails if:
1. **the term goes backwards**, or
2. **the vote changes within the same term** (including back to "no vote").

| Before → After | Allowed? |
|---|---|
| term 5, no vote → term 5, voted n2 | ✅ first vote in the term |
| term 5, voted n2 → term 5, voted n2 | ✅ unchanged |
| term 5, voted n2 → term 6, no vote | ✅ new term, so a fresh vote |
| term 5, voted n2 → term 5, **voted n3** | ❌ voted twice |
| term 5, voted n2 → term 5, **no vote** | ❌ forgot the vote |
| term 5 → **term 4** | ❌ term went backwards |

A restarted node is checked as soon as it starts, so a lost vote is caught **at the first restart**,
before it causes any harm.

---

## 8. Mutation testing: proving the checkers work

A checker that never fails might just be broken. So we **break the system on purpose** and confirm the
checkers notice.

**The injected bug:** `SimConfig.withLyingDisks()` makes `InMemoryStorage.sync()` report success
**without saving anything**, like a disk with a volatile write cache. After a crash, a node comes back
with **term 0 and no vote**.

### Level 1: the cause (vote checker on)
Measured over 50 seeds: **50 of 50 caught**, on average **2.6 seconds** in (usually the first restart).
Seed 9:
```
Vote durability violated at t=2195ms: n1 term went backwards 1 -> 0
    2195ms n1   start #2 HardState[currentTerm=0, votedFor=Optional.empty]
```

### Level 2: the consequence (vote checker off)
This proves the bug really produces two leaders. It happened in **70 of 500 seeds**. Seed 9 again:

| Time | Event | Meaning |
|---|---|---|
| ~0 ms | n1 wins **term 1** | checker records `term 1 → n1` |
| 9,619 ms | n1 paused | n1 is at term 28 but frozen and can't tell anyone |
| 9,673 ms | `n2 start #4 HardState[currentTerm=0, votedFor=empty]` | n2's disk lied, so its terms and votes are gone |
| 9,835 ms | `n3 start #2 HardState[currentTerm=0, ...]` | n3's too |
| 9,929 ms | `n3 -> CANDIDATE term=1` | 0 + 1 = 1, so n3 **reuses term 1** |
| 9,944 ms | n2 votes for n3 in term 1 | n2 has forgotten it already voted in term 1 |
| 9,948 ms | n3 has 2/3 → `LEADER term=1` | **"Election Safety violated: term 1 has leaders n1 and n3"** |

- **Why it's a real bug:** two leaders in one term, each backed by a majority, means some node voted
  twice. In M2, two same-term leaders could write different entries at the same index with the same
  term, which breaks Log Matching, and nodes would diverge.
- **Why history matters:** at 9,948 ms, n1 hadn't been term 1's leader for about 10 seconds. A checker
  that only compared *current* leaders would see a single leader and pass.
- **Why the core's own alarm didn't fire:** no single node heard from both leaders.

### Why both checkers
| | Catches | Seeds failing |
|---|---|---|
| vote checker | the cause, early, at the first restart | 50/50 |
| Election Safety checker | the consequence, rarely and late | 70/500 |

**No false alarms with correct disks:** both checkers look only after the fsync, and `crash()` keeps the
durable copy, so a correctly restarted node comes back with exactly its last term and vote. Hence
10,000 clean runs (5,000 seeds × 2 cluster sizes) with zero violations.

`MutationSanityTest` asserts both levels.

---

## 9. Tests written

Tests were written **before** the implementation.

| File | Covers |
|---|---|
| `ElectionTimerTest` | election fires within `[T, 2T)` (jqwik property over random seeds); starting an election persists term and self-vote before RequestVote; split vote leads to term + 1; idle ticks emit nothing; same seed gives identical Readys |
| `RequestVoteTest` | stale term rejected; vote once per term; duplicate request re-granted without re-persisting; the 3 log-comparison cases; higher term adopted even when the vote is refused; timer reset only on a grant; recovered vote honoured; leader refuses votes in its own term |
| `CandidateTest` | majority leads to leader plus immediate heartbeats; duplicate vote counted once; vote from an earlier term ignored; higher term causes step-down; same-term AppendEntries causes step-down while keeping the vote |
| `LeaderAndFollowerTest` | heartbeat schedule; leader steps down on a higher term with a fresh timer; heartbeat resets a follower's timer; stale heartbeat doesn't; stale responses ignored; two leaders in one term throws; wrong destination throws; proposals throw until M2 |
| `RaftConfigTest`, `PersistentStateTest`, `BytesTest`, `ReadyTest` | value-type validation |
| `InMemoryStorageTest` | synced data survives a crash, unsynced data doesn't, failed sync, lying fsync |
| `NodeDriverTest` | the order is exactly saveHardState → sync → send; a failed sync sends nothing and halts |
| `ElectionSafetyCheckerTest`, `VoteDurabilityCheckerTest` | the checkers themselves |
| `SimulationDeterminismTest` | same seed gives an equal result, including the event hash |
| `QuietClusterElectionTest` | reliable network: leader within 1 s, never changes afterwards |
| `ElectionChaosTest` | **the M1 gate** |
| `MutationSanityTest` | lying disks are caught at both levels |

69 tests in total.

---

## 10. Results

| Run | Result |
|---|---|
| Chaos gate, 3 nodes, 5,000 seeds | 0 violations: 40,705 elections, ~56k partitions, ~28k crashes, ~26k pauses, highest term 58 |
| Chaos gate, 5 nodes, 5,000 seeds | 0 violations: 41,944 elections, highest term 69 |
| Runtime of the gate | ~18 s for both cluster sizes together |
| Quiet cluster | every seed: leader within 1 s, never changed afterwards |
| Liveness after heal | every chaos run |
| Mutation (lying disks) | vote checker 50/50; two-leader outcome 70/500 |

**Why terms reach 58–69:** there is no PreVote yet (M5). A node returning from a partition with a higher
term forces the current leader to step down.

---

## 11. Shortcuts taken and what M2 must fix

All are marked `// SHORTCUT:` in the code and listed in `DEVIATIONS.md`. The full checklist is in
`MILESTONES.md`.

| # | Shortcut | Why acceptable in M1 |
|---|---|---|
| P1 | heartbeats always send `prevLogIndex = 0` and no entries | valid under Figure 2 (index 0 always matches), but nothing is replicated |
| P2 | a new leader doesn't append a no-op entry (§8) | nothing commits in M1 |
| P3 | proposals, reads and non-empty AppendEntries **throw** | fail loudly instead of being silently ignored |
| — | the driver throws if asked to apply entries | the state machine arrives in M2 |

M2 also adds checkers for **Log Matching, Leader Completeness, State Machine Safety and Leader
Append-Only**, each as its own class, plus mutations that must be caught (skipping the log up-to-date
check; committing old-term entries, the Figure 8 bug).

---

## 12. Study questions (with answers)

Try each one before reading the answer.

**Q1. In `stepDownToHigherTerm`, why does only a former leader get a fresh election timer? What goes
wrong if every higher-term message reset a follower's timer?**
<details><summary>Answer</summary>

A leader doesn't run an election timer, so when it becomes a follower it must start one, and it starts
from 0. A follower or candidate already has a running timer, and a higher term alone is **not** proof
that a live leader exists.

If higher-term messages reset timers, imagine a node with a stale log. It keeps timing out and sending
RequestVote with ever-higher terms, and it can never win, because the log check makes everyone refuse
it. Each request would reset everyone else's timer, so nobody else would ever time out and run an
election. The cluster would stay leaderless for as long as the loser keeps trying. That's a **liveness**
failure.
</details>

**Q2. With lying disks, trace a failing seed by hand: find the node that voted twice and the crash that
made it forget.**
<details><summary>Hint</summary>

Run seed 9 (section 8). At 9,944 ms n2 votes for n3 in term 1. Find who voted for n1 in term 1 at the
start of the run. The 300-event trace window is too short to show it, so temporarily raise
`new Trace(300)` in `Simulation.java`. Then find the crash/restart after which that node came back
with `currentTerm=0`.
</details>
<details><summary>Answer</summary>

**The node that voted twice is n2.** With 3 nodes a leader needs 2 votes. Near t=0, n1 won term 1 with
its own vote plus **n2's**. n3 can't have been that second vote, because at 9,929 ms n3 runs for term
1 itself.

**The crash that made it forget** is the one before n2's restart at **9,673 ms** (`n2 start #4
HardState[currentTerm=0, votedFor=empty]`). With a lying disk, `sync()` saved nothing, so n2 came back
believing it had never voted in any term.

**The double vote:** at 9,944 ms, n3 asks for votes in term 1 (0 + 1, because its term was lost too).
n2 sees no vote recorded for term 1 and grants it. n2 has now voted for **n1 and n3 in the same term**,
so term 1 has two majorities and two leaders.

With the vote checker on, this is caught much earlier: at n2's *first* restart, as "term went backwards
1 → 0", before the second vote ever happens. That's the point of checking the cause, not only the
consequence.

*These times come from the M1 run of seed 9 (section 8). Later milestones changed the code (WAL,
PreVote), so replaying seed 9 today gives a different run.*
</details>

**Q3. Why does the Election Safety checker keep every term's leader for the whole run? Give a schedule
that a "current leaders only" checker would miss.**
<details><summary>Answer</summary>

Seed 9: n1 led term 1 near t=0, and by 9,948 ms it was a paused node at term 28. n3 then became leader
of term 1. At that moment only one node calls itself leader, so a current-only checker passes. The
violation exists only in history.
</details>

**Q4. Why do randomized timeouts affect only liveness, never safety? Check that nothing in
`RaftNodeCore`'s safety logic reads `electionElapsed`.**
<details><summary>Answer</summary>

The safety argument uses only: votes are once per term, votes are durable, and majorities overlap.
Timeouts only decide **when** an election starts. Bad timing can cause more elections (more terms) or a
period with no leader, but each term still has at most one leader.

In the code, `electionElapsed` and `randomizedElectionTimeout` are read only in `tickElection` (to
decide whether to start an election) and written only in `resetElectionTimer`. The vote-granting and
leader-decision code never reads them (verify with
`grep -n electionElapsed raft-core/src/main/java/com/projects/raftkv/core/RaftNodeCore.java`).
</details>

**Q5 (from setup). Why does `ProposalAccepted(index, term)` not mean "committed"?**
<details><summary>Answer</summary>

The leader may crash before replicating the entry. A new leader can then overwrite that index with a
different entry (Figure 8, §5.4.2). So at apply time the driver must check that the entry at `index`
still has `term`. If it doesn't, the proposal was lost and the client must retry. Client sessions (M4)
make that retry safe.
</details>

**Q6. Why isn't `commitIndex` in `HardState`?**
<details><summary>Answer</summary>

Figure 2 marks it as volatile. After a restart a node starts at 0 and learns the real commit index from
the leader's next AppendEntries (`leaderCommit`). It loses nothing that matters, because committed
entries are on a majority's disks, and it re-applies them, so the state machine is rebuilt
deterministically (or restored from a snapshot from M3 on).
</details>

---

## 13. Glossary

| Term | Meaning |
|---|---|
| **term** | a monotonically increasing election number; a logical clock |
| **quorum / majority** | ⌊n/2⌋ + 1 nodes: 2 of 3, 3 of 5 |
| **heartbeat** | an empty AppendEntries sent by the leader to suppress elections |
| **election timeout** | how long a follower waits without leader contact before running; random in [T, 2T) |
| **split vote** | no candidate reaches a majority; a new election follows in term + 1 |
| **hard state** | `currentTerm` + `votedFor`: must survive crashes |
| **soft state** | role, leader, term as observed now; volatile |
| **fsync** | the OS call that forces written data onto the physical disk |
| **fail-stop** | on an unrecoverable error, stop completely rather than continue in an unknown state |
| **Ready** | the list of effects one core step produces; executed in a fixed order |
| **deterministic simulation** | virtual time + seeded randomness: the same seed gives the same run |
| **invariant** | a property that must hold in every reachable state |
| **mutation test** | deliberately break the system to prove the tests can detect it |
| **liveness vs. safety** | liveness = something good eventually happens (a leader gets elected); safety = nothing bad ever happens (never two leaders). Raft's safety never depends on timing. |

---

# M2: Log Replication

**Status:** done (gate passed 2026-11-22, accepted 2026-11-23). Invariants 1–5 held over 5,000 chaos
seeds each on 3-node and 5-node clusters, with clients proposing commands the whole time. Every
deliberately broken rule was caught.

## Contents
0. [Words you need first](#m2-0-words)
1. [What M2 adds, in one picture](#m2-1-what-m2-adds-in-one-picture)
2. [The decisions you approved (M2-A to M2-E)](#m2-2-the-decisions-you-approved)
3. [The four new invariants and why Raft guarantees them](#m2-3-the-four-new-invariants)
4. [The follower side: AppendEntries receiver](#m2-4-the-follower-side)
5. [The leader side: nextIndex, matchIndex, commit](#m2-5-the-leader-side)
6. [Figure 8: why a leader can't commit old entries by counting](#m2-6-figure-8)
7. [Fast log backup](#m2-7-fast-log-backup)
8. [The apply path: state machine, codec, driver](#m2-8-the-apply-path)
9. [Simulator changes: clients, log tracking, checkers](#m2-9-simulator-changes)
10. [Mutation testing in M2](#m2-10-mutation-testing-in-m2)
11. [Tests written](#m2-11-tests-written)
12. [Results](#m2-12-results)
13. [Shortcuts and what is left for later](#m2-13-shortcuts-and-what-is-left)
14. [Study questions (with answers)](#m2-14-study-questions)
15. [Glossary additions](#m2-15-glossary-additions)

---

<a id="m2-0-words"></a>
## 0. Words you need first

| Term | Meaning |
|---|---|
| **command** | one client request that changes data, e.g. `PUT x=5` |
| **state machine** | the thing the commands act on: here a key-value map. Given the same commands in the same order, every copy ends in the same state, so it must be **deterministic** (no clocks, no randomness) |
| **state machine replication** | the core idea of Raft: agree on one ordered list of commands (the log), and let every node apply that list to its own copy |
| **log** | a numbered list of entries, the same order on every node once agreed |
| **log entry** | one slot in the log: its **index** (position 1, 2, 3…), its **term** (the term of the leader that created it) and its **payload** (a command, or a no-op) |
| **append** | add entries to the end of a log |
| **AppendEntries** | the message the leader uses to send entries to a follower (also used empty, as a heartbeat) |
| **proposal** | a client command handed to the leader, which appends it to its log |
| **replicate** | copy an entry from the leader's log to the followers' logs |
| **committed** | an entry stored on a majority, in a way no future leader can undo. Only then may it be applied |
| **apply** | run a committed command on the state machine and produce its result |
| **commitIndex** | the highest index a node knows is committed |
| **lastApplied** | the highest index a node has applied to its state machine (always ≤ commitIndex) |
| **nextIndex** | per follower, on the leader: the index of the next entry to send |
| **matchIndex** | per follower, on the leader: the highest index known to be identical on that follower |
| **consistency check** | AppendEntries carries `prevLogIndex` and `prevLogTerm`, the entry just before the new ones. The follower accepts only if it has that same entry; otherwise it rejects and the leader backs up |
| **conflict** | the follower has an entry at the same index but with a different term. That entry was never committed, so the follower deletes it and everything after it (**truncate**) |
| **Log Matching** | invariant 3: if two logs have an entry with the same index and term, the logs are identical up to that index |
| **Leader Append-Only** | invariant 2: a leader never deletes or overwrites its own entries, it only appends |
| **Leader Completeness** | invariant 4: every committed entry is in the log of every later leader |
| **State Machine Safety** | invariant 5: no two nodes ever apply different commands at the same index |
| **up-to-date check** | a node votes only for a candidate whose log is at least as up to date as its own (higher last term, or same last term and at least as long). It is what makes Leader Completeness true |
| **no-op entry** | an empty entry a new leader appends in its own term, so it can commit the older entries it inherited |
| **Figure 8** | the paper's example of why a leader must not commit an entry from an older term just by counting copies |
| **fast backup** | on a conflict, the follower tells the leader which term conflicts and where it starts, so the leader can skip a whole term at once instead of one entry per round trip |
| **codec / serialization** | turning commands into bytes and back. Ours is hand-written and **canonical**: one value has exactly one byte form |
| **CAS (compare-and-set)** | "set x to 7 only if it is currently 5". Returns whether it swapped and the old value |

### One command, start to finish: an example

```
Client: PUT x=5 → leader L (term 3)

            index:  1    2    3
leader L    log:   [1]  [3]  [3 PUT x=5]   ← appended at index 3
follower F1 log:   [1]  [3]  [3 PUT x=5]   ← AppendEntries(prevLogIndex=2, prevLogTerm=3): match → accepted
follower F2 log:   [1]  [3]                ← message lost; will get it on the next heartbeat

L's matchIndex: F1=3, F2=2. Index 3 is on L and F1 = 2 of 3 = majority, and its term is
L's own term (3), so commitIndex = 3. L applies it: x=5, and answers the client.
F1 and F2 learn commitIndex=3 on the next AppendEntries and apply it too.
```

(Numbers in brackets are entry terms.)

---

<a id="m2-1-what-m2-adds-in-one-picture"></a>
## 1. What M2 adds, in one picture

In M1 a leader got elected and then did nothing. In M2 it does the job Raft exists for: it turns client
commands into log entries, copies them to the followers, decides when an entry is **committed** (stored
on a majority, so it can never be lost or replaced), and every node applies committed entries, in index
order, to the key-value store. The goal: under all the chaos from M1, every node ends up with the same
KV data.

```
client ──Propose(cmd)──► LEADER (term 3)
                           1. append (index=8, term=3) to its own log
                           2. persist + fsync               (E1: before anything is sent)
                           3. AppendEntries(prevLogIndex=7, prevLogTerm=3, entries=[8], leaderCommit=7)
                                                                           │ to each follower
FOLLOWER                                                                   ▼
  4. "do I have entry 7 with term 3?"
       no  → reply fail + hint (the leader backs up and retries)
       yes → append 8, persist + fsync, reply success(matchIndex=8)
LEADER
  5. matchIndex[f] = max(old, 8)
  6. a majority has matchIndex ≥ 8 AND log[8].term == currentTerm  → commitIndex = 8
  7. apply entry 8 to the KV store → answer the client
  8. the next AppendEntries carries leaderCommit=8 → followers commit and apply 8 too
```

The same flow as a message diagram:

```mermaid
sequenceDiagram
    participant C as client
    participant L as leader n1 (term 3)
    participant F2 as follower n2
    participant F3 as follower n3
    C->>L: ProposeCommand(PUT k1=v1)
    Note over L: append entry 8 (term 3)<br/>persist + fsync<br/>accepted, NOT committed yet
    L->>F2: AppendEntries(prev 7/t3, [8], commit 7)
    L->>F3: AppendEntries(prev 7/t3, [8], commit 7)
    Note over F2: I have entry 7 with term 3 ✓<br/>append 8, fsync
    F2-->>L: success, matchIndex 8
    Note over L: n1 + n2 hold 8 = majority of 3<br/>entry 8 is from term 3 = current ✓<br/>commitIndex = 8 → apply → result
    L-->>C: Committed (result: previous value)
    F3-->>L: success, matchIndex 8 (late: commit already happened)
    L->>F2: heartbeat (commit 8)
    L->>F3: heartbeat (commit 8)
    Note over F2,F3: commitIndex = 8 → apply entry 8
```

**Where the indexes sit**, for a 3-node cluster in the middle of replication:

```
index:          1     2     3     4     5     6     7     8
leader n1     [t1]  [t1]  [t2]  [t2]  [t3]  [t3]  [t3]  [t3]    lastIndex = 8
follower n2   [t1]  [t1]  [t2]  [t2]  [t3]  [t3]  [t3]  [t3]    matchIndex = 8, nextIndex = 9
follower n3   [t1]  [t1]  [t2]  [t2]  [t3]                      matchIndex = 5, nextIndex = 6
                                                          ▲
                              commitIndex = 8 on n1: n1 + n2 = 2 of 3 have it
              ◄──────────── applied to the KV store (lastApplied = 8) ────────────►
```

Two words you'll see everywhere:
- **commitIndex**: the highest index known to be committed. Volatile: it restarts at 0 after a crash
  and is relearned from the leader.
- **lastApplied**: the highest index applied to the state machine. Also volatile. After a restart the KV
  store is rebuilt by re-applying the log from index 1 (snapshots arrive in M3).

---

<a id="m2-2-the-decisions-you-approved"></a>
## 2. The decisions you approved (M2-A to M2-E)

They're recorded in `DESIGN.md`. In short:

| # | Decision | Why | Rejected |
|---|---|---|---|
| M2-A | The leader sends AppendEntries **on every proposal and every heartbeat**. `nextIndex` moves **only when a reply arrives**. Up to `maxEntriesPerAppend` (64) entries per message. | Simple to reason about: there's no "in flight" state to rewind. | etcd-style pipelining: fast, but much more state and many edge cases. Heartbeat-only sending: adds up to 20 ms to every commit. |
| M2-B | A **hand-written binary codec** for commands. | No dependencies, canonical (one value has exactly one byte encoding), and every byte is visible. | Protobuf now (build complexity, not guaranteed canonical); Java serialization (unsafe, fragile). |
| M2-C | **Mutation hooks**: `RaftNodeCore.withMutationsForTesting(..., Set<ProtocolMutation>)`. | Each bug is one clearly marked `if` at the exact rule it breaks. | Subclass overrides (non-final classes, lint errors); PIT (slow, untargeted). |
| M2-D | **Open-loop simulated clients**: send every 20–100 ms, follow leader hints, never retry. | M2 checks that replicas agree. Checking what clients see is M4's job. | Retrying clients: without M4's dedup, a retry can execute a command twice. |
| M2-E | The **driver** matches proposals to results: it remembers `index → (proposalId, term)` and resolves the proposal when that index is applied. | The core stays pure, and the overwritten-proposal case is handled exactly. | Having the core track client futures. |

---

<a id="m2-3-the-four-new-invariants"></a>
## 3. The four new invariants and why Raft guarantees them

Invariant 1 (Election Safety) is from M1. M2 adds four more (Figure 3 of the paper):

| # | Invariant | In plain words | Why it holds |
|---|---|---|---|
| 2 | **Leader Append-Only** | A leader never deletes or overwrites entries in its own log. | The code gives leaders no path to truncate: they only call `appendAsLeader` (`RaftNodeCore.java:228`). Only followers truncate. |
| 3 | **Log Matching** | If two logs have an entry with the same index **and** term, the logs are identical up to that index. | (a) A leader creates at most one entry per index in its term, and terms are unique per leader (Election Safety). (b) The **consistency check**: a follower accepts entries only if its entry at `prevLogIndex` has `prevLogTerm`. By induction, accepting entry 8 means entries 1–7 already matched. |
| 4 | **Leader Completeness** | A committed entry is in the log of **every** future leader. | Committed means it's on a majority. Winning an election needs votes from a majority. The two majorities overlap in at least one node, and that node only votes for a candidate whose log is at least as up to date (§5.4.1, the M1 election restriction). This argument only works because of the Figure 8 commit rule (section 6). |
| 5 | **State Machine Safety** | No two nodes ever apply different entries at the same index. | Nodes apply only committed entries, in order. By 4, every later leader has the same committed prefix, and by 3 it copies that prefix exactly to everyone. |

Why does invariant 4 need the election restriction from M1? Without it, a node with an old, short log
could be elected and would then overwrite committed entries everywhere. The mutation test in section 10
shows exactly this happening when the check is removed: 97 of 100 seeds broke.

---

<a id="m2-4-the-follower-side"></a>
## 4. The follower side: AppendEntries receiver

Code: `onAppendEntries` (`RaftNodeCore.java:302`) and `mergeEntries` (`RaftNodeCore.java:350`).
Figure 2 lists five receiver steps:

1. **Reply false if `term < currentTerm`.** The sender is a stale leader. No timer reset: that's not
   valid leader contact (same as M1).
2. **Reply false if the log has no entry at `prevLogIndex` with term `prevLogTerm`.** This is the
   consistency check. A rejection still counts as leader contact (the timer resets and the follower
   learns the leader), because the sender really is the current leader.
3. **If an existing entry conflicts with a new one (same index, different term), delete it and
   everything after it.**
4. **Append any new entries not already in the log.**
5. **If `leaderCommit > commitIndex`, set `commitIndex = min(leaderCommit, index of last new entry)`.**

The whole receiver as a decision diagram:

```mermaid
flowchart TD
    A["AppendEntries arrives<br/>(term, prevLogIndex, prevLogTerm, entries, leaderCommit)"] --> B{"term < currentTerm?"}
    B -->|"yes"| R1["reply FAIL<br/>stale leader: timer NOT reset"]
    B -->|"no"| C["the sender is the current leader:<br/>become follower, remember it,<br/>reset election timer"]
    C --> D{"entry at prevLogIndex<br/>with term prevLogTerm?"}
    D -->|"no: my log is too short"| R2["reply FAIL<br/>hint: conflictTerm 0,<br/>conflictIndex = lastIndex + 1"]
    D -->|"no: different term there"| R3["reply FAIL<br/>hint: that term and the<br/>first index I hold with it"]
    D -->|"yes"| E{"next incoming entry:<br/>what do I have at its index?"}
    E -->|"same term: already have it"| G["skip it, write nothing"]
    G --> E
    E -->|"nothing: beyond my log"| H["append it and the rest"]
    E -->|"different term: real conflict"| I["delete from this index on,<br/>append it and the rest"]
    E -->|"no entries left"| J
    H --> J["commitIndex = max(commitIndex,<br/>min(leaderCommit, prevLogIndex + len(entries)))"]
    I --> J
    J --> R4["reply SUCCESS<br/>matchIndex = prevLogIndex + len(entries)"]
```

### Rule 3's trap: truncate only on a real conflict
A naive implementation does "delete everything after `prevLogIndex`, then append the message's entries".
That's wrong, because messages can arrive **reordered**. Example:

```
follower log:       [1:t1, 2:t3, 3:t3, 4:t3]        (entries 2-4 arrived in one message)
a late, OLD message: prevLogIndex=1, entries=[2:t3]  (sent earlier, delayed by the network)

naive:   delete 2..4, append 2   →  [1:t1, 2:t3]       entries 3 and 4 are gone
correct: entry 2 already matches (same index, same term), nothing new → log unchanged
```

If entries 3 and 4 were already committed (the leader counted this follower's earlier ack), the naive
version just deleted committed data. As a timeline:

```mermaid
sequenceDiagram
    participant L as leader
    participant F as follower
    L->>F: AE-1: prev 1, entries [2]
    Note right of L: AE-1 gets stuck in the network
    L->>F: AE-2: prev 1, entries [2, 3, 4]
    F-->>L: success, matchIndex 4
    Note over L: entries 2-4 on a majority → committed
    Note over F: much later, the stale AE-1 finally arrives
    alt correct (§5.3): truncate only on a real conflict
        Note over F: entry 2 already matches → nothing to do<br/>log stays [1, 2, 3, 4] ✓
    else bug (TRUNCATE_ON_MATCH): replace everything after prevLogIndex
        Note over F: delete 2-4, append [2]<br/>committed entries 3 and 4 are GONE ✗
    end
```

`mergeEntries` walks the incoming entries: it skips each one that
already matches, truncates only at the **first real conflict**, and appends the rest. A duplicated
message therefore produces **no disk writes at all** (test: `duplicateAppendEntriesIsANoOp`).

This bug is one of the three mutations (`TRUNCATE_ON_MATCH`), and the simulator caught it in 96 of 100
seeds.

### Rule 5's trap: "last new entry", not "my last index"
```
follower log: [1:t1, 2:t1, 3:t2, 4:t2]    entries 3-4 are leftovers from an old leader
message:      prevLogIndex=2, entries=[], leaderCommit=4
```
The message only proves entries 1–2 match the leader. Entries 3–4 may be garbage that will be
replaced. So `commitIndex = min(4, 2 + 0) = 2`, not 4 (test:
`commitIndexIsCappedByTheLastEntryThisMessageVerified`).

### The reply
On success, the reply carries `matchIndex = prevLogIndex + entries.size()`: exactly what this message
proved, never more. On failure it carries `rejectedIndex = prevLogIndex` plus the fast-backup hint
(section 7).

### A safety net
If a conflict would ever delete an entry at or below `commitIndex`, the core throws
`IllegalStateException("State Machine Safety violated ...")` instead of doing it (test:
`conflictAtACommittedIndexIsAFatalSafetyViolation`). Correct Raft never reaches this. The gate never
hit it.

---

<a id="m2-5-the-leader-side"></a>
## 5. The leader side: nextIndex, matchIndex, commit

### Per-follower progress
`RoleState.Leader` now holds a `Progress(nextIndex, matchIndex)` for each peer (`Progress.java`):
- **nextIndex**: the next entry to send. It's optimistic and may be too high.
- **matchIndex**: the highest index *known* to match. It's pessimistic and only grows.
- Invariant: `matchIndex < nextIndex`.

Because changing role replaces the whole `RoleState` object (from M1), a new term always starts with
fresh progress. Nothing leaks from an old term.

### On election (`becomeLeader`, `RaftNodeCore.java:188`)
1. `nextIndex = lastIndex + 1`, `matchIndex = 0` for every peer (Figure 2).
2. Append a **no-op** entry in the new term (§8). This removed shortcut P2; section 6 explains why it
   matters.
3. Send it immediately. The first AppendEntries has `prevLogIndex` = the old last index and
   `entries = [no-op]`.

### On a proposal (`onPropose`, `RaftNodeCore.java:217`)
- **Leader:** append `Command(bytes)` at `lastIndex + 1` in `currentTerm`, emit
  `ProposalAccepted(proposalId, index, term)` (accepted is not committed!), and broadcast.
- **Not leader:** emit `ProposalRejected(proposalId, leaderHint)`. The client redirects. We reject
  instead of forwarding, because your brief puts redirection in the client (M4).

### Sending (`sendAppend`, `RaftNodeCore.java:472`)
```
prevLogIndex = nextIndex - 1
prevLogTerm  = log.termAt(prevLogIndex)
entries      = up to 64 entries starting at nextIndex     (none = a heartbeat)
leaderCommit = commitIndex
```
This replaced shortcut P1 (M1 always sent `prevLogIndex = 0`).

### Replies (`onAppendEntriesResponse`, `RaftNodeCore.java:402`)
Replies can be **duplicated, delayed and reordered**, so every update is written to be harmless if
applied twice or late:

| Reply | Action | Why it's safe |
|---|---|---|
| success(m) | `matchIndex = max(old, m)`, `nextIndex = max(old, m + 1)` | An old ack (smaller m) changes nothing. matchIndex never moves backwards (test: `reorderedAcksNeverMoveMatchIndexBackwards`). |
| success that raised matchIndex | if the follower still lacks entries, send the next batch right away | It catches up quickly without waiting for a heartbeat. A duplicate ack doesn't raise matchIndex, so it can't trigger a message storm. |
| failure with `rejectedIndex == nextIndex - 1` | back nextIndex up (section 7) and re-probe immediately | It answers our **latest** probe. |
| failure with any other `rejectedIndex` | ignore | A delayed answer to an older probe. Acting on it would move nextIndex backwards for no reason (test: `staleRejectionIsIgnored`). |
| any reply with `term != currentTerm` | ignore (a higher term already made us step down in `onMessage`) | Same rule as M1. |

The reply handling as a decision diagram:

```mermaid
flowchart TD
    A["AppendEntriesResponse from follower f"] --> B{"still leader,<br/>reply from my term?"}
    B -->|"no"| X["ignore"]
    B -->|"yes"| C{"success?"}
    C -->|"yes"| D{"reply.matchIndex ><br/>matchIndex[f]?"}
    D -->|"no: old or duplicate ack"| X
    D -->|"yes"| E["matchIndex[f] = reply.matchIndex<br/>nextIndex[f] = matchIndex[f] + 1"]
    E --> F["try to advance commitIndex<br/>(Figure 8 rule)"]
    F --> G{"f still missing entries?"}
    G -->|"yes"| H["send the next batch now"]
    G -->|"no"| Y["done"]
    C -->|"no"| I{"rejectedIndex == nextIndex[f] - 1?<br/>(answers my latest probe)"}
    I -->|"no: answers an old probe"| X
    I -->|"yes"| J["back nextIndex[f] up using the hint,<br/>clamped to [matchIndex+1, nextIndex-1]"]
    J --> K["re-probe now"]
```

### Commit (`maybeAdvanceCommit`, `RaftNodeCore.java:448`)
Find the largest N with:
1. a majority with `matchIndex ≥ N`, counting the leader itself, and
2. **`log[N].term == currentTerm`**.

The leader counts itself as soon as it has appended. That's safe because of E1: its own fsync happens
before any AppendEntries is sent, so before any ack can come back. Rule 2 is the Figure 8 rule. Once N
commits, every entry before it commits too, including entries from older terms.

Counting, on a 5-node example (leader n1 in term 4, majority = 3):

```
index:               1     2     3     4
entry term:         t1    t2    t4    t4
n1 (leader)          ●     ●     ●     ●     the leader always counts itself
n2  matchIndex = 4   ●     ●     ●     ●
n3  matchIndex = 2   ●     ●
n4  matchIndex = 3   ●     ●     ●
n5  matchIndex = 0
replicas:            4     4     3     2
                                 ▲
   try N = 4: only 2 replicas                          → no
   try N = 3: 3 replicas AND entry 3 is from term 4     → commitIndex = 3
   (indexes 1 and 2 commit together with 3, even though index 2 is from term 2)
```

### Apply
`drainReady` (`RaftNodeCore.java:505`) puts the entries `(lastApplied, commitIndex]` into
`Ready.toApply`, exactly once and in order, and sets `lastApplied = commitIndex`.

---

<a id="m2-6-figure-8"></a>
## 6. Figure 8: why a leader can't commit old entries by counting

This is the most subtle rule in Raft. The paper's Figure 8, with 5 servers:

```
Each row is a server's log; each number is the TERM of the entry at that index. ★ = current leader.

          (a)           (b)           (c)             (d) if S1 crashes    (e) instead: S1 first
        idx 1 2       idx 1 2       idx 1 2 3       idx 1 2 3             replicates its term-4 entry
  S1 ★      1 2   S1      1 2   S1 ★    1 2 4   S1      1 3           S1 ★    1 2 4
  S2        1 2   S2      1 2   S2      1 2     S2      1 3           S2      1 2 4
  S3        1     S3      1     S3      1 2     S3      1 3           S3      1 2 4
  S4        1     S4      1     S4      1       S4      1 3           S4      1
  S5        1     S5 ★    1 3   S5      1 3     S5 ★    1 3           S5      1 3
                                         ▲                ▲                        ▲
                     index 2 (term 2) is on       S5 wins term 5 and     index 3 (term 4) on a
                     S1, S2, S3 = a majority...   OVERWRITES index 2     majority: S5 can no longer
                     but NOT safe to commit       everywhere             win, index 2 is now safe
```

Step by step:

```
(a) S1 leads term 2, writes index 2 (term 2) to S1 and S2 only, then crashes.
(b) S5 leads term 3 (votes from S3, S4, itself), writes index 2 (term 3) to itself only, crashes.
(c) S1 leads term 4 again and copies its old index 2 (term 2) to S3.
    Now index 2 (term 2) is on S1, S2, S3: a MAJORITY.
    Is it committed? If S1 says yes and applies it...
(d) S1 crashes. S5 can still win term 5: its last term is 3, which beats S2/S3/S4 (last term 2),
    so S2, S3 and S4 vote for it. S5 then overwrites index 2 everywhere with its term-3 entry.
    The "committed" entry is gone. State Machine Safety is broken.
(e) The fix: S1 may only count replicas for entries of ITS OWN term (4). Once index 3 (term 4) is on
    a majority, S5 can't win any more (its last term 3 < 4), so index 2 is safe and commits with it.
```

The test `Figure8Test` replays (c)–(e) on real cores: S1 gets acks for index 2 from S2 and S3 and still
has `commitIndex = 0`. After acks for index 3 (its term-4 no-op) it jumps to 3, and entries 1–3 are
applied together. Two more tests show S5's vote outcome in (d) and (e).

**Why the no-op matters.** Without a no-op, a new leader whose clients send nothing would never have a
current-term entry, so it could never commit the entries it inherited. Clients waiting on them would
hang. The no-op gives every new leader a current-term entry immediately.

**Why the mutation is rarely caught at batch size 64.** In our implementation, the new leader's first
AppendEntries carries the old entries **and** the no-op together, so a follower that receives the old
entry also receives the no-op, and the leader commits both legitimately. The dangerous window (old
entry on a majority, no-op not yet) almost never opens: 0 catches in 200 seeds. With one entry per
message the window opens and the checker catches it (11 in 1,000 seeds). A real example, seed 865:

```
Leader Completeness violated at t=3660ms: n1 is leader of term 18 but its log (last index 21) does not
contain every entry committed in earlier terms, up to index 8
```

An entry at index 8 was "committed" by counting in an earlier term, and n1 still legally won term 18
without it, exactly as S5 does in (d).

---

<a id="m2-7-fast-log-backup"></a>
## 7. Fast log backup

**The problem, measured.** The basic version backs nextIndex up by **one entry per round trip**. In
chaos runs a node can hold hundreds of stale entries, for example written while it led a minority side
of a partition. At ~10 ms per round trip, 400 entries take 4+ seconds. In the first 50-seed run, a
5-node seed failed the liveness check: n4 had applied **nothing** 3 seconds after the faults healed,
because it was still backing up one entry at a time. The basic version was *safe*: 0 failures over 500
seeds × {3, 5} with a 20-second quiet period. It was just too slow.

**The fix** (thesis §5.3, "conflictTerm/conflictIndex"). A rejection carries a hint:

| Follower's situation | Hint |
|---|---|
| its log ends before `prevLogIndex` | `conflictTerm = 0`, `conflictIndex = lastIndex + 1` |
| it has a different term T at `prevLogIndex` | `conflictTerm = T`, `conflictIndex` = the first index it holds with term T |

The leader (`backedUpNextIndex`, `RaftNodeCore.java:434`):
- `conflictTerm = 0` → `nextIndex = conflictIndex`
- it also has entries of term T → `nextIndex` = its last index of term T, plus 1
- it has no entries of term T → `nextIndex = conflictIndex` (skip the follower's whole term T)
- always clamped to `[matchIndex + 1, nextIndex - 1]`, so it makes progress and never re-probes known
  matches

**A hint can only cost time, never safety.** Whatever nextIndex the leader picks, the consistency
check still guards every append. A wrong hint just means another rejection.

**Figure 7 with hints** (`Figure7Test.fastBackupConvergesInAFewRoundTrips`). The leader's log is
`[1,1,1,4,4,5,5,6,6,6]` plus its no-op. Follower (f) holds `[1,1,1,2,2,2,3,3,3,3,3]`:

```
probe prev=10 (term 6)  → follower has term 3 at 10, its term-3 run starts at 7  → hint (3, 7)
                          leader has no term 3                                    → nextIndex = 7
probe prev=6  (term 5)  → follower has term 2 at 6, its term-2 run starts at 4   → hint (2, 4)
                          leader has no term 2                                    → nextIndex = 4
probe prev=3  (term 1)  → match → entries 4..11 appended, conflicting tail removed → done
```

That's 3 AppendEntries instead of 8 with decrement-by-one. All six Figure 7 followers converge in at
most 3.

The same exchange as a message diagram:

```mermaid
sequenceDiagram
    participant L as leader (term 8)
    participant F as follower (f)
    Note over L: terms: 1 1 1 4 4 5 5 6 6 6, no-op 8
    Note over F: terms: 1 1 1 2 2 2 3 3 3 3 3
    L->>F: probe prev 10 (term 6)
    F-->>L: FAIL, hint: term 3 starts at 7
    Note over L: I have no term-3 entries<br/>→ skip all of them: nextIndex = 7
    L->>F: probe prev 6 (term 5)
    F-->>L: FAIL, hint: term 2 starts at 4
    Note over L: no term-2 entries either → nextIndex = 4
    L->>F: probe prev 3 (term 1) + entries 4..11
    Note over F: entry 3 matches ✓<br/>conflict at 4 → delete 4..11, append leader's 4..11
    F-->>L: SUCCESS, matchIndex 11
```

```
round trips to repair follower (f):
  decrement by one   ████████  8
  fast backup        ███       3     (one per conflicting term, not one per entry)
```


1. LEADER (when it receives a rejection):
   "Where should I probe next?"
    - Has conflictTerm T?      -> nextIndex = (leader's last index of T) + 1
    - Lacks conflictTerm T?    -> nextIndex = conflictIndex
    - conflictTerm == 0?       -> nextIndex = conflictIndex
      (No log truncation happens here—just picking the next prevLogIndex to test!)

2. FOLLOWER (when the NEXT AppendEntries arrives):
   Step A: Does my log match at prevLogIndex with prevLogTerm?
   - NO  -> Reject again! Do NOT truncate anything.
   - YES -> Proceed to Step B.

   Step B: Walk incoming entries starting at prevLogIndex + 1:
   - Same index, same term      -> Keep existing entry (no truncation).
   - Same index, DIFFERENT term -> TRUNCATE here and everything after it,
   then append the leader's entries!
   - Index doesn't exist yet    -> Append the leader's entries.

---

<a id="m2-8-the-apply-path"></a>
## 8. The apply path: state machine, codec, driver

### `raft-statemachine`
- `StateMachine { Bytes apply(long index, Bytes command); long lastAppliedIndex(); }`. It must be
  **deterministic**: same state + same command → same result and same new state, with no clock, no
  randomness and no I/O (E1a rule 4). That's what turns "same log" into "same state".
- `KvCommand` (sealed): `Put(key, value)`, `Get(key)`, `Delete(key)`, `Cas(key, expected, newValue)`.
- `KvRequest(clientId, seq, command)`. `clientId` and `seq` are in the format **now**, but only used
  in M4 for exactly-once dedup. So M4 won't have to change the log format.
- `KvResult` (sealed): `Value(previous or current)`, `CasOutcome(swapped, previous)`,
  `Invalid(reason)`.
- `KvStateMachine`: a `TreeMap` (sorted, so iteration order depends only on contents) plus a 64-bit
  FNV-1a `stateHash()` over the sorted pairs. A malformed command returns `Invalid` instead of
  throwing: every replica must react to garbage identically.

### The codec (`KvCodec`)
```
request = version:u8(=1) clientId:i64 seq:i64 op
op      = 1 key value | 2 key | 3 key | 4 key optional newValue
string  = length:i32 utf8-bytes          optional = 0 | 1 string
```
**Canonical** means each value has exactly one encoding, and the decoder rejects everything else:
unknown tags, flag bytes other than 0/1, invalid UTF-8, truncation and trailing bytes. A jqwik property
feeds 2,000 random byte arrays to the decoder and asserts that anything it accepts re-encodes to the
*same* bytes. That property is what will let M3 compare snapshots byte for byte.

### The driver (`NodeDriver.handle`, `NodeDriver.java:73`)
It runs the full E1 order now: **persist + fsync → send → apply → notify**.

Proposal bookkeeping (M2-E):
```
ProposalAccepted(id=9, index=5, term=2)  → pending[5] = (9, term 2)
... later, entry 5 is applied:
   entry 5 has term 2  → Committed(9, index 5, result)     same index + term = our entry (Log Matching)
   entry 5 has term 4  → Lost(9, index 5)                   another leader's entry won that index
a new ProposalAccepted at index 5 while 9 is pending → Lost(9): our entry was truncated away
```
Every way a proposal can end:

```mermaid
stateDiagram-v2
    [*] --> Sent: client sends ProposeCommand
    Sent --> Rejected: node is not the leader
    Sent --> Pending: leader appends it at (index, term)
    Pending --> Committed: index applied, SAME term
    Pending --> Lost: index applied, DIFFERENT term
    Pending --> Lost: new proposal accepted at the same index
    Pending --> NoAnswer: node crashes first
    Rejected --> [*]: client retries at the hinted leader
    Committed --> [*]: client gets the KV result
    Lost --> [*]: definitely not applied, safe to retry
    NoAnswer --> [*]: unknown outcome, solved by M4 sessions
```

Why can an accepted proposal be **lost**? The leader appends it at index 5, then gets partitioned. A
new leader commits a different entry at 5. When the old leader rejoins, it truncates its index 5 and
applies the new one. `Lost` is a definite answer ("not applied, safe to retry").

```mermaid
sequenceDiagram
    participant C as client
    participant N1 as n1 (leader, term 3)
    participant N2 as n2
    participant N3 as n3
    C->>N1: ProposeCommand(X)
    Note over N1: X appended at index 7, term 3<br/>pending[7] = (X, term 3)
    Note over N1,N3: partition: n1 is cut off before X reaches anyone
    Note over N2: times out, wins term 4 with n3's vote<br/>appends its no-op at index 7 (term 4)
    N2->>N3: AppendEntries [7: t4]
    N3-->>N2: success → index 7 committed with term 4
    Note over N1,N3: partition heals
    N2->>N1: AppendEntries (term 4, [7: t4], commit 7)
    Note over N1: term 4 > 3 → step down<br/>index 7: t3 vs t4 = conflict → replace<br/>apply index 7: term 4 ≠ 3
    N1-->>C: Lost (X was never applied, safe to retry)
```

In the gate this
happened ~127,000 times per cluster size, and every one was resolved correctly.

`ProposalOutcome` is `Committed`, `Rejected` (with a leader hint) or `Lost`. A proposal on a node that
crashes gets no answer at all. That's the "unknown outcome" case that M4's retries and sessions exist
for.

---

<a id="m2-9-simulator-changes"></a>
## 9. Simulator changes: clients, log tracking, checkers

What runs inside one simulation in M2:

```mermaid
flowchart LR
    CL["3 simulated clients<br/>PUT / DEL / CAS / GET<br/>every 20-100 ms"] -->|"ProposeCommand"| ND
    subgraph NODE["each simulated node (3 or 5)"]
        ND["NodeDriver"] --> CORE["RaftNodeCore"]
        ND --> TS["TrackedStorage"] --> MEM[("InMemoryStorage<br/>loses unsynced data on crash")]
        TS -.->|"first changed index"| TR["NodeLogTracker<br/>prefix hashes"]
        ND --> SM["KvStateMachine"]
    end
    ND -->|"outcomes: Committed / Rejected / Lost"| CL
    ND -->|"Raft messages"| NET["network<br/>delay, drop, duplicate,<br/>partitions"]
    NET -->|"delivered later"| ND
    TR --> CK["7 checkers, run after EVERY event"]
    SM -->|"state hash"| CK
    CORE -->|"status: role, term,<br/>commitIndex, lastApplied"| CK
```

### Clients (`ClientWorkload`, `WorkloadConfig.standard()`)
- Three clients, each sending one command every 20–100 ms over 5 keys: Put 50%, Delete 15%, Cas 20%,
  Get 15%.
- Requests reach the target node after 1–5 ms, and are lost if it's down. This channel is reliable
  (harness note H1 in DEVIATIONS.md).
- On `Rejected(hint)` a client switches to the hinted leader. After 300 ms with no answer it picks a
  random node.
- Never retries: open loop.

### Tracking logs cheaply (`NodeLogTracker`, `TrackedStorage`)
Comparing every node's full log after every event would cost about 600 entries × 5 nodes × ~100k events
per run, far too slow for 10,000 runs. Instead:
- `TrackedStorage` wraps each node's `InMemoryStorage` and tells the tracker the first index each write
  touches. Every log change the core makes goes through a `PersistOp`, and so through storage.
- The tracker keeps a **prefix hash** per index: `hash(i) = mix(hash(i-1), term_i, payload_i)`. It
  recomputes only from the first changed index.
- Equal `hash(i)` on two nodes means identical entries 1..i (up to 64-bit collisions). So comparing
  whole prefixes costs O(1).

```
entries:        [1: t1 PUT a]       [2: t1 DEL b]       [3: t2 PUT c]
                      │                   │                   │
hashes:   0 ──► h1 = mix(0, e1) ──► h2 = mix(h1, e2) ──► h3 = mix(h2, e3)

n1 and n2 both have h3 at index 3  ⇒  entries 1, 2 and 3 are identical on both
(one number compared instead of three entries; a change anywhere below changes every hash above it)
```

`InMemoryStorage.sync()` also stopped copying the whole log on every fsync. It now replays only the
writes made since the last sync.

### The checkers (each its own class with its own failure message)

| Checker | Checks | How |
|---|---|---|
| `ElectionSafetyChecker` (M1) | invariant 1 | term → leader, over the whole history |
| `VoteDurabilityChecker` (M1) | term never decreases; vote never changes within a term | per-node last hard state |
| `LeaderAppendOnlyChecker` | invariant 2 | a node that stays leader of the same term between two observations must not have truncated or shrunk its log |
| `LogMatchingChecker` | invariant 3 | every (index, term) any node ever holds is registered with its prefix hash; any later holder must have the same hash |
| `LeaderCompletenessChecker` | invariant 4 | see below |
| `StateMachineSafetyChecker` | invariant 5 | the first entry applied at each index is recorded; every later application (any node, after any restart) must be equal |
| `ReplicaStateChecker` | end to end | two nodes at the same `lastApplied` must have the same `KvStateMachine.stateHash()`. It catches bugs in the apply path itself, which the log checkers can't see |

**How Leader Completeness is checked.** The first time any node reports index i as committed, the
checker records i's prefix hash and a **term bound**: the reporting node's `currentTerm`. Commitment
happened in that term or earlier. Then every leader of term T must hold, with the same prefix hash,
every committed index whose bound is **below** T. A match at the highest such index covers all lower
ones (prefix hash). Using "bound below T" means a *stale* leader of an older term isn't blamed for
missing entries committed later (test: `leaderCompletenessIgnoresEntriesCommittedInLaterTerms`).

```
time ─────────────────────────────────────────────────────────────────────►
  n1 leader of term 3 commits index 8      →  record: index 8, hash h8, bound = term 3
  ...
  n2 becomes leader of term 5              →  3 < 5, so n2 must hold index 8 with hash h8
                                              ✓ it does → fine
                                              ✗ missing or different → "Leader Completeness violated"
  n3, a stale leader of term 2, still      →  bound 3 is NOT below 2 → n3 is not required to have it
  thinks it leads (partitioned)
```

### Liveness, strengthened
At the end of each run, over the last 1,000 ms of the quiet period:
1. a current-term leader exists (from M1);
2. **at least one client command committed**;
3. **every node has applied everything that was committed 1,000 ms before the end**, including nodes
   that restarted and had to rebuild their KV store from index 1.

Check 3 is what exposed the slow decrement-by-one backup (section 7).

---

<a id="m2-10-mutation-testing-in-m2"></a>
## 10. Mutation testing in M2

As in M1, a checker that never fires may be checking nothing. Each mutation breaks one rule through a
single `// MUTATION (test only)` line, and `MutationSanityTest` measures what catches it:

```mermaid
flowchart LR
    M1["SKIP_UP_TO_DATE_CHECK<br/>(vote for stale logs)"] --> LC["Leader Completeness"]
    M2["COMMIT_OLD_TERM_BY_COUNT<br/>(Figure 8 bug)"] --> LC
    M3["TRUNCATE_ON_MATCH<br/>(delete matching entries)"] --> LC
    M3 --> RS["Replica state divergence"]
    M4["lying disks<br/>(fsync does nothing)"] --> VD["Vote durability"]
    M4 --> ES["Election Safety"]
    M4 --> LC
    M4 --> LM["Log Matching"]
    M4 --> SMS["State Machine Safety"]
```


| Mutation | Rule broken | Seeds | Caught by |
|---|---|---|---|
| `SKIP_UP_TO_DATE_CHECK` | vote without the §5.4.1 log check | 100 | **Leader Completeness 97** |
| `COMMIT_OLD_TERM_BY_COUNT`, batch 1 | Figure 8 | 1000 | **Leader Completeness 11** (+18 liveness misses from slow 1-entry catch-up, unrelated) |
| `COMMIT_OLD_TERM_BY_COUNT`, batch 64 | Figure 8 | 200 | 0 (the no-op rides along; section 6) |
| `TRUNCATE_ON_MATCH` | §5.3 step 3 | 100 | **Leader Completeness 49, replica state divergence 47**, `KvStateMachine` order guard 4 |
| lying disks, vote checker on (M1) | fsync durability | 50 | Vote durability 50 |
| lying disks, vote checker off | fsync durability | 300 | Leader Completeness 148, Election Safety 26, Log Matching 10, State Machine Safety 4 |
| control: no mutation, batch 1 | (none) | 100 | 0 safety violations |

What to take from it:
- **Skipping the up-to-date check** breaks Leader Completeness almost immediately. A stale node wins,
  and the next time it leads, committed entries are missing from its log.
- **Lying disks now show more than two leaders.** Every disk lies, so every node that crashes comes
  back with the empty log and term 0 it started with. Several such nodes can vote for each other (their
  logs look equally up to date), and the leader they elect is missing entries that were committed
  before. That's Leader Completeness, the most common catch.
- **The control run matters.** It proves the batch-1 configuration alone causes no safety failures, so
  the Figure 8 catches really come from the mutation.

---

<a id="m2-11-tests-written"></a>
## 11. Tests written

The build has 149 tests across modules (69 after M1).

| Test class | What it covers |
|---|---|
| `AppendEntriesFollowerTest` (core) | receiver steps 2–5: append and ack, reject beyond the log / on term mismatch (with hints), truncate only at the first real conflict, duplicates write nothing, a reordered old message never truncates, the commitIndex cap, commit never decreases, rejected-but-current counts as leader contact, the committed-entry safety net, proposal rejected with a hint |
| `LeaderReplicationTest` (core) | the no-op on election, proposal append/accept/broadcast, commit on a majority (3 and 5 nodes), matchIndex monotonic under reordering, rejection backs up and re-probes, stale rejection ignored, nextIndex ≥ matchIndex + 1, heartbeats carry missing entries in bounded batches, progressing ack sends the next batch, older-term replies ignored, the leader never truncates, four fast-backup cases |
| `Figure7Test` (core) | followers (a)–(f) converge and commit; with hints each converges in ≤ 3 AppendEntries |
| `Figure8Test` (core) | the old-term entry on a majority is not committed until the no-op is; S5's vote in (d) vs. (e); both mutation hooks really break their rule |
| `MiniCluster` (core, helper) | a lossless synchronous message pump between real cores |
| `KvCodecProperties` (statemachine, jqwik) | round-trips, canonical bytes, truncation rejected, trailing bytes and invalid UTF-8 rejected |
| `KvStateMachineTest` | put/get/delete/cas semantics, malformed input answered `Invalid`, order enforced, hash depends only on contents |
| `NodeDriverTest` (node) | E1 order persist → sync → send → apply; no-ops skipped; Committed / Lost (term mismatch) / Lost (index reused) / Rejected |
| `ReplicationCheckersTest` (sim) | each new checker accepts a legal history and rejects the illegal one; the tracker recomputes only from the changed index |
| `ChaosTest` (sim; renamed from `ElectionChaosTest`) | the gate: invariants 1–5 + liveness under chaos with clients |
| `MutationSanityTest` (sim) | section 10 |

---

<a id="m2-12-results"></a>
## 12. Results

Gate: `./gradlew :raft-sim:test -Psim.seeds=5000`, about 90 s.

| | 3 nodes | 5 nodes |
|---|---|---|
| seeds | 5,000 | 5,000 |
| violations | **0** | **0** |
| elections | 38,610 | 40,788 |
| crashes / partitions / pauses | 27,975 / 56,270 / 26,250 | 28,148 / 56,238 / 27,422 |
| client proposals | 3,242,412 | 3,243,694 |
| committed | 1,973,784 | 2,388,818 |
| lost (overwritten, answered `Lost`) | 129,136 | 125,599 |
| rejected (not leader) | 523,723 | 433,109 |
| longest log | 598 | 633 |

5-node clusters commit more, most likely because a single crashed or partitioned node never costs them
their majority (3 of 5 remain), while in a 3-node cluster it leaves no spare.

---

<a id="m2-13-shortcuts-and-what-is-left"></a>
## 13. Shortcuts and what is left for later

- P1, P2 and the M2 half of P3 are **gone**. `grep -rnE "M1 only|arrives? in M2" raft-*/src/main`
  returns nothing, and no `// SHORTCUT:` remains in the code.
- **P3 (rest):** `ReadRequested` still throws until M4 (ReadIndex). Until then a read is a
  `KvCommand.Get` that goes through the log, which is linearizable but costs a log entry.
- **H1:** client links in the simulator are reliable. Lossy client links matter only with retries and
  dedup (M4).
- **H2:** the mutation hooks live in production code, behind a test-only factory.
- **The log grows forever** until M3 snapshots, and a restarted node re-applies everything from
  index 1.

---

<a id="m2-14-study-questions"></a>
## 14. Study questions (with answers)

**Q1. A follower holds `[1:t1, 2:t2, 3:t2]`. It receives `prevLogIndex=1, prevLogTerm=1,
entries=[2:t2]`. What does it do, and what does it reply?**
<details><summary>Answer</summary>

Entry 2 already matches (same index and term), and there are no new entries, so the log is unchanged
and nothing is written to disk. Entry 3 is **not** deleted: no conflict was found. It replies success
with `matchIndex = 1 + 1 = 2`, only what this message proved, even though the follower has 3 entries.
</details>

**Q2. Why does the follower set `commitIndex = min(leaderCommit, index of last new entry)` and not
`min(leaderCommit, lastIndex)`?**
<details><summary>Answer</summary>

Entries past the last one this message verified may be stale leftovers from an older leader. They
haven't been checked against the current leader's log and may be replaced. If the leader's commitIndex
is higher, marking them committed would apply entries that are about to be overwritten: a State Machine
Safety violation.
</details>

**Q3. The leader gets success(matchIndex=4) and then a delayed success(matchIndex=2) from the same
follower. What happens? And what if a rejection arrives for `prevLogIndex=6` when nextIndex is 4?**
<details><summary>Answer</summary>

`matchIndex = max(4, 2) = 4`. The old ack changes nothing and sends nothing. The rejection answers an
older probe (`rejectedIndex 6 ≠ nextIndex − 1 = 3`), so it is ignored. Both rules exist because the
network reorders and duplicates messages.
</details>

**Q4. In Figure 8 (c), index 2 (term 2) is stored on 3 of 5 servers. Why isn't it committed?**
<details><summary>Answer</summary>

Because S5, whose last entry has term 3, can still win an election. S2, S3 and S4 have last term 2, so
S5's log counts as more up to date, and it would then overwrite index 2. "On a majority" protects an
entry only if that majority will refuse to elect anyone without it. That's guaranteed only once the
leader has a **current-term** entry on a majority. So a leader commits by counting only for
current-term entries; older ones commit indirectly.
</details>

**Q5. Why did the Figure 8 mutation go undetected at batch size 64, and what does that teach about
testing?**
<details><summary>Answer</summary>

The new leader's first AppendEntries carries the old entries *and* its no-op, so a majority acks both
at once and the commit is legitimate. The buggy rule never decides anything. Lessons: a bug can be
present but unreachable under one configuration, so mutation tests must show the checker **can** catch
it (batch size 1: 11/1000), and a control run (no mutation, same config) shows the catches come from the
bug. Real systems batch differently under load, so the rule must be right regardless.
</details>

**Q6. A client's proposal was accepted at (index 7, term 3), but the driver answers `Lost`. Explain a
concrete sequence.**
<details><summary>Answer</summary>

n1 (leader, term 3) appends the command at index 7 and emits `ProposalAccepted(7, 3)`. Before it
replicates, n1 is partitioned away. n2 wins term 4, appends its no-op at index 7, and commits it with
n3. The partition heals; n1 steps down, receives AppendEntries, finds a conflict at index 7 (term 3 vs.
4), truncates, and appends n2's entry. When index 7 is applied on n1 it has term 4, which isn't the term
the proposal was accepted at, so the driver answers `Lost`. That's a definite "not applied", so retrying
is safe.
</details>

**Q7. With fast backup, could a wrong or malicious hint corrupt a follower's log?**
<details><summary>Answer</summary>

No. The hint only chooses which `prevLogIndex` the leader probes next. Every append still passes the
consistency check: a follower appends only after its entry at `prevLogIndex` has `prevLogTerm`. A bad
hint costs extra round trips, and the clamp `[matchIndex+1, nextIndex−1]` even guarantees progress.
Safety never depends on the hint.
</details>

**Q8. Why does the simulator need `ReplicaStateChecker` when it already has State Machine Safety?**
<details><summary>Answer</summary>

State Machine Safety checks the **log entries** each node applies. A bug *after* that point (the driver
applying an entry twice, skipping one, applying out of order, or a nondeterministic state machine)
would leave the logs perfect while the KV data diverges. Comparing state hashes at equal `lastApplied`
catches that end to end. In the `TRUNCATE_ON_MATCH` mutation it was the first checker to fire in 47 of
100 seeds.
</details>

**Q9. Why does the new leader set `nextIndex = lastIndex + 1` *before* appending its no-op?**
<details><summary>Answer</summary>

Then the first AppendEntries has `prevLogIndex` = the old last index, which a caught-up follower
already has, so it carries the no-op and is accepted in a single round trip. If nextIndex pointed past
the no-op, the first probe would ask about an entry no follower has yet, and would always be rejected.
</details>

---

<a id="m2-15-glossary-additions"></a>
## 15. Glossary additions

| Term | Meaning |
|---|---|
| **committed** | stored on a majority in a way no future leader can undo; safe to apply |
| **commitIndex / lastApplied** | highest committed index / highest index applied to the state machine; both volatile |
| **nextIndex / matchIndex** | leader's per-follower guess of the next entry to send / highest index known to match |
| **consistency check** | the `prevLogIndex`/`prevLogTerm` test that makes Log Matching inductive |
| **conflict** | same index, different term; the only reason a follower deletes entries |
| **no-op entry** | an empty entry a new leader appends in its own term so it can commit inherited entries |
| **Figure 8 rule** | commit by counting replicas only for entries of the current term |
| **fast backup** | rejection hints (conflictTerm, conflictIndex) that let the leader skip a whole term per round trip |
| **canonical encoding** | each value has exactly one byte representation |
| **open-loop client** | sends on a schedule regardless of replies; never retries |
| **lost proposal** | accepted at (index, term), but a different entry was committed at that index |
| **prefix hash** | a chained hash where hash(i) covers entries 1..i; equal hashes mean equal prefixes |
| **control run** | the same experiment without the mutation, to show the mutation causes the failures |

---

# M3: Durability (WAL, crash recovery, snapshots, InstallSnapshot)

**Status:** done (gate passed and accepted 2026-11-24; see [Results](#m3-14-results)).
Every node now keeps its state in a real write-ahead log on disk, survives crashes at any point
(including in the middle of a write), compacts its log with snapshots, and brings far-behind followers
up to date with chunked InstallSnapshot. Invariants 1–6 held over 5,000 seeds each on 3- and 5-node
clusters, under the M2 chaos and under crash loops.

## Contents
0. [Words you need first](#m3-0-words)
1. [What M3 adds, in one picture](#m3-1-what-m3-adds)
2. [The decisions you approved (M3-A to M3-F)](#m3-2-decisions)
3. [Invariant 6: Durability, and what a crash really loses](#m3-3-durability)
4. [The disk model: `Disk`, `RealDisk`, `SimDisk`](#m3-4-disk)
5. [The write-ahead log](#m3-5-wal)
6. [Snapshots and log compaction](#m3-6-snapshots)
7. [Saving a snapshot atomically, and WAL checkpoints](#m3-7-atomic)
8. [Recovery: putting a node back together](#m3-8-recovery)
9. [InstallSnapshot (Figure 13)](#m3-9-installsnapshot)
10. [The driver: when to snapshot, restoring, `Unknown` outcomes](#m3-10-driver)
11. [Simulator changes: real WAL, crash mid-write, shadow model](#m3-11-simulator)
12. [Mutation testing in M3](#m3-12-mutations)
13. [Tests written](#m3-13-tests)
14. [Results](#m3-14-results)
15. [Shortcuts and what is left for later](#m3-15-shortcuts)
16. [Study questions (with answers)](#m3-16-study-questions)
17. [Glossary additions](#m3-17-glossary)

---

<a id="m3-0-words"></a>
## 0. Words you need first

| Term | Meaning |
|---|---|
| **durability** | once the cluster says "committed", the data survives crashes. Invariant 6 |
| **volatile vs persistent** | volatile state is in memory and lost on a crash (commitIndex, roles); persistent state is on disk and survives (term, vote, log, snapshot) |
| **page cache** | the operating system's in-memory copy of file data. `write()` only puts bytes here; a crash before fsync can lose them |
| **fsync** | wait until a file's bytes are on the physical disk. Slow (milliseconds), but the only real guarantee |
| **directory fsync** | creating or renaming a file changes the *directory*. That change is durable only after the directory itself is fsynced |
| **torn write** | a crash in the middle of a write: only part of the bytes reach the disk, sometimes followed by junk |
| **write-ahead log (WAL)** | an append-only file of changes. Every change is written and fsynced here *before* the node acts on it (replies, votes, acks) |
| **record** | one entry in the WAL: a type (hard state, log entries, truncate, snapshot marker…), a length, the data and a checksum |
| **checksum / CRC32C** | a short number computed from the bytes. On read, recompute it; a mismatch means the bytes are damaged or incomplete |
| **segment** | one WAL file. The WAL is a series of segments; a new one starts when the current one is full |
| **torn tail** | an incomplete or damaged record at the very end of the last segment: what a crash during a write leaves. It was never acknowledged, so recovery just cuts it off |
| **corruption** | damaged bytes anywhere else (an older, fully synced segment). That should never happen, so the node **stops** (fail-stop) rather than guess |
| **recovery** | on restart, read the snapshot and replay the WAL to rebuild exactly the state that was fsynced |
| **lying disk** | a disk (or setting) whose fsync returns success without really writing. Used as a mutation to prove the checkers notice |
| **snapshot** | a copy of the whole state machine as of some index, plus that index and its term (`lastIncludedIndex`, `lastIncludedTerm`) |
| **log compaction** | once a snapshot is safely on disk, the log entries it covers can be deleted, so the log stops growing forever |
| **log base** | the index the snapshot covers. The log in memory holds only entries after it |
| **atomic replace** | write a new file under a temporary name, fsync it, rename it over the old one, fsync the directory. A crash leaves either the old file or the new one, never half of each |
| **checkpoint** | a new WAL segment that restates the whole current state, so the older segments can be deleted |
| **InstallSnapshot** | the message (Figure 13) a leader uses to send its snapshot to a follower that is so far behind it needs entries the leader already deleted |
| **chunk / offset** | the snapshot is sent in pieces; the offset says where each piece belongs, so a lost piece is simply re-sent |
| **crash loop** | a fault mix where nodes crash very often, most of the time during an fsync |
| **shadow model** | the checker's own independent record of what each node made durable, used to verify recovery |

### What survives a crash: an example

```
node writes the WAL record "vote for B in term 9"

  write() done, fsync NOT done, crash   → record may be gone, or torn  → the vote was never sent: fine
  write() done, fsync done, crash       → record survives               → after restart: still voted for B
  fsync done, vote sent, crash          → record survives               → it can't vote for C in term 9

The rule that makes this safe: persist + fsync FIRST, then send (decision E1).
A reply is a promise, and a promise may only be made about data already on disk.
```

---

<a id="m3-1-what-m3-adds"></a>
## 1. What M3 adds, in one picture

Until M2, "persist" meant writing into a Java `ArrayList` that pretended to be a disk. M3 makes it real
and adds the two things every production Raft needs once it runs for more than a few minutes:

1. **A write-ahead log (WAL) on disk.** Every hard-state change and every log change is appended as a
   checksummed record, and one `fsync` per `Ready` makes the batch durable before anything is sent (E1).
   After a crash the node replays the WAL and is exactly where it was at its last successful fsync.
2. **Snapshots.** Without them the log grows forever and a restart replays every command since the
   beginning of time. A snapshot is the state machine's state at some applied index; everything up to
   that index can be deleted from the log. A follower so far behind that the leader has already deleted
   the entries it needs gets the snapshot itself (InstallSnapshot).

```mermaid
flowchart TB
    subgraph node["one node (raft-node)"]
        core["RaftNodeCore<br/>(pure: log with a snapshot base,<br/>holds the latest snapshot bytes)"]
        driver["NodeDriver<br/>persist + fsync → send → restore/apply → notify<br/>+ snapshot policy (every N applied entries)"]
        sm["KvStateMachine<br/>snapshot() / restore()"]
        core -- Ready --> driver
        driver -- Event --> core
        driver --> sm
    end
    subgraph storage["raft-storage"]
        wal["FileWalStorage<br/>segments wal-000…1.log, wal-000…2.log<br/>records + CRC32C, checkpoints"]
        snap["SnapshotStore<br/>snapshot.snap<br/>(tmp → fsync → rename → fsync dir)"]
        disk["Disk interface"]
        real["RealDisk<br/>(FileChannel.force)"]
        sim["SimDisk<br/>(page-cache model:<br/>loses / tears unsynced bytes)"]
        wal --> disk
        snap --> disk
        disk --> real
        disk --> sim
    end
    driver -- "PersistOps, one fsync per Ready" --> wal
    driver -- "saveSnapshot (durable on return)" --> snap
```

What a node's disk looks like after a while:

```
/data
├── snapshot.snap                 state machine at index 412 (term 7), CRC-protected
└── wal-0000000000000009.log      checkpoint segment:
        RESET | HARD_STATE(term 9, voted n2) | SNAPSHOT_MARK(412, t7) | ENTRIES(413..430)
        | ENTRIES(431) | HARD_STATE(term 10, -) | ENTRIES(432..433) | ...     ← appends continue here
```

---

<a id="m3-2-decisions"></a>
## 2. The decisions you approved (M3-A to M3-F)

| # | Decision | Why | Rejected |
|---|---|---|---|
| M3-A | **One WAL with typed records** (hard state, entries, truncate, snapshot mark, reset), CRC32C per record, segment files, torn-tail cut, checkpoint segments. | One fsync covers everything a `Ready` wrote. | A separate hard-state file (two fsyncs plus a directory fsync per `Ready`); an embedded DB (hides what we are learning). |
| M3-B | **The real WAL code runs on `SimDisk` inside the simulator.** | Thousands of seeds of crashes at every possible point, deterministic and replayable. | Only real files and `kill -9` (slow, not reproducible; that is M5's compose test). |
| M3-C | **The core holds the latest snapshot's bytes.** | The core stays pure: it builds InstallSnapshot chunks itself. | The driver reading the file on demand (scales better, but message building leaks into the driver). |
| M3-D | **Figure 13 chunks**, one in flight per follower, 64 KB (64 bytes in the simulator, so every install is multi-chunk). | It's what the paper specifies, and it exercises offsets, retransmits and restarts. | One message with the whole snapshot. |
| M3-E | **The driver snapshots every N applied entries** and tells the core with `SnapshotCreated` (replacing the brief's `SnapshotInstalled`). | The snapshot must be durable *before* the log is compacted; only the driver can order that. | A byte-size trigger (fine for production, harder to reason about in tests). |
| M3-F | **Four mutations must be caught**: lying fsync, recovery that keeps a torn tail, a snapshot renamed before its data is fsynced, a follower that installs stale snapshots. | Proof that the new checkers see the bugs they exist for. | |

---

<a id="m3-3-durability"></a>
## 3. Invariant 6: Durability, and what a crash really loses

**Invariant 6 (Durability):** after a crash and restart with only fsynced data, no state the node ever
acknowledged is lost, and no committed entry is ever lost from the cluster.

Why is this hard? Because `write()` does not put bytes on the disk. It puts them in the operating
system's **page cache** (RAM). The kernel writes them to the device later, in whatever order it likes.
Only `fsync` waits until they are on stable storage. A power cut loses everything that was not
fsynced, and it may lose it **partially**:

```
file on disk:   [ synced bytes ............ ][ written, NOT synced ...................... ]
                                             ▲
                                   last successful fsync

after a power cut, the unsynced part is one of:
  (a) gone entirely            [ synced ............ ]
  (b) all there                [ synced ............ ][ written, not synced ............ ]
  (c) a prefix (torn write)    [ synced ............ ][ written, not s ]
  (d) a prefix with junk       [ synced ............ ][ writ\0\0\0\0\0 ]   ← size grew, blocks not written
```

Raft's correctness depends on durability in two places:
- **Votes** (M1): a node that forgets it voted in term 5 can vote twice in term 5 → two leaders.
- **Log entries** (M2): a follower acknowledges an entry only after it is durable; the leader counts
  that acknowledgement towards a majority. If the follower then loses the entry, the "majority" that
  made it committed may no longer exist, and a new leader can be elected without it.

Directory entries are a separate trap. A file's **name** lives in its directory, which is a different
object with its own cache. `fsync(file)` makes the bytes durable but not necessarily the name; creating,
renaming or deleting a file is durable only after `fsync(directory)`. Forgetting this is a classic
production bug (see the PostgreSQL "fsyncgate" discussions and the ALICE paper, OSDI 2014).

---

<a id="m3-4-disk"></a>
## 4. The disk model: `Disk`, `RealDisk`, `SimDisk`

Everything the WAL and the snapshot store do to files goes through one small interface
(`raft-storage/.../disk/Disk.java`): `list`, `exists`, `size`, `read`, `append`, `truncate`, `fsync`,
`rename`, `delete`, `fsyncDir`. Two implementations:

- **`RealDisk`**: a real directory, `FileChannel.force(true)` for fsync, and a channel opened on the
  directory itself for `fsyncDir` (works on Linux).
- **`SimDisk`**: an in-memory disk that models the page cache precisely enough that a simulated crash
  produces every outcome a real one can. Its rules (`SimDisk.java:105`, `crash()`):

| What happened since the last fsync | What survives a crash |
|---|---|
| bytes appended to a file | none, all, or a random prefix (`survivingBytes`, `SimDisk.java:150`); in 1 of 4 crashes part of the surviving region becomes zeros or garbage (`scribble`, `:160`) |
| the file was truncated | the truncate is undone |
| a file was created, renamed or deleted, but no `fsyncDir` since | undone: the directory reverts to its last synced version |
| a file was fsynced but its directory was not | the data is safe, but the **name** may be gone |

All randomness comes from a seeded generator, so a crash is exactly reproducible. Two fault hooks:
`failFsyncAfter(n)` (the n+1-th fsync throws: "crash during fsync") and `setFsyncIsNoop(true)` (the
lying disk).

The model is tested on its own (`SimDiskCrashTest`, 14 tests) before anything is built on it, and
`DiskContractTest` runs the same non-crash behaviour against both `RealDisk` and `SimDisk`.

---

<a id="m3-5-wal"></a>
## 5. The write-ahead log

### Records

Every write the core asks for becomes one record (`WalCodec.java`):

```
 0         4         8    9
 ┌─────────┬─────────┬────┬───────────────────────────────┐
 │ length  │ crc32c  │type│ payload                       │
 │  u32    │  u32    │ u8 │ (length - 1 bytes)            │
 └─────────┴─────────┴────┴───────────────────────────────┘
                      └──────── crc covers these ────────┘

 type 1 HARD_STATE      term u64, votedFor i32 (-1 = none)
 type 2 ENTRIES         count u32, then per entry: index u64, term u64, kind u8, [len u32, bytes]
 type 3 TRUNCATE        fromIndex u64                    (logical: old bytes are never rewritten)
 type 4 SNAPSHOT_MARK   index u64, term u64              (the log base moves here)
 type 5 RESET           (none)                            (first record of a checkpoint)
```

The CRC is what makes a torn write detectable. A torn record is either too short (the length field
points past the end of the file) or has the wrong checksum. CRC32C has a dedicated CPU instruction, and
a random corruption passes it with probability 2⁻³².

### Segments, and why a segment rolls only after a sync

Records go into `wal-<seq>.log`. When a segment reaches `maxSegmentBytes` (64 MB, 4 KB in the
simulator), the next write starts a new one. The key rule: **a segment is closed only right after a
successful sync.** Here is the bug this prevents:

```mermaid
sequenceDiagram
    participant D as driver
    participant W as WAL
    Note over W: segment 1 is full
    D->>W: append ENTRIES(41) → goes to segment 1 (not synced)
    Note over W: BAD: roll now, in the middle of a Ready
    D->>W: append ENTRIES(42) → goes to segment 2 (not synced)
    D->>W: sync → fsync(segment 2) ... CRASH before it returns
    Note over W: after the crash: segment 1 ends in a TORN record,<br/>and segment 1 is not the last segment.<br/>Recovery must call that corruption → the node never restarts.
```

With the rule, every segment except the last is fully durable. That gives recovery a clean distinction
(`FileWalStorage.recover`, `FileWalStorage.java:75`):

```mermaid
flowchart TD
    A[read segments in order] --> B{record complete<br/>and CRC matches?}
    B -- yes --> C[replay it] --> A
    B -- no --> D{in the LAST segment?}
    D -- yes --> E["torn tail: an unacknowledged write.<br/>truncate the file there, fsync, stop"]
    D -- no --> F["corruption of synced data:<br/>throw (fail-stop). Never guess."]
```

Why cut the torn tail instead of just skipping it? Because the next append goes **after** it. Without
the cut, the new records sit behind garbage, and the next recovery stops at the garbage and loses them.
That is exactly mutation M3-F(2), and the simulator catches it in 100 of 100 seeds.

A new segment also needs its **name** to be durable: the sync that first fsyncs a new segment also
calls `fsyncDir` (`dirNeedsSync`).

### One fsync per `Ready`

The driver writes every `PersistOp` of a `Ready` as records, then calls `sync()` once
(`FileWalStorage.java:176`). Hard state and entries are in the same file, so a vote and the entries
written with it become durable together. That's the main reason for M3-A.

---

<a id="m3-6-snapshots"></a>
## 6. Snapshots and log compaction

### The log base

The core's log is now `(snapshotIndex, snapshotTerm, entries after it)` (`RaftLog.java`). Entries up
to `snapshotIndex` are gone; the boundary itself still has a term:

```
                 compacted (in the snapshot)        │ in the log
index:     1    2    3    4    5    6    7    8     │   9   10   11   12
                                                     │
termAt:    ∅    ∅    ∅    ∅    ∅    ∅    ∅    3     │   3    4    4    4
entryAt:   ∅    ∅    ∅    ∅    ∅    ∅    ∅    ∅     │   ✓    ✓    ✓    ✓
                                              ▲
                              snapshotIndex = 8, snapshotTerm = 3
```

`termAt(8) = 3` matters: an AppendEntries with `prevLogIndex = 8, prevLogTerm = 3` must still pass the
consistency check (D1a rule 2). Asking for `termAt(5)` returns empty: compacted, not "missing".

### The four boundary rules (DESIGN.md D1a)

1. **Compact only what has been applied** (`onSnapshotCreated`, `RaftNodeCore.java:262`). Applied means
   committed, and committed entries can never be needed for a conflict check, so nothing deleted can be
   missed.
2. **The boundary keeps its term** (above).
3. **An AppendEntries that starts inside the snapshot is stale, not a conflict**
   (`skipCompactedEntries`, `RaftNodeCore.java:407`). Drop the entries at or below `snapshotIndex`
   (committed, already in the snapshot) and process the rest as if the message started at the boundary.
   Never truncate below the snapshot.
   ```
   follower: snapshot through 5 (term 1), log empty after it
   message:  prevLogIndex=3, prevLogTerm=1, entries [4 5 6 7], leaderCommit 7
   → treat as prevLogIndex=5 (term 1 ✓), entries [6 7]  → append 6, 7; reply success matchIndex 7
   ```
4. **A leader whose `nextIndex[p]` is at or below its `snapshotIndex` can't send entries** (they're
   gone), so it sends InstallSnapshot instead (`sendAppend`, `RaftNodeCore.java:540`).

### Taking a snapshot: the order matters

```mermaid
sequenceDiagram
    participant D as NodeDriver
    participant SM as KvStateMachine
    participant S as Storage
    participant C as RaftNodeCore
    Note over D: after handling an event:<br/>lastApplied − snapshotIndex ≥ N ?
    D->>SM: snapshot()  (state at exactly lastApplied)
    SM-->>D: canonical bytes
    D->>S: saveSnapshot(index, term, bytes)
    Note over S: tmp → fsync → rename → fsync dir<br/>DURABLE when this returns
    D->>C: step(SnapshotCreated(index, term, bytes))
    Note over C: log.resetBase(index, term)<br/>keep the bytes (to send to followers)
    C-->>D: Ready{persist: [CompactLog(index, term)]}
    D->>S: compactLog → WAL record SNAPSHOT_MARK
    D->>S: sync()  (and maybe write a checkpoint)
```

**The snapshot must be durable before the compaction record.** If `SNAPSHOT_MARK(412)` reached the disk
and the snapshot file didn't, a crash would leave a WAL that says "entries up to 412 are gone" with no
snapshot holding them. Those committed entries would be lost forever. Recovery checks this explicitly
(next sections). The mutation that renames the snapshot before fsyncing its data is the realistic form
of this bug.

### Canonical snapshots

`KvStateMachine.snapshot()` encodes the sorted map as `version, count, (key, value)*`
(`KvCodec.encodeSnapshot`). Equal states give byte-identical snapshots, whatever order the keys were
written in. The decoder rejects anything non-canonical (keys out of order, trailing bytes). Two nodes
snapshotting at the same index produce the same bytes, which is what lets a follower resume a chunked
transfer from a new leader.

---

<a id="m3-7-atomic"></a>
## 7. Saving a snapshot atomically, and WAL checkpoints

### The snapshot file (`SnapshotStore.java:40`)

```
step 1  write  snapshot.snap.tmp        crash here → tmp is junk; snapshot.snap is the OLD one
step 2  fsync  snapshot.snap.tmp        crash here → same: the rename hasn't happened
step 3  rename tmp → snapshot.snap      crash here → the rename may or may not survive;
                                          either way the file it names is complete (step 2)
step 4  fsync  the directory            now the rename is durable: the NEW one, for sure
```

Skipping step 2 is the bug: after a crash the name can point at a file whose bytes never reached the
disk (empty or torn). The file carries its own CRC, so recovery detects that and stops. In
`SnapshotStoreTest` a crash after each of the four steps, over 50 seeds each, always leaves the old or
the new snapshot.

### Checkpoints (`checkpoint`, `FileWalStorage.java:218`)

A `SNAPSHOT_MARK` makes old entries logically dead, but the bytes are still in old segments. Once the
WAL is bigger than one segment after a compaction, the next sync writes a **checkpoint**: a new segment
that restates the whole current state, and then deletes everything older.

```
before:   wal-…05.log  wal-…06.log  wal-…07.log (current)
          [entries 1..90, votes, truncates, MARK(80) ...                     ]

1. write  wal-…08.log.tmp = RESET | HARD_STATE | MARK(80, t4) | ENTRIES(81..97)
2. fsync  wal-…08.log.tmp
3. rename → wal-…08.log, fsync dir          (crash after this: replay 05,06,07,08 → RESET in 08
                                              throws away what 05–07 built → same state)
4. delete wal-…05/06/07.log, fsync dir

after:    wal-…08.log (current)
```

`RESET` is what makes the overlap harmless: replaying old segments and then the checkpoint gives the
same state as replaying the checkpoint alone. `aCrashAtAnyPointOfACheckpointRecoversTheSameState`
injects an fsync failure at each step over 400 seeds and checks exactly that.

---

<a id="m3-8-recovery"></a>
## 8. Recovery: putting a node back together

On restart, `FileWalStorage.open` rebuilds the state; the driver then restores the state machine from
the snapshot and builds the core from the same state.

```mermaid
flowchart TD
    A["replay WAL segments<br/>(cut a torn tail in the last one)"] --> B["LogImage: hard state,<br/>base (bi, bt), entries after bi"]
    S["load snapshot.snap (CRC-checked)<br/>→ (si, st) or none"] --> C
    B --> C{"compare snapshot index si<br/>with log base bi<br/>(LogImage.alignWith)"}
    C -- "si #lt; bi" --> X["FAIL-STOP: the log was compacted past its snapshot;<br/>entries si+1..bi are gone"]
    C -- "si = bi" --> OK["consistent"]
    C -- "si #gt; bi" --> R["the snapshot was saved but the crash came before its<br/>SNAPSHOT_MARK was synced → rebase the log onto it,<br/>write the missing MARK, fsync"]
    R --> OK
    OK --> D["PersistentState(hardState, snapshot, entries)"]
    D --> E["driver: stateMachine.restore(snapshot)"]
    D --> F["core: log base = snapshot,<br/>commitIndex = lastApplied = snapshot index"]
```

Why write the missing mark during recovery? Without it, the WAL would still hold, say, entries 1..4,
while the core continues from snapshot 8 and appends entry 9. The next recovery would find `ENTRIES(9)`
following a log that ends at 4 and call it corruption.

After recovery the node has `commitIndex = lastApplied = snapshotIndex`. Everything in the snapshot is
committed by construction, and the rest is relearned from the leader, as in M2.

---

<a id="m3-9-installsnapshot"></a>
## 9. InstallSnapshot (Figure 13)

### When it happens

A follower that was down or partitioned long enough comes back. The leader backs `nextIndex` up with
fast backup (M2) until it falls at or below the leader's `snapshotIndex`: the entries the follower
needs no longer exist. So the leader streams its snapshot instead.

### The messages

```
InstallSnapshot(term, leaderId=from, lastIncludedIndex, lastIncludedTerm, offset, data, done)   Figure 13
InstallSnapshotResponse(term, lastIncludedIndex, nextOffset, done)       ← Figure 13 has only term;
                                                                            the rest is our addition
```

The paper's response carries only `term`. With one chunk in flight, the leader also needs to know which
snapshot the reply is about and how many bytes the follower holds, so it can send the next chunk or
resend a lost one.

### A real transfer

This is the exact message sequence from `SnapshotTest.aFollowerBehindTheLeadersSnapshotCatchesUpThroughInstallSnapshot`
(a 200-byte snapshot in 64-byte chunks; the leader's log is compacted through index 10):

```mermaid
    sequenceDiagram
        participant L as leader n1 (term 2)<br/>snapshot through 10, entries 11–13
        participant F as follower n2 (empty log)
        L->>F: AppendEntries(prev 12/t1, [13], commit 10)
        F-->>L: reject (rejectedIndex 12, conflictIndex 1: my log is empty)
        Note over L: nextIndex → 1 ≤ snapshotIndex 10 → send the snapshot
        L->>F: InstallSnapshot(10/t1, offset 0, 64 bytes, done=false)
        F-->>L: nextOffset 64
        L->>F: InstallSnapshot(offset 64, 64 bytes)
        F-->>L: nextOffset 128
        L->>F: InstallSnapshot(offset 128, 64 bytes)
        F-->>L: nextOffset 192
        L->>F: InstallSnapshot(offset 192, 8 bytes, done=true)
        Note over F: complete: no entry (10, t1) in my log → discard it<br/>base = 10, persist, restore the state machine
        F-->>L: done
        Note over L: matchIndex 10, nextIndex 11
        L->>F: AppendEntries(prev 10/t1, [11, 12, 13], commit 10)
        F-->>L: success, matchIndex 13
```

### The follower's decisions (`onInstallSnapshot`, `RaftNodeCore.java:582`)

```mermaid
flowchart TD
    A[InstallSnapshot chunk] --> B{term < currentTerm?}
    B -- yes --> R1[reply with my term; ignore]
    B -- no --> C[sender is the leader: become follower, reset election timer]
    C --> D{"lastIncludedIndex ≤ commitIndex?<br/>(D1a rule 5)"}
    D -- yes --> R2["stale: I already have all of it committed.<br/>reply done; change NOTHING"]
    D -- no --> E{"buffer for this (index, term)<br/>and offset == bytes held?"}
    E -- "no, and offset ≠ 0" --> R3["reply nextOffset = what I hold (maybe 0)"]
    E -- yes, or a new transfer at offset 0 --> F[append chunk]
    F --> G{done?}
    G -- no --> R4[reply nextOffset]
    G -- yes --> H{"my log holds (lastIncludedIndex,<br/>lastIncludedTerm)?"}
    H -- yes --> K["keep the entries after it (Figure 13 step 6)"]
    H -- no --> L2["discard the whole log (step 7)"]
    K --> P["persist InstallSnapshot: save snapshot, then SNAPSHOT_MARK;<br/>commitIndex = lastApplied = index;<br/>Ready.snapshotToRestore → driver restores the state machine"]
    L2 --> P
```

**Why the stale check matters** (mutation M3-F(4)). A delayed InstallSnapshot for index 40 arrives at a
follower that has meanwhile committed and applied up to 55. Installing it would throw away committed
entries 41–55 from the follower's disk and roll its KV store back to index 40. The follower would
re-replicate and converge later, which is why the old checkers barely noticed (10 of 100 seeds). The two
new direct checks (section 11) catch it in 99 of 100.

### The leader's side (`onInstallSnapshotResponse`, `RaftNodeCore.java:641`)

The leader keeps `Transfer(index, term, offset)` per follower:
- A reply that **advances** the offset → send the next chunk.
- A reply with a **smaller** offset (the follower restarted and lost its buffer, or an old duplicate)
  → reset the offset but don't send now; the next heartbeat does. Duplicated replies therefore can't
  multiply the chunks in flight.
- `done` → `matchIndex = max(old, index)`, `nextIndex = index + 1`, and normal AppendEntries resume.
- **Heartbeats resend the current chunk.** For a follower in snapshot mode, the chunk is the heartbeat,
  which also retransmits after a lost message.
- If the leader compacts again mid-transfer, the next chunk notices the snapshot changed and restarts
  from offset 0 with the new one.

---

<a id="m3-10-driver"></a>
## 10. The driver: when to snapshot, restoring, `Unknown` outcomes

`NodeDriver.handle` keeps the E1 order, with two additions:
- **Restore before apply** (`restore`, `NodeDriver.java:175`): if the `Ready` carries
  `snapshotToRestore`, the state machine is replaced with it before any `toApply` entries.
- **Snapshot between events** (`maybeSnapshot`, `NodeDriver.java:155`): after a `Ready` is fully
  handled, the state machine is exactly at `lastApplied` (E1a rule 5), so that's the only safe moment to
  serialize it.

**`ProposalOutcome.Unknown`.** A former leader may have proposals waiting at indexes that an installed
snapshot now covers. The snapshot doesn't say which entries it contains, so the driver can't tell whether
the proposal was committed or overwritten. It reports `Unknown`: the client must retry, which is safe
only once M4 adds sessions that deduplicate retries. (In the gate this happened 405–727 times per 300
seeds under chaos.)

---

<a id="m3-11-simulator"></a>
## 11. Simulator changes: real WAL, crash mid-write, shadow model

### Every node runs the real WAL on a `SimDisk`

`InMemoryStorage` is now only for unit tests. In the simulator each node has a `SimDisk`, and every
(re)start calls `FileWalStorage.open` on it, so **every one of the ~800,000 restarts in the gate ran the
real recovery code** on whatever the crash left behind.

### Crashing in the middle of a write

A crash between two events loses nothing: every `Ready` already ended with a successful fsync. To
exercise torn writes, a new fault **arms a crash during the node's next fsync** (`Simulation.java:399`):
`SimDisk.failNextFsync()`. The node writes its batch, the fsync throws, the driver halts (fail-stop),
and the simulator crashes it, which tears the unsynced batch randomly. `FaultConfig.crashLoops()` biases
the fault mix to 70% crashes and mid-write crashes, every 40–200 ms.

### The `DurabilityChecker`: a shadow model of each disk

The checker keeps its own model of each node's durable state, fed by `TrackedStorage` with every write,
every saved snapshot, and every **successful** sync. It is written independently of the WAL (it doesn't
use `LogImage`), so a bug in one isn't silently repeated in the other.

```mermaid
flowchart LR
    W["node writes:<br/>saveHardState / append /<br/>truncate / compactLog"] --> P["model.pending"]
    SS["saveSnapshot returned"] --> M
    Y["sync() returned OK"] --> A["apply pending → model<br/>(check c)"] --> M["model: what is durable"]
    X["crash"] --> RC["restart: WAL recovers state R"]
    M --> CHK{"(a) R == model + some prefix<br/>of the pending writes?"}
    RC --> CHK
    CHK -- no --> V["Durability violated"]
```

Three checks:
- **(a) Node level, at every restart** (`onRecover`, `DurabilityChecker.java:148`). The recovered state
  must equal the model plus **a prefix** of the writes that were pending when the node died. Why a prefix:
  a crash during fsync can persist the first records of a batch, but never a later record without an
  earlier one (the file only grows, and torn bytes fail the CRC).
- **(b) Cluster level, when an index first becomes committed** (`observeCommit`, `:172`). A majority of
  models must hold that entry durably, in the log or under a snapshot. This catches a leader counting an
  acknowledgement sent before the follower's fsync.
- **(c) At every sync** (`onSync`). A node **whose term has reached the commit term** never durably
  deletes a committed entry it holds, except by covering it with a snapshot. Without this, a
  truncate-on-match or stale-install bug can shrink the majority behind a commit and heal before
  anything else notices. Why the term condition matters is the next story.

And one more in `StateMachineSafetyChecker`: **within one incarnation, `lastApplied` never goes back.**
A node may restart from an older snapshot, but a running node that un-applies commands has shown clients
a state that later disappears.

### A false alarm the gate found, and what it teaches (Figure 8 again)

The first 5,000-seed gate run failed once (5 nodes, crash loop, seed 327):
`Durability violated: n5 truncated committed entry 224`. The replayed trace showed this sequence:

```
term 27   entry 224 (t27) reaches n4, n5 and others, but is not committed yet
          n3 is behind: its log ends at 223
term 28   n3 wins an election (its log is as up to date as a majority's at that moment)
term 29   n4 wins, appends no-op 227 (t29), replicates it to a majority that does NOT include n5
          (n4→n5 links are blocked) → 227 commits, and with it 224 (t27)    ← committed in term 29
          n5 crashes, restarts at term 27, still holding 224 (t27)
t=9740ms  a delayed AppendEntries from n3 (term 28) reaches n5:
          prev 223/t27, entries [224 (t28)]
          n5 is at term 27, so term 28 is newer: it must accept. 224 conflicts → truncate.
```

n5 did exactly what Raft says. The entry was committed by n4 in term 29 through a majority **without**
n5. Every node in that majority is at term 29 or higher, so it rejects n3's term-28 messages and can
never lose 224. n5 never heard of term 29, so it can. That's fine, because n5 wasn't part of the
majority, and it will get 224 back from n4.

So the correct check is: **a node whose current term is at least the commit term never deletes the
committed entry.** Those nodes only follow leaders of that term or later, and Leader Completeness says
those leaders all hold the entry. The checker records the term of the first node that reports each
index committed (at least the committing leader's term) and checks only nodes at or past it. After the
fix the seed passes, every mutation is still caught at the same rate, and the gate is clean.

The lesson: "a committed entry is on a majority" doesn't mean "every node that has it keeps it". It's
the same reason Figure 8 exists: who holds an entry matters less than which terms they have seen.

### Tracking logs that get compacted

M2's `NodeLogTracker` computed prefix hashes by reading entries from the node's log. After compaction
those entries are gone, so in M3 the tracker hashes entries **when they are written** (TrackedStorage
passes them in) and keeps the hashes below the snapshot across restarts (`restart`,
`NodeLogTracker.java:74`). When an installed snapshot replaces a log (`onRebase`, `:65`), hashes 1..index
are taken from the Leader Completeness checker's registry of committed prefix hashes. A snapshot holds
only committed entries, so that's exactly right.

### A harness bug found on the way

The first run with snapshots reported State Machine Safety violations in every configuration, comparing
entry 91 on one node with entry 107 on another "at index 91". The protocol was fine. The checker stored
applied entries in a list by position, assuming every node applies indexes 1, 2, 3… A node restored from
a snapshot starts applying at, say, 92, so entry 107 landed at position 91. It's now a map keyed by index.
Lesson: a new feature can break the assumptions of the test harness, not just the code.

---

<a id="m3-12-mutations"></a>
## 12. Mutation testing in M3

| Mutation | Where | Config | Caught |
|---|---|---|---|
| Lying fsync (now on the real WAL) | `SimDisk.setFsyncIsNoop` | chaos, 50 seeds | **Durability 50/50** (the restart check sees the loss directly) |
| Same, all durability checkers off | | chaos, 300 seeds | Leader Completeness 212, Election Safety 43, Log Matching 18, State Machine Safety 2 (passed 20, liveness 5) |
| Recovery keeps the torn tail | `StorageMutation.SKIP_TORN_TAIL_CUT` | crash loop, 100 | **Durability 100/100** |
| Snapshot renamed before its data is fsynced | `StorageMutation.SKIP_SNAPSHOT_DATA_FSYNC` | crash loop, 100 | **Durability 59/100**: needs a crash after a snapshot where not all unsynced bytes survive (1 in 3 crashes keeps them all) |
| Follower installs stale snapshots, always discards its log | `ProtocolMutation.NAIVE_INSTALL_SNAPSHOT` | chaos, 100 | **98 Durability (c)** + 1 guard in `RaftLog` = 99/100 (10/100 before checks (c) and "no rollback" existed) |
| M2 truncate on match | | chaos, 100 | Durability (c) 100/100 (M2: Leader Completeness / replica divergence) |
| Controls: no mutation, batch 1 and crash loop | | 100 + 100 | 0 safety violations |

---

<a id="m3-13-tests"></a>
## 13. Tests written

| Module | Test | What it proves |
|---|---|---|
| storage | `DiskContractTest` → `RealDiskTest`, `SimDiskTest` | both disks behave the same when nothing crashes |
| storage | `SimDiskCrashTest` (14) | the crash model: synced data survives; unsynced appends survive as none/all/prefix/garbage; unsynced renames, deletes and truncates are undone; fsync failure; lying disk; determinism |
| storage | `FileWalStorageTest` (11) | records, truncation, rolling, segment names made durable, torn-tail cut, corruption in an older segment = fail-stop, real directory |
| storage | `WalTornTailProperties` | cut a valid WAL at **every byte offset** (20 seeds) and add zeros/garbage after random cuts (jqwik, 300 tries): recovery returns exactly the last whole record |
| storage | `WalSnapshotTest` (9) | compaction, install with and without a matching entry, snapshot ahead of the WAL, WAL past the snapshot = corruption, checkpoints keep the WAL small, crash at every checkpoint step (400 seeds), real directory, both storage mutations bite |
| storage | `SnapshotStoreTest` | crash after each of the 4 save steps leaves old or new; corrupt file fails loudly |
| core | `SnapshotTest` (17) | log base rules, compaction, rule 3 (AppendEntries below the base), chunk assembly, wrong offsets, keep vs discard, stale install ignored, stale term rejected, end-to-end catch-up, heartbeat retransmit |
| statemachine | `KvSnapshotTest` | restore reproduces state and index; canonical bytes; malformed and out-of-order snapshots rejected; round-trip property |
| node | `NodeDriverTest` (+4) | snapshot saved before compaction; recovery from a snapshot; installed snapshot replaces the state; covered proposals end `Unknown` |
| sim | `DurabilityCheckerTest` (12) | (a) exact and prefix recovery, out-of-order survival rejected; (b) majority; (c) deleting a committed entry, but not on a node still in an older term (Figure 8) |
| sim | `ReplicationCheckersTest` (+3) | tracker keeps hashes across compaction/restart, seeds installs from the registry; rollback detected |
| sim | `ChaosTest` | the gate, now with `crashLoop` configs and guards that mid-write crashes, torn tails, snapshots and installs actually happen |
| sim | `MutationSanityTest` (+3) | the M3-F table above |

Total: 250 tests, about 20 s for `./gradlew build`.

---

<a id="m3-14-results"></a>
## 14. Results

Gate (2026-11-24): `./gradlew :raft-sim:test -Psim.seeds=5000`, **0 violations** of invariants 1–6,
vote durability, replica-state agreement and liveness, over 5,000 seeds per row. Runtime **2 min 31 s**
for all four rows.

| Config | Crashes | of them mid-fsync | Torn tails cut | Restarts checked (a) | Snapshots taken | Installs | Longest log in memory |
|---|---|---|---|---|---|---|---|
| chaos, 3 nodes | 44,904 | 22,326 | 8,619 | 59,904 | 71,782 | 14,167 | 189 |
| chaos, 5 nodes | 46,656 | 23,194 | 8,966 | 71,656 | 153,018 | 35,673 | 190 |
| crash loop, 3 nodes | 301,100 | 140,956 | 53,392 | 316,100 | 43,782 | 5,631 | 120 |
| crash loop, 5 nodes | 324,898 | 159,198 | 61,240 | 349,898 | 115,943 | 25,879 | 137 |

Client traffic per row: ~3.24M proposals. Committed: 1.70M / 2.23M (chaos 3 / 5) and 0.95M / 1.57M
(crash loop 3 / 5); crash loops commit less because nodes are down so often. `Unknown` outcomes:
6,179 / 13,718 / 6 / 315.

**The log stays bounded.** The highest commit index in a run reached 625, but no node ever held more
than 190 entries in memory, with snapshots every 40–80 entries. Without snapshots, M2 logs grew to
about 630.

`./gradlew build`: 250 tests, about 20 s.

---

<a id="m3-15-shortcuts"></a>
## 15. Shortcuts and what is left for later

- **Memory (M3-C):** the core holds the latest snapshot's bytes, and `FileWalStorage` keeps its own copy
  of the log after the base (for checkpoints). Fine for a KV store that fits in RAM, which this one
  does anyway; a production system would stream snapshots from disk.
- **macOS:** `FileChannel.force` is `fsync(2)`, which on macOS doesn't flush the drive's cache
  (`F_FULLFSYNC` does), and directory fsync may be a no-op there. Linux (Docker) is the real target.
- **`Unknown` outcomes** exist until M4's sessions make retries safe.
- **Leader snapshots block the event loop.** Serializing the state machine happens on the driver
  thread. Fine at this size; etcd and TiKV do it in the background with copy-on-write state.

---

<a id="m3-16-study-questions"></a>
## 16. Study questions (with answers)

**Q1. `write()` returned successfully. Is the data durable? What about after `fsync(file)` for a file
you just created?**
<details><summary>Answer</summary>

No: `write` only reaches the page cache. After `fsync(file)` the bytes are durable, but the file's
**name** isn't until the directory is fsynced. A crash can leave the data on disk with no name pointing
to it. That's why a new WAL segment's first sync also calls `fsyncDir`.
</details>

**Q2. Recovery finds a record with a bad CRC. When does it cut the file and carry on, and when does it
refuse to start? Why is the difference safe?**
<details><summary>Answer</summary>

Bad record in the **last** segment: cut and carry on, because segments only roll right after a
successful sync, so only the last segment can hold unsynced bytes. Those bytes were never acknowledged
to anyone, so dropping them loses nothing that was promised. Bad record in an **earlier** segment:
those bytes were synced, so something corrupted durable data, and the node stops rather than guess.
</details>

**Q3. Why must the snapshot file be durable before the WAL's `SNAPSHOT_MARK` record? What does recovery
do if it finds the mark but not the snapshot, and the other way round?**
<details><summary>Answer</summary>

The mark says "entries up to i are gone"; only the snapshot holds what they did. Mark without snapshot
(si &lt; bi): committed state is lost, so recovery fail-stops. Snapshot without mark (si &gt; bi): the
crash came between the two steps; recovery rebases the log onto the snapshot and writes the missing
mark. Nothing was lost.
</details>

**Q4. A follower with `commitIndex = 55` receives a complete InstallSnapshot through index 40. What
does it do, and what would go wrong if it installed it?**
<details><summary>Answer</summary>

It replies `done` and changes nothing (D1a rule 5): everything in that snapshot is already committed
in its log. Installing it would roll the state machine back to index 40 and delete committed entries
41–55 from its disk. Clients may have seen results from those entries, and the majority that committed
them would have shrunk by one.
</details>

**Q5. Why does the leader resend the current chunk on every heartbeat, but not when it gets a reply
with a smaller offset than it expected?**
<details><summary>Answer</summary>

Heartbeats are the retransmission timer: if a chunk or its reply is lost, the next heartbeat repeats
it. A reply with a smaller offset is either an old duplicate or a follower that restarted. Resending
immediately on every such reply would let duplicated replies multiply the chunks in flight, so the
leader just resets the offset and lets the heartbeat send.
</details>

**Q6. A checkpoint is half done: the new segment is renamed into place, but the old segments haven't
been deleted yet. The node crashes. What does recovery replay, and why is the result right?**
<details><summary>Answer</summary>

All segments in order: the old ones, then the checkpoint. The checkpoint starts with `RESET`, which
throws away everything the old segments built, then restates hard state, base and entries. Old + RESET
+ checkpoint gives the same state as the checkpoint alone.
</details>

**Q7. The shadow model accepts a recovered state that includes *some* of the writes that were pending
when the node crashed. Why is that allowed, and why only a prefix?**
<details><summary>Answer</summary>

A crash during fsync may have persisted part of the batch. Those writes were never acknowledged (the
fsync failed, nothing was sent), so keeping them is harmless. A WAL only grows and every record has a
CRC, so what survives is always the records up to some point: record 2 can't survive without record 1.
</details>

**Q8. Why couldn't the M2 `NodeLogTracker` work with compaction, and how does M3's know the prefix hash
of an installed snapshot it never saw entries for?**
<details><summary>Answer</summary>

M2's tracker read entries from the node's log to hash them; compacted entries are gone. M3 hashes at
write time and keeps hashes below the base across restarts. For an installed snapshot it copies hashes
1..index from the registry of committed prefix hashes. A snapshot contains only committed entries, so
its prefix is the committed prefix.
</details>

**Q9. Check (c) says a node never deletes a committed entry. Why does it apply only to nodes whose term
is at least the term in which the entry was committed?**
<details><summary>Answer</summary>

A node in an older term can still accept AppendEntries from a stale leader of a term below the commit
term. That leader may lack the entry and overwrite it, which is legal (seed 327: n5 at term 27 accepted
n3's term-28 entry 224, while n4 had committed a different 224 in term 29 without n5). Nodes at the
commit term or later follow only leaders that hold the entry (Leader Completeness), so for them a
deletion is always a bug. The committing majority consists of exactly such nodes.
</details>

---

<a id="m3-17-glossary"></a>
## 17. Glossary additions

| Term | Meaning |
|---|---|
| **page cache** | the OS's in-RAM copy of file data; `write` lands here, `fsync` pushes it to the device |
| **fsync / fsyncDir** | wait until a file's bytes / a directory's entries (names) are on stable storage |
| **torn write** | a crash during a write leaves only part of it (sometimes with junk) |
| **WAL** | write-ahead log: every change is appended and fsynced before it takes effect elsewhere |
| **segment** | one WAL file; a new one starts after a sync once the current one is full |
| **torn-tail cut** | recovery truncates an incomplete/bad last record of the last segment |
| **fail-stop** | on unexpected corruption, stop rather than run on guessed state |
| **snapshot** | the state machine's state at an applied index, plus that index and its term |
| **log base / snapshotIndex** | the last index covered by the snapshot; the log holds only entries after it |
| **compaction** | dropping log entries covered by a durable snapshot |
| **checkpoint** | a new WAL segment that restates the whole state so older segments can be deleted |
| **InstallSnapshot** | the RPC that sends a snapshot, in chunks, to a follower behind the leader's base |
| **atomic replace** | write tmp, fsync, rename over the target, fsync the directory |
| **shadow model** | the checker's independent record of what each node made durable |
| **crash loop** | a fault mix dominated by frequent crashes, most of them during an fsync |
| **Unknown outcome** | a proposal whose index was covered by an installed snapshot; retry needs M4 sessions |
---

# M4: Clients and reads

**Status:** done (gate passed and accepted by the owner 2026-11-25). §0–§3 were written before any code,
to fix the scope: the words you need, and what M4 deliberately **does not** build and why. §4–§18
explain what was built, how it is tested, what the runs showed, and the ReadIndex bug the gate caught
(§15).

## 0. Words you need first

| Term | Meaning |
|---|---|
| **client** | a program that sends commands (PUT, GET, DELETE, CAS) to the cluster and waits for results |
| **client session** | what the cluster remembers about one client: its ID and the last request it executed for it, plus that request's result |
| **clientId** | a number that identifies one client for its whole lifetime |
| **sequence number (seq)** | a counter the client puts on each request: 1, 2, 3… A **retry of the same request keeps the same seq**; a new request gets the next one |
| **retry** | sending the same request again because no answer came back (lost message, crashed leader, timeout) |
| **duplicate** | the same request arriving twice: from a retry, or because the network delivered one message twice |
| **at-most-once** | a request runs once or not at all; you may never learn which (no retries) |
| **at-least-once** | the request runs at least once, maybe more (retries without dedup) |
| **exactly-once** | the request's effect happens once, even if it arrives many times: at-least-once delivery + dedup |
| **dedup (deduplication)** | recognising a duplicate by (clientId, seq) and returning the saved result instead of running it again |
| **idempotent** | running it twice gives the same result as once. GET is idempotent; "add 10 to x" is not; PUT looks idempotent but isn't once other writes interleave (see below) |
| **linearizability** | every operation appears to take effect at one instant between when the client sent it and when it got the answer, and all clients agree on that order. Informally: the cluster behaves like a single, correct, up-to-date machine |
| **stale read** | a read that returns a value that was already overwritten by a write that had *completed* before the read started. Not linearizable |
| **ReadIndex** | the thesis §6.4 way to do linearizable reads without writing to the log: the leader notes its commitIndex, confirms it is still leader with one heartbeat round to a majority, waits until it has applied up to that index, then answers from its state machine |
| **lease** | a time-limited promise: "for the next X ms, no other node can become leader". Lets a leader answer reads without a heartbeat round, but only if clocks behave |
| **clock drift** | two computers' clocks running at slightly different speeds; also clock jumps (NTP corrections) and pauses (garbage collection, VM migration) |
| **follower read** | a follower answering a read itself, after getting the read index from the leader, to spread read load |
| **pipelining** | a client sending its next request before the previous one has been answered |
| **session expiry** | removing old sessions so the session table doesn't grow forever |

### Why exactly-once needs dedup: an example

```
client c1:  PUT x=1 (seq 7) ──► leader appends, commits, applies: x=1
                                 reply is LOST in the network
client c2:  PUT x=2 ──────────► applied: x=2   (c2 gets "ok")
client c1:  no answer, so it retries PUT x=1 (seq 7)
   without dedup:  applied AGAIN → x=1        c2's completed write silently undone ✗
   with dedup:     session says "c1 already ran seq 7" → return the saved reply, x stays 2 ✓
```

That's why PUT is not really idempotent in a system with several clients: running it twice can undo
someone else's write that happened in between.

## 1. What M4 builds

- Client sessions + dedup in the state machine (exactly-once writes, thesis §6.3).
- A client that retries with the **same** seq, follows leader hints, and tries another node on timeout.
- ReadIndex reads (thesis §6.4), confirmed with a round counter carried on heartbeats.
- A linearizability checker (invariant 7) and a history recorder in the simulator.
- Lossy client links (requests and replies dropped, duplicated, delayed), so retries really happen.
- Three deliberate bugs that the checker must catch.

## 2. What M4 skips, and why

None of the skipped items affects **safety**: with them missing, no write is lost or applied twice, and
no read is stale. Each is either an optimisation or a production concern that only matters with huge
numbers of clients or heavy read load. Each is also listed in `DEVIATIONS.md`.

### 2.1 Session expiry (thesis §6.3.2)

**What it is.** Every client that ever talked to the cluster has a row in the session table. In
production, clients come and go (web servers restart, phones disconnect), so the table would grow
forever. Expiry deletes sessions that have been idle for a while.

**Why it's hard.** The session table is part of the replicated state machine, so **every replica must
delete exactly the same sessions at exactly the same log index**. Otherwise one replica deduplicates a
retry and another re-executes it, and the replicas diverge. So expiry can't use each node's own clock.
The thesis's fix: the leader writes its clock time into each log entry, and replicas expire sessions
using that logged time, which is identical everywhere. A client whose session expired must then get a
clear "session expired" error, because the cluster can no longer tell whether its retry already ran.

```mermaid
sequenceDiagram
    participant C as client c1
    participant R1 as replica A (own clock)
    participant R2 as replica B (own clock)
    Note over R1,R2: WRONG: each replica expires by its own clock
    Note over R1: clock says c1 idle 61 s → delete session
    Note over R2: clock says c1 idle 59 s → keep session
    C->>R1: retry PUT x=1 (seq 7), applied at index 90
    Note over R1: no session → executes again
    Note over R2: session → returns saved reply
    Note over R1,R2: replicas now disagree on x: State Machine Safety broken
```

**Why we skip it.** Our clients are a small fixed set, so the table stays tiny. Doing it right needs
leader timestamps in entries, an expiry rule applied at apply time, and a new error path, for no
correctness gain here.

**What we give up.** Memory grows with the number of distinct clients ever seen. That would be a
problem with millions of short-lived clients.

### 2.2 RegisterClient (thesis §6.3)

**What it is.** Before its first request, a client asks the cluster to register it. That is a log entry,
and the entry's index becomes the clientId, which guarantees it is unique.

**Why we skip it.** Clients choose their own ID instead (1, 2, 3 in the simulator; a random 64-bit ID in
production, where a collision is about as likely as a disk failing silently). It saves a log entry and a
round trip per client.

**What we give up.** A guaranteed-unique ID, and the natural place to start expiry timers. Neither
matters without session expiry.

### 2.3 Lease-based reads (thesis §6.4.1)

**What it is.** ReadIndex costs one heartbeat round per read batch, to prove the leader is still
leader. A lease skips that. Followers promise not to elect anyone else for an election timeout after
hearing from the leader, so the leader assumes "for the next X ms I'm certainly still leader" and
answers immediately.

**Why we skip it.** It makes **safety depend on clocks**, which the project brief forbids ("Safety must
NEVER depend on clocks or timing"). If the leader's clock runs slow, or the leader pauses (garbage
collection, VM stall) past its lease, a new leader may already exist and have accepted writes, and the
old leader serves a stale read:

```mermaid
sequenceDiagram
    participant C as client
    participant L1 as old leader (paused)
    participant L2 as new leader
    Note over L1: takes a lease until t=100<br/>then a GC pause freezes it
    Note over L2: elected at t=150, commits PUT x=2
    Note over L1: resumes, its clock wrongly says t=90<br/>"my lease is still valid"
    C->>L1: GET x
    L1-->>C: x=1   ✗ stale: x=2 had already committed
```

ReadIndex has no such failure: a deposed leader can't get a majority to acknowledge its old term, so it
can't answer at all.

**What we give up.** About one network round trip per read batch. A good interview line: *"I chose
ReadIndex over leases because leases need bounded clock drift; ReadIndex keeps safety timing-free."*

### 2.4 Reads on followers (thesis §6.4)

**What it is.** A follower asks the leader for the current read index, waits until it has applied up to
that index, then answers from its own copy. Reads are spread across all nodes instead of all hitting
the leader.

**Why we skip it.** Followers reject reads and point the client to the leader, the same as writes. That
is simpler and just as correct. Read load only matters at high traffic, and M6 benchmarks will show
whether it does here.

**What we give up.** Read scalability, since the leader serves every read. This is the easiest skipped
item to add later: it reuses the ReadIndex machinery plus one request/response message.

### 2.5 More than one request in flight per client (pipelining)

**What it is.** A client sends requests 6, 7 and 8 without waiting for 5 to be answered, for throughput.

**Why we skip it.** With one request at a time, dedup needs only the client's **last** seq and its saved
reply: anything equal is a duplicate, anything smaller is stale. With pipelining, requests can arrive
and commit out of order, so the session must keep a window of seqs and replies, and the client must
tell the cluster which replies it has received so old ones can be dropped. That's a lot more state and
many more edge cases.

**What we give up.** Per-client throughput. A busy application can get the same effect by using
several clients.

## 3. Summary

| Skipped | Category | Safety affected? | Cost of skipping | Effort to add later |
|---|---|---|---|---|
| Session expiry | production scale | no | memory grows with the number of clients ever seen | high |
| RegisterClient | production scale | no | IDs unique by randomness, not by construction | low |
| Lease reads | performance | no (and adding it would *risk* safety) | one round trip per read batch | medium |
| Follower reads | performance | no | the leader serves all reads | low |
| Pipelining | performance | no | one request in flight per client | high |

### 3.1 How the skip list was decided

The rule used, in order:

1. **Anything safety needs is built, fully.** If leaving it out could lose a write, apply one twice or
   return a stale read, it is in M4: sessions + dedup, ReadIndex with all its rules, the client's
   same-seq retry, and the checker that proves all of it.
2. **Anything that only makes it faster or bigger is skipped,** as long as adding it later doesn't mean
   redesigning what exists. Each skipped item fits into the current design as an add-on.
3. **Anything that would make safety depend on clocks is refused,** even if it's faster (lease reads).
   The brief says safety must never depend on timing.

```mermaid
flowchart TD
    F["a feature from thesis chapter 6"] --> Q1{"without it, can a client<br/>see a wrong answer?"}
    Q1 -- yes --> B["BUILD in M4<br/>sessions, dedup, ReadIndex,<br/>same-seq retries, checker"]
    Q1 -- no --> Q2{"does it make safety<br/>depend on clocks?"}
    Q2 -- yes --> R["REFUSE<br/>lease reads"]
    Q2 -- no --> Q3{"needed at this project's scale<br/>(5 clients, 3-5 nodes)?"}
    Q3 -- no --> S["SKIP, list in DEVIATIONS<br/>expiry, RegisterClient,<br/>follower reads, pipelining"]
    Q3 -- yes --> B
```

### 3.2 Interview answers: "why did you skip X?"

Each item has a short answer you can say in about 30 seconds, the follow-up questions an interviewer is
likely to ask with answers, and how you would build it. The pattern of a good answer is always:
**what it is → why it isn't needed for correctness → what it costs → how I'd add it.**

**The opening answer (if asked "what did you leave out of client handling?")**

> "I built everything chapter 6 of Ongaro's thesis needs for correctness: client sessions so retries
> are exactly-once, ReadIndex for linearizable reads without going through the log, and a
> linearizability checker that verifies client histories over thousands of chaos runs. I skipped five
> things, all either performance or production-scale features: session expiry, RegisterClient, lease
> reads, follower reads and pipelining. None of them changes whether an answer is correct, and each one
> fits the current design as an add-on. Lease reads I skipped on purpose, not just for time: they make
> safety depend on bounded clock drift, and my design rule was that safety never depends on timing."

---

#### K1. Session expiry

> **30 seconds:** "The session table maps each clientId to its last seq and reply, so retries are
> deduplicated. Without expiry it grows by one row per client ever seen. With 5 simulated clients that
> is 5 rows, so it doesn't matter here. Doing it correctly is subtle: the table is replicated state, so
> every replica must expire the same session at the same log index. You can't use local clocks; the
> leader has to put a timestamp in log entries and replicas expire based on that. I'd rather leave it
> out than add a version that could make replicas diverge."

| Follow-up | Answer |
|---|---|
| Why not just delete sessions idle for 60 s on each node? | Node clocks differ. Replica A deletes c1's session at index 90, replica B at index 95. A retry applied at index 92 is re-executed on A and deduplicated on B: the replicas diverge, which breaks State Machine Safety. Expiry must be a deterministic function of the log. |
| How does the thesis do it? | §6.3.2: the leader stamps each entry with its current time. When applying an entry, each replica uses that logged time to expire sessions idle longer than a timeout. Every replica sees the same timestamps in the same order, so they all expire at the same index. Leader clocks can still jump, but that only affects *when* sessions expire, not agreement between replicas. |
| What happens to a client whose session expired? | It must get a "session expired" error, not a normal answer. The cluster no longer knows whether its last request ran, so silently running the retry could apply it twice. The client must surface "unknown outcome" to the application. |
| What's the risk of setting the timeout too low? | A slow client (a long GC pause, a network outage) loses its session and its retry gets "expired" instead of being deduplicated. Higher timeout = more memory, fewer such errors. |
| How would you build it? | A `timestamp` field on log entries set by the leader; at apply, `KvStateMachine` drops sessions with `lastActive < entryTime - timeout`; a `KvResult.SessionExpired`; snapshot v3 stores `lastActive`; a mutation that expires by local clock, which the replica-state checker must catch. |

#### K2. RegisterClient

> **30 seconds:** "In the thesis, a client registers first: a log entry whose index becomes its unique
> clientId. I let clients pick their own id. In the simulator that's 1 to 5, and in production it would
> be a random 64-bit number, where a collision is around 1 in 2^64 per pair. Registration mainly matters
> together with session expiry, because it gives the cluster a place to start tracking a client's
> lifetime. Since I skipped expiry, it adds a log entry and a round trip per client for no benefit."

| Follow-up | Answer |
|---|---|
| What goes wrong if two clients share an id? | Their sequence numbers collide. Client B's seq 7 would be treated as a duplicate of client A's seq 7 and get A's saved reply. That's a correctness bug, which is why the id must be unique: by randomness (64 bits) or by construction (registration). |
| Why does registration "guarantee" uniqueness? | The id is the log index of the registration entry, and each index holds exactly one committed entry, by Log Matching and State Machine Safety. |
| How would you build it? | A `Register` command; the state machine creates a session keyed by the entry's index and returns it; `ClientSession` sends it before its first request; requests with an unknown clientId get `SessionExpired`. About 50 lines plus tests. |

#### K3. Lease-based reads (the most important one to answer well)

> **30 seconds:** "ReadIndex confirms leadership with one heartbeat round per batch of reads. A lease
> avoids that round: the leader assumes nobody else can be elected for an election timeout after its
> last majority ack, so it answers immediately. But that assumption only holds if clocks run at about
> the same speed and the process doesn't pause. If the old leader stalls in a GC pause past its lease, a
> new leader can commit writes, and the old one wakes up and serves a stale read. My rule was that
> safety never depends on timing, so I used ReadIndex. The cost is one round trip per read *batch*, not
> per read, because concurrent reads share a round."

| Follow-up | Answer |
|---|---|
| Who uses leases in practice? | etcd offers both (`ReadOnlySafe` = ReadIndex is the default, `ReadOnlyLeaseBased` is optional). TiKV uses lease reads for speed and relies on bounded clock drift. Spanner uses TrueTime, GPS and atomic clocks, which bound clock uncertainty explicitly. |
| How much faster are leases? | A read skips one majority round trip, a few milliseconds in one datacenter. With batching, ReadIndex pays it once per batch, so under load the difference shrinks. M6 benchmarks could measure it. |
| Why is ReadIndex safe even when the old leader pauses? | After it resumes, it must still get a majority to echo a read round **in its own term**. If a new leader exists, a majority has moved to a higher term, so they reply with that term and the old leader steps down and rejects its pending reads. No timing involved. (Seed 4811, §15, is a bug in exactly this check, found by the simulator.) |
| How would you make leases safer? | Lease duration = election timeout minus a clock-drift margin; the lease starts when the heartbeat was *sent*, not acked; use a monotonic clock; plus CheckQuorum (M5), so a leader cut off from the majority steps down. A GC pause longer than the margin still breaks it, which is the core problem. |
| Would your simulator catch a broken lease? | Yes. A process pause is one of the injected faults, and `READ_WITHOUT_QUORUM_CHECK` (which behaves like an infinite lease) is caught in 75 of 100 seeds. |

```mermaid
flowchart LR
    subgraph RI["ReadIndex (built)"]
        A1["read arrives"] --> A2["readIndex = commitIndex"] --> A3["heartbeat round:<br/>majority echoes the round<br/>in MY term"] --> A4["wait applied ≥ readIndex"] --> A5["answer"]
    end
    subgraph LE["Lease read (refused)"]
        B1["read arrives"] --> B2{"now < lease end?<br/>(my clock)"} -- yes --> B5["answer immediately"]
    end
```

The only difference is box A3 against box B2: a message proof against a clock assumption.

#### K4. Reads on followers

> **30 seconds:** "With ReadIndex, a follower can serve a linearizable read too: it asks the leader for
> the current read index, the leader confirms leadership with its round, the follower waits until it
> has applied that index, then answers locally. That spreads read *work* across nodes. I skipped it
> because it's a pure scaling feature: followers reject reads with a leader hint, which is just as
> correct. It's the easiest skipped item to add, because it reuses the existing ReadIndex machinery plus
> one request/response message."

| Follow-up | Answer |
|---|---|
| Why can't a follower simply answer from its own state? | It may be behind: a write the leader committed and acknowledged may not have reached it yet. A client that wrote x=2 and then reads x=1 from a lagging follower sees a stale read. The follower needs the leader's commit index, confirmed by a quorum round, before it may answer. |
| Does it reduce load on the leader? | Partly. The leader still runs a round per batch, but it no longer reads the state machine or sends the value. For large values or expensive queries, that's most of the work. |
| What about "stale reads are OK" reads? | Some systems offer serializable or bounded-staleness reads straight from a follower (etcd's `--consistency=s`). Not linearizable, but cheap. A product decision, not needed here. |
| How would you build it? | A `ReadIndexRequest(readId)` → `ReadIndexResponse(readId, readIndex)` message pair; the leader treats it as one more pending read in its round; the follower holds the read until `appliedIndex ≥ readIndex`, using the same `NodeDriver` code path; a mutation where the follower skips the wait. |

#### K5. More than one request in flight per client (pipelining)

> **30 seconds:** "Each client has one operation in flight. That makes dedup simple: the session keeps
> only the last seq and its reply, so equal means duplicate and lower means stale. With pipelining,
> seq 6, 7 and 8 can be in flight together and commit in any order, so the session must keep a window
> of replies, and the client must tell the cluster which replies it already received so the window can
> shrink. The thesis does this with a 'lowest seq without a response' field. It's a lot of state and
> edge cases for per-client throughput, and an application can get the same throughput by using several
> clients."

| Follow-up | Answer |
|---|---|
| Why does one-in-flight make dedup trivial? | The client never sends seq n+1 before it has seq n's answer. So when n+1 arrives, n's reply will never be needed again and can be replaced. One row per client is enough. |
| What breaks if you pipeline with the current table? | Seq 8 is applied before a retry of seq 7. The table now says lastSeq = 8, so the retry of 7 gets `Stale` instead of its real answer. The client never learns whether 7 ran. |
| How would you build it? | The session holds a map seq → reply; each request carries `ackedBelow` (the lowest seq without a response); the state machine drops replies below it; a request below the window gets `Stale`. The checker already handles concurrency, but the client must allow overlapping operations, and the history recorder records them as concurrent. |
| Does pipelining change ordering guarantees? | Yes, an important subtlety: two pipelined writes from one client may be applied in a different order than sent if they go through different leaders after a failover. If the application needs per-client FIFO order, the state machine must apply seq n+1 only after n (buffer or reject). |

### 3.3 One-line answers to memorize

| Question | One line |
|---|---|
| Why skip session expiry? | Unbounded table is fine for 5 clients; correct expiry needs log timestamps so replicas expire identically. |
| Why skip RegisterClient? | Random 64-bit ids are unique in practice; registration only pays off with expiry. |
| Why no lease reads? | They make safety depend on clocks and pauses; ReadIndex keeps safety timing-free at one round trip per batch. |
| Why no follower reads? | A scaling feature; it reuses ReadIndex plus one message, easy to add when benchmarks show the leader is the bottleneck. |
| Why one request in flight? | Dedup needs only the last seq; pipelining needs a reply window and client acks, for throughput several clients already give. |
| What did you not skip? | Anything safety needs: exactly-once writes, linearizable reads, and a checker that proves both under chaos. |

## 4. The decisions you approved (M4-A to M4-F)

| # | Decision | In one line |
|---|----------|-------------|
| M4-A | Client model | A pure `ClientSession` in `raft-client`; 5 closed-loop simulated clients on it; lossy client links |
| M4-B | ReadIndex | A `readRound` number rides on AppendEntries/InstallSnapshot and is echoed back; a majority echo confirms leadership |
| M4-C | Sessions | `clientId → (lastSeq, reply)` inside `KvStateMachine`, decided at apply time, in snapshots and the state hash |
| M4-D | Checker | Wing & Gong search with Lowe's memo, split per key, unknown operations optional, step budget |
| M4-E | History | One record per client operation (not per attempt); every written value is unique |
| M4-F | Mutations | Skip dedup, read without quorum check, read before the current-term commit; leader-targeted faults; controls |

Full text, with rejected alternatives: DESIGN.md "M4".

The whole path of one write and one read through the layers:

```mermaid
flowchart TB
    subgraph C["raft-client: ClientSession (pure)"]
        W["write(cmd): seq+1<br/>retry = same request"]
        R["read(key): no seq"]
    end
    subgraph N["leader node"]
        DRV["NodeDriver"]
        CORE["RaftNodeCore"]
        KV["KvStateMachine<br/>data + sessions"]
    end
    W -- "ProposeCommand" --> DRV
    R -- "read(readId, Get key)" --> DRV
    DRV --> CORE
    CORE -- "append, replicate, commit" --> CORE
    CORE -- "committed entries" --> DRV
    DRV -- "apply: dedup by (clientId, seq)" --> KV
    CORE -- "ReadReady(readId, readIndex)<br/>after a majority echoed the round" --> DRV
    DRV -- "query once lastApplied ≥ readIndex" --> KV
    DRV -- "answer" --> C
```

## 5. Invariant 7: linearizability, in plain words

**The rule.** Every operation has an interval: from the moment the client sent it (invoke) to the moment
the client got the answer (return). Linearizable means you can put one dot inside every interval, the
moment it "really happened", such that reading the dots left to right gives a legal single-machine
history: every read returns the latest write before its dot, every PUT returns the value it replaced,
and so on.

Two consequences matter most:
- If operation A **returned before** B was **invoked**, A's dot is before B's dot. Real-time order is
  respected. That is exactly what a stale read breaks.
- If A and B **overlap**, either order is allowed.

Timeline of a stale read (each bar is an interval, `●` a possible dot):

```
time ─────────────────────────────────────────────────────────►
c1  PUT x=1  |──●──|                                     returns (prev: none)
c2  PUT x=2           |───●───|                          returns (prev: 1)
c3  GET x                          |──────|  → 1   ✗  no dot works: x=2 finished before c3 began
c4  GET x             |─────────────────────| → 1  ✓  overlaps PUT x=2: its dot can go before it
```

c3 is the bug ReadIndex exists to prevent (a deposed leader answering from old state); c4 is fine.

**Unknown outcomes.** An operation whose answer never arrived (the run ended, or every reply was lost) may
have happened, at any time after its invocation, or not at all. The checker treats its return time as
+∞ and accepts any output for it.

**Why per key.** Each key is an independent register, and linearizability is *local*: a history is
linearizable if and only if each key's sub-history is (Herlihy & Wing). Checking 5 small histories is
far cheaper than one big one.

## 6. Client sessions and dedup (thesis §6.3)

**The problem.** A client can't tell "my request was lost" from "my request ran, but the reply was
lost". It must retry, and a retry of a request that already ran would run it twice (the example in §0).

**The fix, in two halves:**
1. The **client** numbers its requests (`seq` = 1, 2, 3...) and **re-sends the same seq** on every retry.
2. The **state machine** remembers, per client, the last seq it executed and that request's reply:

```mermaid
flowchart TD
    A["apply(index, KvRequest(clientId, seq, cmd))"] --> Z{"clientId == 0?"}
    Z -- "yes: no session" --> X["execute, return the result"]
    Z -- "no" --> S{"compare seq with<br/>session.lastSeq"}
    S -- "equal: a duplicate" --> D["return the SAVED reply<br/>do not execute"]
    S -- "smaller: an old copy" --> ST["return Stale(lastSeq)<br/>do not execute"]
    S -- "larger, or no session yet" --> E["execute<br/>save (seq, reply) as the session"]
```

A retry after a lost reply, end to end:

```mermaid
sequenceDiagram
    participant C as client c1
    participant L as leader
    participant SM as state machine (every replica)
    C->>L: PUT x=1 (c1, seq 7)
    L->>SM: commit + apply at index 40
    Note over SM: executes, session c1 = (7, reply "prev: none")
    L--xC: reply lost
    Note over C: timeout, retry with the SAME seq
    C->>L: PUT x=1 (c1, seq 7)
    L->>SM: commit + apply at index 45 (a second log entry)
    Note over SM: seq 7 == lastSeq 7, duplicate: return the saved reply, x unchanged
    L-->>C: "prev: none" (the original answer)
```

Notice that the duplicate **is** in the log twice (indexes 40 and 45). Dedup happens at **apply** time,
not at the leader's door, because only applying is deterministic on every replica. The leader can't
know whether index 40 will commit when the retry arrives, and a new leader may never have seen it.

**Why the session table must be replicated state.** Every replica must make the same decision for the
same entry. So the table travels in snapshots (format v2) and is part of `stateHash`, which the replica
checker compares. A replica restored from a snapshot without sessions would re-execute a retry that the
others answer from their sessions, and the replicas would diverge.

**`Stale`.** With one request in flight per client, a smaller seq can only be an old copy delayed in the
network (a long-delay duplicate) that arrives after the client has moved on. Nobody waits for it, so
`Stale` is just "ignored, safely". Without dedup this old copy would execute *late*, the second way the
SKIP_DEDUP mutation is caught.

**Client 0.** `clientId = 0` means "no session": never deduplicated. Read queries use it, and so do tools
and tests that don't care.

Code: `KvStateMachine.apply` (`raft-statemachine/.../KvStateMachine.java:52`), snapshot v2 in
`KvCodec.encodeSnapshot` / `decodeSnapshotState`.

## 7. The client: `ClientSession` (raft-client)

A pure state machine, like the core: no network, no clock. The caller sends each `Attempt`, schedules
its timeout, and feeds back replies (`Reply.Ok`, `Reply.NotLeader(hint)`, `Reply.Retry`) and timeouts.
It answers with a `Decision`: `Send(attempt)`, `Completed(result)` or `Ignore`.

```mermaid
stateDiagram-v2
    [*] --> Idle
    Idle --> InFlight: write(cmd) seq+1, or read(key)
    InFlight --> InFlight: NotLeader(hint) on the latest attempt, go to the hint at once
    InFlight --> InFlight: NotLeader(no hint), back off, try another node
    InFlight --> InFlight: Retry (Lost / Unknown), back off, same node, SAME request
    InFlight --> InFlight: timeout of the latest attempt, try another node, SAME request
    InFlight --> Idle: Ok from ANY attempt of this operation
    InFlight --> InFlight: anything about an older attempt, ignored
```

The rules that make it correct:
- **Same request on every retry.** Same clientId, seq and command bytes, so dedup can recognise it.
- **Any attempt's `Ok` completes the operation.** All attempts carry the same request, so they all get
  the same answer (the first execution's reply, through the session).
- **Only the latest attempt's failure causes a retry.** Otherwise one operation could fan out into many
  parallel attempts.
- **Leader guess.** The node that answered is tried first next time; a rejection's hint updates it; a
  timeout clears it.

Code: `ClientSession.onReply` (`raft-client/.../ClientSession.java:127`), `onTimeout` (`:151`).

## 8. ReadIndex: linearizable reads without the log (thesis §6.4)

Before M4 a read was a `Get` entry in the log: correct, but it cost an fsync and a replication round per
read. ReadIndex gives the same guarantee for one heartbeat round per **batch** of reads, with no disk
write.

**The four steps, and what breaks without each:**

| Step | What the leader does | Without it |
|---|---|---|
| 1 | Wait until it has committed an entry of **its own term** (the no-op from §8 of the paper) | A new leader's `commitIndex` can be behind writes the old leader already committed and acknowledged. The read misses them. (Mutation READ_BEFORE_CURRENT_TERM_COMMIT.) |
| 2 | `readIndex = commitIndex` | (this is the point the read is ordered at) |
| 3 | Confirm it is **still the leader**: a majority must answer a heartbeat sent **after** the read arrived | A leader cut off by a partition, or paused, doesn't know a newer leader exists and answers from old state. (Mutation READ_WITHOUT_QUORUM_CHECK.) |
| 4 | Wait until `lastApplied ≥ readIndex`, then read the state machine | The state machine may not have applied the writes the read must see yet. |

**Why step 3 works, without clocks.** A follower that answers our heartbeat *in our term* had not
granted its vote to any newer candidate at that moment. A newer leader needs a majority, and our
majority overlaps every other majority, so at the moment of the echo no newer leader could have
committed anything. Our `commitIndex` from step 2 was therefore still the latest commit point when the
read arrived. The read is ordered at that point, which lies inside its interval.

**How "a heartbeat sent after the read" is recognised: the read round.**

```mermaid
sequenceDiagram
    participant C as client
    participant L as leader (round 6)
    participant F1 as follower 1
    participant F2 as follower 2
    C->>L: read k (readId 31)
    Note over L: own-term entry committed: yes<br/>readIndex = commitIndex = 120<br/>start round 7
    L->>F1: AppendEntries(..., readRound 7)
    L->>F2: AppendEntries(..., readRound 7)
    F1-->>L: response(term ok, readRound 7)
    Note over L: ackedRound: self 7, F1 7, F2 6<br/>majority has 7, so release round ≤ 7
    Note over L: ReadReady(31, readIndex 120)
    Note over L: driver: lastApplied ≥ 120? then query
    L-->>C: value of k
    F2-->>L: response(readRound 7), late, harmless (max)
```

Details that make it robust:
- The round is **echoed even by a rejection** (`success = false`) in our term: a log mismatch still proves
  the follower accepts our term. But a rejection of a request from an **older term** echoes nothing: it
  is stamped with the follower's newer term, and an old term's round number would pass for a current
  ack. The gate found exactly this bug (§15).
- `ackedRound[peer] = max(old, echoed)`: duplicated and reordered replies can't move it backwards, and an
  echo of an *older* round never counts for a newer read.
- **Batching:** at most one round in flight. Reads that arrive meanwhile wait, then share the next round,
  so 100 reads cost one round, not 100.
- **Lost rounds:** every heartbeat carries the current round number, so a lost round is re-sent within one
  heartbeat interval.
- **Stepping down** (any higher term) rejects every pending read; the client retries at the new leader.

A deposed leader can't answer at all, so it can't answer wrongly:

```mermaid
sequenceDiagram
    participant C as client
    participant Old as old leader (term 3, cut off)
    participant New as new leader (term 4)
    Note over Old,New: partition: Old can reach clients but no peer
    New->>New: elected in term 4, commits PUT x=2
    C->>Old: GET x
    Note over Old: starts read round 9<br/>no peer answers in term 3<br/>the read waits
    Note over Old: partition heals
    New->>Old: AppendEntries(term 4)
    Note over Old: higher term, step down<br/>ReadRejected(hint: none)
    Old-->>C: rejected, retry elsewhere
```

Code: `RaftNodeCore.onReadRequested` (`raft-core/.../RaftNodeCore.java:264`), `serviceReads` (`:286`),
`rejectPendingReads` (`:312`), the echo handling at `:535` and `:712`;
`RoleState.Leader.roundAckedByMajority` (`RoleState.java:95`).

## 9. The driver's half: step 4

`NodeDriver.read(readId, query)` (`raft-node/.../NodeDriver.java:132`) remembers the query and feeds
`ReadRequested` to the core. When `ReadReady(readId, readIndex)` comes back, the read waits in a map
ordered by `readIndex` until the driver's applied index (no-ops included) reaches it. Then
`StateMachine.query(Get key)` answers it and the outcome goes to the read listener as
`ReadOutcome.Ok(readId, readIndex, result)`. `query` changes nothing: no index, no session.

Ready's order (persist → send → apply → notify) means entries applied in the same `Ready` as the release
come first. In practice `readIndex ≤ lastApplied` always holds by then (the core hands out entries up to
`commitIndex` in the same `Ready`), but the driver doesn't rely on that.

## 10. The simulator: closed-loop clients over lossy links

```mermaid
sequenceDiagram
    participant CL as ClientWorkload (c1..c5)
    participant LK as client link (lossy)
    participant N as node (NodeDriver)
    participant H as HistoryRecorder
    CL->>H: invoke(c2, PUT k1=c2-8, t=4210)
    CL->>LK: attempt A (target n2)
    LK--xN: dropped (5%)
    Note over CL: 150 ms later: timeout, attempt B to n3 (same request)
    CL->>LK: attempt B
    LK->>N: arrives (delay 1-10 ms, sometimes 10-50x), maybe twice (2%)
    N-->>LK: NotLeader(hint n1)
    LK-->>CL: reply
    CL->>LK: attempt C to n1 (same request)
    LK->>N: arrives at n1, committed, applied
    N-->>LK: Committed(result)
    LK-->>CL: reply
    CL->>H: complete(c2, Value(prev), t=4391)
```

- **5 clients**, each with one operation in flight, thinking 5–30 ms between operations; **30% reads**
  (ReadIndex), the rest PUT (55% of writes), DELETE (20%), CAS (25%) over 5 keys.
- **Client links** use the peer network's numbers: 5% drop, 2% duplicate, 1–10 ms delay, 1% of messages
  delayed 10–50×. So retries, duplicate deliveries and very late duplicates happen constantly.
- **Each delivered copy** of a request gets its own proposal or read id at the node (two copies of one
  attempt are two proposals), mapped back to the attempt when the outcome returns over the lossy link.
- **History:** one record per operation, from invocation to the answer the client accepted. Operations
  still open at the end are unknown.
- **At the end of each run:** invariant 7 (`Simulation.checkLinearizability`, `Simulation.java:200`),
  then liveness: in the last second of the quiet period every client completed an operation and some
  write completed.

## 11. The linearizability checker

The search (Wing & Gong 1993, with Lowe's memoization, as in Porcupine) walks a time-ordered list of
call and return events:

```mermaid
flowchart TD
    S["entry = first event"] --> Q{"entry is a CALL?"}
    Q -- "yes" --> M{"model accepts this op's<br/>output from the current state?"}
    M -- "yes, and (linearized set + op, new state)<br/>not seen before" --> L["linearize it: push (op, old state)<br/>remove its call and return from the list<br/>entry = first event again"]
    M -- "no, or already seen" --> NX["entry = next event"]
    Q -- "no: a RETURN of an op<br/>not yet linearized" --> B{"stack empty?"}
    B -- "yes" --> F["NOT linearizable"]
    B -- "no" --> U["backtrack: pop the last choice<br/>put its events back<br/>entry = the event after it"]
    L --> E{"list empty?"}
    E -- "yes" --> OK["linearizable"]
    E -- "no" --> Q
    NX --> Q
    U --> Q
```

Why it is correct: an operation may be linearized at any point after its call and before its return.
Reaching a return whose operation isn't linearized yet means the choices so far can't work, so undo the
last one. The **memo** of (which operations are linearized, register state) cuts the search: two
different paths to the same set and the same state have the same future.

A tiny worked example (key x, starts empty):

```
events:  call A(PUT x=1)  call B(GET x → 1)  return A  return B
step 1   at call A: PUT from {} with "prev: none" is legal → linearize A, state x=1
step 2   at call B: GET returns 1 from x=1, legal → linearize B, state x=1
step 3   list empty → linearizable (order A, B)
If B had returned "none": step 2 fails, move on to "return A": A is linearized, fine,
then "return B": B is not linearized → backtrack (undo A), try B first: GET none from {} is legal,
then A: legal → linearizable (order B, A). Both are within the intervals, because they overlap.
```

Practical points:
- **Model** = `KvStateMachine` semantics for one key (`LinearizabilityChecker.step`, `:71`). `Stale` or
  `Invalid` answers are never legal: a correct client never accepts one.
- **Ties:** at equal times calls sort before returns, so the operations count as concurrent (the
  lenient choice; it can only hide a violation by one millisecond, never invent one).
- **Budget:** 20 million steps per run; exceeding it fails the run as "Linearizability undecided".
  In the gate the biggest search took a few thousand steps (§14).
- **Report:** the operation with no legal point, the last 5 operations completed before it began, and
  the operations overlapping it. A real one, from the READ_WITHOUT_QUORUM_CHECK mutation:

```
key k0: not linearizable ... No legal point for:
  c5 Get[key=k0] [9624, 9784] -> c3-13
The last operations that completed before it began:
  c5 Put[key=k0, value=c5-11] [9065, 9557] -> prev c3-13
  c3 Get[key=k0] [9584, 9600] -> c5-11          ← c3 already saw c5-11 ...
Operations overlapping it:
  c5 Get[key=k0] [9624, 9784] -> c3-13          ← ... then c5 read the older c3-13: a stale read
```

Code: `raft-sim/.../LinearizabilityChecker.java` (`checkKey` at `:105`).

## 12. Mutation testing in M4

| Mutation | What it breaks | Config, seeds | Caught by |
|---|---|---|---|
| SKIP_DEDUP | §6.3: state machine re-executes duplicates | chaos, 100 | Linearizability 100 |
| READ_WITHOUT_QUORUM_CHECK | §6.4 step 3 | leader faults, 80% reads, 2 keys, 100 | Linearizability 75 |
| READ_BEFORE_CURRENT_TERM_COMMIT | §6.4 step 1 | leader faults, 50% reads, 1 key, 200 | Linearizability 39 |
| Controls (no mutation) | | batch 1; crash loop; both leader-fault configs: 100 + 100 + 100 + 200 | 0 violations |

Notes:
- **SKIP_DEDUP is invisible to every replica checker.** Each replica re-executes the duplicate
  identically, so logs, applied entries and state hashes all agree. Only the client's view shows that a
  write took effect twice. That is why invariant 7 exists.
- **The read mutations need a leadership change at the right moment.** Under the standard chaos mix they
  were caught in only 7% (no quorum check) and 14% (before the current-term commit) of seeds. The
  `leaderHunting` fault mix aims 70% of faults at the current leader (isolate, pause, crash), the same
  trick as batch size 1 for the Figure 8 mutation in M2. A pause is the classic case: the leader
  resumes, still believes it leads, and finds reads queued in its socket.
- **READ_BEFORE_CURRENT_TERM_COMMIT is the hardest.** It needs a write acknowledged in the last heartbeat
  interval before the leader change (so the followers' `commitIndex` lags), and a read reaching the new
  leader within about one round trip of its election. Hence about 20% of seeds (39–40 of 200 across runs), not more.

## 13. Tests written (first)

| Test class | What it pins down |
|---|---|
| `KvSessionTest` (12) | duplicate returns the saved reply without executing (incl. CAS), Stale, per-client sessions, seq gaps, client 0, seq ≥ 1, sessions in snapshots, hash covers sessions, `query` read-only, rejects writes, SKIP_DEDUP behaviour, out-of-order sessions rejected |
| `ReadIndexTest` (16) | rejection with/without hint, no echo in a rejection of an older term (seed 4811, twice), round started and released only on a majority echo, echo on rejection, duplicate/reordered echoes, batching into the next round, heartbeats carry the round, readIndex = commitIndex at arrival, waiting for the no-op, step-down rejects all, partitioned old leader never serves, both mutations |
| `NodeDriverReadTest` (5) | served from the state machine, waits until applied (no-ops count), apply-before-notify order, rejection with hint, one readId in flight |
| `ClientSessionTest` (11) | same seq on every retry, late success of an older attempt completes, older attempts' failures ignored, replies to finished ops ignored, hints followed at once, back-off without a hint, leader guess, reads carry no seq, one op at a time, unique attempt ids |
| `LinearizabilityCheckerTest` (12) | sequential, stale read, concurrent reads, no going back in time, write applied twice, unknown writes (may/may not, not before invocation), CAS, Stale is illegal, per-key split, budget, and a jqwik property: generated register histories accepted, a corrupted read rejected (300 tries) |
| `MutationSanityTest` (+3, controls +2) | §12 |
| `RegressionSeedsTest` (1) | seed 4811 replayed end to end (§15) |
| `WalTornTailProperties` (+1) | the jqwik counterexample pinned as a test (§16) |
| `ChaosTest` | invariants 1–7 + liveness; guards that timeouts, redirects, dedup hits and unknown operations really happen |

## 14. Results

**Gate:** 5,000 seeds × {3, 5} nodes × {chaos, crash loop} = 20,000 runs, 0 violations of invariants
1–7, vote durability, replica-state agreement, commit liveness and client liveness. Runtime 3 min 46 s
(M3: 2 min 31 s; the extra time is the clients, the history and the checker). The first run failed
once (seed 4811); §15 tells that story. These numbers come from the run after the fix.

| Config | Client ops | Reads | Attempts | Timeouts | Redirects | Dedup hits | Unknown at end | Max checker steps |
|---|---|---|---|---|---|---|---|---|
| chaos, 3 | 2,778,793 | 828,283 | 5,201,465 | 1,275,175 | 1,146,723 | 656,519 | 5,097 | 1,116 |
| chaos, 5 | 3,576,365 | 1,067,595 | 5,799,628 | 1,045,907 | 1,176,405 | 1,181,729 | 8,355 | 1,248 |
| crash loop, 3 | 1,643,026 | 487,377 | 4,580,184 | 1,539,667 | 1,397,413 | 586,035 | 6 | 651 |
| crash loop, 5 | 2,565,638 | 764,252 | 5,226,128 | 1,268,742 | 1,391,491 | 1,424,296 | 176 | 1,017 |

How to read it:
- **About 10.6 million client operations** were checked for linearizability, about 5 million of them
  retried at least once (attempts ≫ ops).
- **Dedup hits: 3.8 million.** Each one is a retry or a duplicated message that would have applied a
  write a second time without sessions (that's what SKIP_DEDUP shows).
- **Unknown at end:** operations still in flight when the run stopped. The checker may place each one
  anywhere after its start, or nowhere.
- **Checker steps:** the largest search over any key in any run was 1,248 steps against a budget of 20
  million. Splitting per key, plus the memo, keeps the search tiny.

`./gradlew build`: 312 tests, green.

## 15. The bug the gate found: an old term's round number passed as a new ack

The first 5,000-seed gate run failed once: **chaos, 5 nodes, seed 4811**, invariant 7, with no mutation
switched on. The report:

```
No legal point for:
  c5 Get[key=k0] [4459, 4812] -> c2-39
The last operations that completed before it began:
  c2 Put[key=k0, value=c2-39] [3931, 3944]
  c5 Put[key=k0, value=c5-38] [4326, 4348] -> prev c2-39     ← c5 itself overwrote c2-39 ...
  ...
  c1 Get[key=k0] [4422, 4444] -> c4-27                       ← ... and others already read newer values
```

A real stale read. The full trace (`-Psim.trace=3000000`) showed who served it: **n2**, the leader of
term 10, cut off with n1 by a partition while n4 led term 12. n2 released the read after n1 echoed round
9. That is only 2 of 5, so how? A temporary debug print of n2's `ackedRound` gave the answer:
`{n1=9, n3=8, n4=8, n5=10}`. **n5 had "echoed" round 10 in term 10, but n2 never sent round 10 in
term 10.**

```mermaid
sequenceDiagram
    participant N2 as n2
    participant N5 as n5
    Note over N2: leader of term 6, read rounds up to 10
    N2->>N5: AppendEntries(term 6, readRound 10)
    Note over N2,N5: this message takes the slow path: delayed 10-50x
    Note over N2: later: leader of term 10, rounds restart at 0
    Note over N5: now in term 10 too, following n2
    Note over N5: the delayed term-6 message finally arrives
    Note over N5: term 6 is older than 10, reject (correct)<br/>reply term = 10, and it echoed readRound 10 (the bug)
    N5-->>N2: AppendEntriesResponse(term 10, success false, readRound 10)
    Note over N2: term 10 = my term, so ackedRound[n5] = max(.., 10)<br/>n5 now counts for every round up to 10
    Note over N2: partitioned from n3, n4, n5, yet a read in round 9<br/>is "confirmed" by self + n1 + n5: stale read
```

**The broken assumption.** "A reply in my term echoing round r proves the follower accepted me after
I sent round r." True only if the request that carried r was also from my term. A rejection of an
*older* term's request carries the follower's *current* term (the protocol requires that, so the old
leader steps down) but an echo from a different term. The round counter restarts with each term, so
round 10 of term 6 and round 10 of term 10 are unrelated numbers.

**The fix** (two lines): a rejection of an older term's AppendEntries or InstallSnapshot echoes round 0.
Now every echoed round comes from a request of the reply's own term. Tests:
- `ReadIndexTest.aRejectionOfAnOlderTermEchoesNoRound` (follower side);
- `ReadIndexTest.anOldTermsRoundCannotConfirmARead` (the leader-side story);
- `RegressionSeedsTest.seed4811StaleTermReadRoundEcho` (the whole run).

All three were checked to fail without the fix. Then the whole gate was re-run from scratch.

**Lessons.**
1. A number that means something only within a term must never cross terms. The paper's own fields
   avoid this by always comparing terms first. A field we added needed the same care.
2. 4,999 of 5,000 seeds and every unit test passed. The bug needed a 10–50× delayed message, a term change
   in between and a partition. That is why the gate runs thousands of seeds with long delays.
3. Without the linearizability checker this bug would be invisible: every replica agreed, and every
   Raft invariant held. Only what a client saw was wrong.

## 16. A test bug found along the way (not in M4 code)

The first full build after the M4 changes failed in an **M3** test, `WalTornTailProperties.garbageAfterACutIsDiscarded`.
jqwik draws new random inputs each run, and this one (seed 4, 52 bytes of garbage, all zeros) had never
been tried. Recovery returned a newer state than the test expected: a vote for `n0` in term 2.

**What happened:** the cut tore a HardState record in the middle, and every byte after the cut in that
record happened to be zero (the vote is for node 0). The "garbage" was 52 zeros, so it rebuilt the
record **byte for byte**, CRC included. Recovery can't tell, and shouldn't: the bytes on disk *are* that
record. The test's expectation was wrong, not the WAL.

**Fix:** the expected state is now taken at "the cut plus however many garbage bytes equal the original
bytes", and the failing input is pinned as a regression example (`zeroGarbageThatRebuildsTheTornRecordIsKept`).
Lesson: a property test's *oracle* can be wrong too; when a property fails, first check whether the
claim or the code is at fault.

## 17. Shortcuts and what is left for later

- **K1–K5** (§2, with interview answers in §3.2): session expiry, RegisterClient, lease reads, follower
  reads, pipelining. Not built, on purpose; none affects safety.
- **H4:** the read mutations are measured under the leader-targeted fault mix (§12).
- **H5:** invariant 7 is checked at the end of each run, not after every event.
- Removed: **P3** (ReadIndex threw), **H1** (reliable client links), **S4** (`Unknown` outcomes could
  not be retried safely; they now retry with the same seq).
- M5 will put a network client around `ClientSession` and a client port on the node.

## 18. Study questions (with answers)

Try each one before reading the answer.

**Q1. Why does dedup happen when an entry is applied, not when the leader receives the request?**
<details><summary>Answer</summary>

Only applying is deterministic on every replica. When a retry reaches the leader, the first copy may be
in the log but not yet committed. It might never commit, and a new leader might not have it at all. If
the leader dropped the retry, a lost first copy would mean the write never happens. At apply time
everyone sees the same committed sequence and makes the same decision.
</details>

**Q2. A client's PUT was applied at index 40 and its retry at index 45. Is the log wrong?**
<details><summary>Answer</summary>

No. Both entries are committed; the second one is answered from the session without executing. The log
holds requests, not effects.
</details>

**Q3. Why must the session table be in the snapshot?**
<details><summary>Answer</summary>

Because a replica restored from a snapshot must make the same dedup decisions as one that applied every
entry. Without the sessions it would re-execute a retry that the others answer from their sessions, and
the replicas would diverge (the replica-state checker would catch that: `stateHash` covers sessions).
</details>

**Q4. ReadIndex step 1: give a concrete history where skipping it returns a stale value.**
<details><summary>Answer</summary>

Leader L1 commits PUT x=2 at index 10, applies it and acknowledges the client, then crashes before its
next heartbeat. The followers still have `commitIndex = 9`. F1 becomes leader with `commitIndex = 9`.
A read arrives before F1's no-op commits; with step 1 skipped, `readIndex = 9`, the round succeeds, and
F1 answers the old x. The client that saw "x=2 done" earlier now reads the old value.
</details>

**Q5. Why does a *rejected* AppendEntries still count as a leadership ack for reads?**
<details><summary>Answer</summary>

The follower answered in our term, so it hasn't moved to a higher term: it accepts us as leader of this
term. The log mismatch is about replication, not leadership.
</details>

**Q6. Why must the heartbeat be sent *after* the read arrived?**
<details><summary>Answer</summary>

An ack to an earlier heartbeat only proves we were leader *then*. A newer leader may have been elected
and committed writes between that ack and the read's arrival. The read round number makes "sent after"
checkable: the read needs echoes of its round or a later one.
</details>

**Q7. Why is the lease approach unsafe without clock assumptions?**
<details><summary>Answer</summary>

The lease says "nobody else can be leader until time T". If the leader's clock runs slow or the process
pauses, it may believe it's before T when a new leader already exists. ReadIndex asks the followers
instead of the clock.
</details>

**Q8. SKIP_DEDUP passed every replica checker. Why?**
<details><summary>Answer</summary>

Every replica re-executes the duplicate in the same way, so the logs, the applied entries and the states
still agree. Replicas agreeing with each other isn't the same as the system being correct for clients.
Only the client history shows that a write took effect twice.
</details>

**Q9. The checker treats unanswered operations as "may or may not have happened". Why is that the only
correct choice?**
<details><summary>Answer</summary>

The client never learned the outcome. A lost reply looks exactly like a lost request. Assuming "it
happened" or "it didn't" would report false violations for histories a correct system can produce.
</details>

**Q10. Why can the checker split the history by key?**
<details><summary>Answer</summary>

Linearizability is local (Herlihy & Wing): a history is linearizable if and only if the sub-history of
each object is. Our objects are the keys. Splitting turns one huge search into many small ones.
</details>

**Q11. What would break if two clients used the same clientId?**
<details><summary>Answer</summary>

Their seqs would collide: client A's seq 5 would be answered with client B's saved reply for seq 5, or
marked Stale. That is why RegisterClient exists in the thesis, and why we'd use random 64-bit ids in
production (K2).
</details>

**Q12. Seed 4811: why may a rejection carry no read-round echo, while a rejection in the current term
must carry one?**
<details><summary>Answer</summary>

A current-term rejection (log mismatch) answers a request of the same term: it proves the follower
accepted this leader's term after the round was sent. A stale-term rejection answers a request of an
*older* term but is stamped with the follower's *newer* term. The echoed number belongs to the old term's
counter, so the leader would compare numbers from two different counters.
</details>

**Q13. Could a client accept a `Stale` reply?**
<details><summary>Answer</summary>

Not with one request in flight: `Stale` answers a seq *older* than the last executed one, and a
client's current seq is always its newest. It can only reach an older attempt, which the client
ignores. The checker treats a recorded `Stale` as a violation, so a client bug here would be caught.
</details>

## 19. Glossary additions

| Term | Meaning |
|---|---|
| **session table** | `clientId → (lastSeq, saved reply)` inside the state machine |
| **Stale** | the answer to a request older than the client's last executed one; nothing is executed |
| **read round** | a counter on the leader's AppendEntries/InstallSnapshot, echoed back, proving "still leader after this read arrived" |
| **readIndex** | the commit index a read is ordered at; served once applied |
| **attempt** | one try of an operation at one node; an operation can have many attempts, all carrying the same request |
| **closed-loop client** | waits for the answer before starting its next operation |
| **history** | the list of (operation, invoke time, return time, answer) the clients recorded |
| **linearization point** | the instant inside an operation's interval at which it "really happened" |
| **Wing & Gong / Lowe** | the backtracking search for a linearization, with memoization of (linearized set, state) |
| **unknown operation** | one whose answer never arrived; may or may not have taken effect |
| **leader-hunting faults** | a fault mix that aims most faults at the current leader, used for the read mutations |

---

# M5: Hardening (PreVote, CheckQuorum, gRPC, metrics, client API)

**Status:** built and verified (2026-11-25), waiting for the owner's acceptance. §0–§1 were written
before any code; §2 onward at the end of the milestone.

## 0. Words you need first

**Protocol words (PreVote and CheckQuorum)**

| Term | Meaning |
|---|---|
| **disruptive server** | a node that was cut off from the others, kept timing out and raising its term, and on rejoining forces a perfectly healthy leader to step down just because its term is higher |
| **term inflation** | terms climbing far higher than needed because isolated nodes keep starting elections they can't win |
| **PreVote** (thesis §9.6) | a dry run before an election: "would you vote for me in term T+1?" The node does **not** raise its term or persist anything. Only after a majority says yes does it start a real election |
| **pre-candidate** | the new role a node has while it waits for pre-vote answers. Like a candidate, but its term is unchanged |
| **CheckQuorum** (thesis §6.2) | a leader that hasn't heard from a majority within one election timeout steps down by itself. Without it, a leader cut off with a minority keeps believing it leads |
| **minority leader** | a leader on the small side of a partition. It can't commit anything, but without CheckQuorum it keeps accepting client requests that then time out |
| **leader stickiness** (thesis §4.2.3) | a node that heard from a live leader recently (less than the minimum election timeout ago) refuses to vote for anyone else. Combined with CheckQuorum, so a leader that loses its majority does step down |
| **asymmetric (one-way) partition** | A can send to B but B can't send to A. The tricky case: one side thinks everything is fine |
| **liveness trap** | a situation where no rule is broken, yet the cluster can't make progress (for example, no node can win an election). PreVote alone, without CheckQuorum, has one: the 2020 Cloudflare outage on etcd |
| **feature flag** | a config switch (`preVote`, `checkQuorum`) so the same code can run with and without a feature, and the two can be measured against each other |

**Networking words (gRPC)**

| Term | Meaning |
|---|---|
| **RPC (remote procedure call)** | calling a function on another machine as if it were local: the arguments are sent over the network, and the result comes back |
| **gRPC** | Google's RPC framework. It runs over HTTP/2 and generates client and server code from a schema |
| **Protocol Buffers (protobuf)** | a compact binary format plus a schema language (`.proto` files). You describe each message once, and code generators produce the Java classes |
| **schema** | the description of every message's fields and their types. Both sides compile against the same schema, so they agree on the bytes |
| **HTTP/2** | the HTTP version gRPC uses: many requests and streams multiplexed over one TCP connection |
| **stream (client-streaming RPC)** | one long-lived call over which the client sends many messages. We open one per peer and push every Raft message through it |
| **bounded queue** | a queue with a maximum size. When it's full, new messages are dropped instead of using unlimited memory |
| **backpressure** | what happens when a receiver is slower than the sender. Our answer is to drop, which Raft already tolerates, because it retries through heartbeats |
| **reconnect** | when a stream breaks (peer restarted), open a new one. Messages in flight are lost, which is fine |
| **mapping** | the code that turns our `Message` records into protobuf messages and back |
| **round trip** | a message out and its reply back. Our tests check that `Message → protobuf → Message` gives exactly what went in |

**Node runtime words**

| Term | Meaning |
|---|---|
| **process** | one running program with its own memory. In M5 each node is its own Java process (JVM) |
| **thread** | a line of execution inside a process. Several threads share memory, which is where race conditions come from |
| **event loop** | a single thread that takes events from a queue one at a time and handles each completely before the next. No locks are needed because only this thread touches the Raft state |
| **mailbox** | the queue feeding the event loop. Network messages, client requests and timer ticks all go in here (decision E1a) |
| **ticker** | a timer thread that puts a `Tick` into the mailbox every `tickMs` (for example, 10 ms) |
| **future (`CompletableFuture`)** | a placeholder for a result that arrives later. The HTTP handler waits on one until the write is applied |
| **environment variable** | a setting given to a process from outside, e.g. `RAFT_NODE_ID=2`. `compose.yaml` passes the cluster layout this way |

**Client API words**

| Term | Meaning |
|---|---|
| **HTTP API** | requests like `PUT /kv/x` with a body, answered with a status code and a body. Anything can call it: `curl`, a browser, a script |
| **JSON** | the text format for the request and response bodies: `{"value":"5"}` |
| **status code** | the number in an HTTP response: 200 OK, 404 not found, **421 Misdirected Request** (we use it for "I'm not the leader, try node 2"), 503 unavailable |
| **CLI (command-line interface)** | a program used from the terminal: `raft-cli put x 5` |
| **header** | extra key-value fields on an HTTP request. Ours carry `Client-Id` and `Seq`, so a retried write is deduplicated |

**Metrics and operations words**

| Term | Meaning |
|---|---|
| **metric** | a number the running system reports about itself, collected over time |
| **gauge** | a metric that goes up and down: current term, commitIndex, replication lag |
| **counter** | a metric that only goes up: elections started, leader changes |
| **timer / histogram** | records how long something took, as a distribution (count, sum, percentiles): fsync latency |
| **Micrometer** | a Java metrics library. Code records metrics through it, and it exports them in many formats |
| **Prometheus** | a monitoring system that **scrapes** (fetches) `/metrics` from each node every few seconds and stores the time series |
| **replication lag** | how far a follower is behind the leader: the leader's last log index minus that follower's matchIndex |
| **fsync latency** | how long each fsync takes. It's usually the biggest cost of a write, and M6 benchmarks it |
| **SIGKILL / `kill -9`** | stop a process instantly. No cleanup code runs, nothing is flushed. The harshest crash short of power loss |
| **integration test** | a test of the real pieces together (processes, sockets, disks), slower than unit tests and run separately |
| **Docker image / container** | an image is a packaged program with everything it needs; a container is one running copy of it |
| **docker compose** | starts several containers from one file (`compose.yaml`): our 3-node cluster |
| **volume** | a container's persistent disk. It survives the container being killed, so a restarted node finds its WAL |

### The problem PreVote solves: an example

```
5 nodes, leader L in term 4, everything healthy.
n5's network cable is pulled for 10 seconds.

WITHOUT PreVote
  n5 hears nothing, so it times out again and again: term 5, 6, 7 ... 40 (it can never win, it's alone)
  cable back: n5 replies to L's heartbeat with term 40
  L sees a higher term, so it steps down. Everyone goes to term 41 and holds a new election.
  The cluster was healthy the whole time, yet it lost its leader for an election's worth of time.

WITH PreVote
  n5 times out and asks "would you vote for me in term 5?" Nobody answers (cut off), so it stays in term 4
  and keeps asking.
  cable back: the others answer "no, we heard from L just now" (stickiness). n5 is still in term 4,
  L's heartbeat reaches it, and it simply follows L again. No election, no lost leader.
```

## 1. What M5 builds

- **PreVote, CheckQuorum and leader stickiness** in the pure core, each behind a config flag. Measured
  in the simulator with the flags on and off.
- **gRPC transport:** a `raft.proto` schema, a mapping to our `Message` records, one stream per peer with
  a bounded queue.
- **A real node (`raft-server`):** `main`, a single-threaded event loop, a ticker, the file WAL on the
  real disk, configured from environment variables.
- **A client API:** HTTP/JSON with a 421 redirect, and a `raft-cli` built on the same `ClientSession`
  the simulator verified.
- **Metrics** with Micrometer + Prometheus at `/metrics`.
- **kill -9 tests** on 3 real JVMs, checked by the same linearizability checker, plus a Dockerfile so
  `docker compose up` runs a cluster.

## 2. PreVote: ask before you raise your term

### 2.1 The rule

Plain Raft (Figure 2): when the election timer fires, a follower **immediately** does `currentTerm++`,
votes for itself, persists both and sends RequestVote. A raised term never goes back down. That's the
whole problem: a node that can't win (it's cut off) still raises its term every timeout, and when it
comes back the higher term deposes a healthy leader (§1 example).

PreVote (thesis §9.6) puts a question in front of that step:

```mermaid
stateDiagram-v2
    direction LR
    [*] --> Follower
    Follower --> PreCandidate: election timeout<br/>(term unchanged, nothing persisted)
    PreCandidate --> PreCandidate: timeout again, no majority<br/>(ask again, same term)
    PreCandidate --> Candidate: majority said "yes"<br/>now term++, vote self, persist
    PreCandidate --> Follower: AppendEntries from a leader<br/>or a "no" with a higher term
    Candidate --> Leader: majority of real votes
    Candidate --> Follower: higher term seen
    Leader --> Follower: higher term seen,<br/>or CheckQuorum fails (§3)
```

**Sender** (`RaftNodeCore.startPreVote`, `raft-core/.../RaftNodeCore.java:261`): become `PRE_CANDIDATE`,
reset the timer, send `PreVote(term = currentTerm + 1, lastLogIndex, lastLogTerm)`. `currentTerm` and
`votedFor` don't change, so **nothing needs persisting**: no fsync, and a crash loses nothing.

**Receiver** (`onPreVote`, line 468) says yes only if all three hold:
1. `pv.term > currentTerm`: the proposed term is newer than mine;
2. `!heardFromLeaderRecently()`: I haven't heard from a live leader within an election timeout
   (line 224). This is the part that protects a healthy leader;
3. the candidate's log is at least as up to date as mine (§5.4.1, the same check as RequestVote).

And it **changes nothing** on its side: not its term, not its vote, not its timer.

**Counting** (`onPreVoteResponse`, line 477): a yes counts only if it carries exactly `currentTerm + 1`,
so a late yes from an earlier round can't count. Grants go in a `Set`, so a duplicated message counts
once. With a majority (self included) it calls `startElection()`: the real Figure 2 election.

### 2.2 Why "a yes carries the proposed term, a no carries the receiver's term"

The §5.1 rule "any message with a higher term → adopt it and step down" would break PreVote if it were
applied blindly:

| Message | If we applied "adopt higher term" | So `adoptsTerm` (line 455) says |
|---|---|---|
| `PreVote(term = 8)` arriving at a node in term 7 | the receiver jumps to term 8: exactly the disruption PreVote exists to prevent | never adopt |
| `PreVoteResponse(yes, term = 8)` | the pre-candidate jumps to 8 just because someone *would* vote for it | don't adopt a yes |
| `PreVoteResponse(no, term = 12)` | the pre-candidate learns it's behind: correct | adopt a no |

The last row matters. A node coming back from a partition in term 7, while the cluster is in term 12,
learns term 12 from the first "no", and then follows the leader's heartbeats normally.

### 2.3 A trace

```mermaid
sequenceDiagram
    participant N5 as n5 (was cut off)
    participant N1 as n1 (leader, term 4)
    participant N2 as n2 (follower)
    Note over N5: cut off: timeouts keep firing,<br/>but it stays in term 4
    N5->>N2: PreVote(term 5)
    Note over N2: heard from n1 30 ms ago
    N2-->>N5: no (term 4)
    N1->>N5: AppendEntries(term 4)
    Note over N5: a leader of my term: follow it
    N5-->>N1: success
    Note over N1,N5: no election, no lost leader, term still 4
```

## 3. CheckQuorum and leader stickiness

### 3.1 CheckQuorum: a leader checks that it's still heard

A leader on the minority side of a partition can't commit anything, but in plain Raft it doesn't know
that. It keeps its role, accepts client writes that will never commit, and its clients wait until they
time out. CheckQuorum (thesis §6.2):

- every AppendEntries or InstallSnapshot **reply in the leader's term** puts the sender into
  `recentlyActive` (line 436). A reply, not a send: a reply proves the link works both ways;
- every election timeout (`checkQuorumFails`, line 200): if `recentlyActive + 1 (itself) < quorum`, step
  down; then the set starts over;
- stepping down (`stepDownLostQuorum`, line 213) keeps the **same term** (the vote stays), rejects every
  pending ReadIndex read, and starts the election timer.

```mermaid
sequenceDiagram
    participant L as n1 (leader, term 4)
    participant F2 as n2
    participant F3 as n3
    Note over L,F3: partition: n1 can't reach n2, n3
    L-xF2: AppendEntries (lost)
    L-xF3: AppendEntries (lost)
    Note over L: 150 ms later: recentlyActive = {}<br/>1 < quorum 2 → step down (still term 4)
    Note over F2,F3: n2/n3 time out → PreVote → n2 elected in term 5
    Note over L: clients of n1 now get 421 instead of a timeout
```

### 3.2 Stickiness: why PreVote alone isn't enough

PreVote stops a node from raising its term **while it's cut off**. It doesn't help when a node really
reaches a real election, for example after a restart: its timer fires, it pre-votes, and nodes whose
leader just went quiet for a moment say yes. Or, with PreVote off on one node, its RequestVote arrives
with a higher term. Stickiness (thesis §4.2.3, `onMessage` line 427): with CheckQuorum on, a node that
heard from a live leader within an election timeout **ignores** a higher-term RequestVote entirely. No
reply, and it doesn't adopt the term either.

Why is that safe for liveness? Because of CheckQuorum. If the leader really lost its majority, it steps
down within an election timeout, its followers stop hearing heartbeats, `heardFromLeaderRecently()`
turns false, and votes flow again. The two features need each other:

| | without CheckQuorum | with CheckQuorum |
|---|---|---|
| **without stickiness** | plain Raft: a stale higher term deposes healthy leaders | minority leaders step down, but rejoining nodes still disrupt |
| **with stickiness** | **dangerous**: followers stay loyal to a leader that may no longer be able to lead, and nobody makes it step down | ✓ what we run: loyal while the leader is healthy, released as soon as it isn't |

### 3.3 The asymmetric-partition trap (reasoning, not measured separately)

The dangerous cell is a leader whose **outgoing** links work but whose **incoming** links don't. Its
heartbeats arrive, so followers keep resetting their timers and refusing pre-votes and votes. But it
hears no replies, so it can't commit anything. Nothing in plain Raft or PreVote ever replaces it: the
cluster is stuck with every rule obeyed (a liveness trap). CheckQuorum breaks it: no replies → the
leader steps down → heartbeats stop → the others elect someone who can hear them. Our chaos mix includes
one-way partitions, and the gates' commit-liveness checks pass with both features on.

### 3.4 Unit tests (written first)

`PreVoteTest` (15) and `CheckQuorumTest` (8), in `raft-core/src/test/.../core/`:

| Test | Rule it pins |
|---|---|
| `aTimeoutStartsAPreVoteWithoutChangingTermOrVote` | the sender persists nothing |
| `aMajorityOfPreVotesStartsTheRealElection` | only then term++ and RequestVote |
| `duplicatedAndRejectedPreVotesDoNotMakeAMajority`, `aGrantFromAnEarlierPreVoteRoundDoesNotCount` | counting is per round, a set |
| `anUnansweredPreCandidateRetriesInTheSameTerm` | a cut-off node never inflates its term |
| `aReceiverGrantsWithoutChangingItsOwnState`, `aPreVoteNeverRaisesTheReceiversTerm` | the receiver changes nothing |
| `aReceiverThatHeardFromALeaderRecentlySaysNo`, `aLeaderSaysNoToPreVotes` | stickiness on the PreVote side |
| `aReceiverWithAMoreUpToDateLogSaysNo` | §5.4.1 still applies |
| `aStalePreVoteIsRejectedWithTheNewerTermAndThePreCandidateCatchesUp` | a "no" carries the real term |
| `aLeaderThatHearsFromNobodyStepsDownAfterOneElectionTimeout`, `aLeaderThatHearsFromAMajorityStays` | CheckQuorum |
| `repliesFromAnOlderTermDoNotCount` | only current-term replies are evidence |
| `steppingDownRejectsPendingReads` | ReadIndex reads don't hang |
| `aFollowerWithALiveLeaderIgnoresRequestVote`, `aLeaderIgnoresRequestVoteWhileItHasItsQuorum` | stickiness on the RequestVote side |
| `aHigherTermOnAReplyStillDeposesALeader` | stickiness filters only RequestVote, never §5.1 for other messages |
| `withoutTheFlag...` (two) | flags off = Figure 2 exactly |

## 4. Measuring them: flags on vs off

`HardeningScenarioTest` runs a healthy cluster (reliable network, clients running) and, at 1 s, cuts one
node off from every peer for 3 s (`SimConfig.Scenario`). 100 seeds per row:

| Scenario | PreVote | CheckQuorum | Runs with a new leader | Max term growth | Old leader stepped down after |
|---|---|---|---|---|---|
| isolate a follower, 3 nodes | **on** | on | **0 / 100** | **0** | n/a |
| isolate a follower, 5 nodes | **on** | on | **0 / 100** | **0** | n/a |
| isolate a follower, 5 nodes | off | on | 100 / 100 | +26 | n/a |
| isolate the leader, 3 nodes | on | **on** | 100 / 100 (expected: it's gone) | +2 | **98–204 ms** (p50 122) |
| isolate the leader, 5 nodes | on | **on** | 100 / 100 | +1 | **99–202 ms** (p50 112) |
| isolate the leader, 3 nodes | on | off | 100 / 100 | +2 | 3,001–3,013 ms: only at the heal |
| isolate the leader, 3 nodes | off | on | 100 / 100 | +24 | 98–204 ms, but the cut-off old leader inflates the term |
| mutation `PREVOTE_BUMPS_TERM` | "on" | on | 100 / 100 | +25 | caught: behaves like PreVote off |

How to read it: the step-down time is between one and two election timeouts (150–300 ms here, with
10 ms ticks), because the check runs at the end of each election-timeout window. With CheckQuorum off,
the isolated leader believes it leads for the whole 3 s partition.

### 4.1 They hide other bugs: a finding about our own tests

Turning both features on in the chaos gate changed the M2–M4 mutation catch rates:

| Mutation | Hardening off | Hardening on | Why |
|---|---|---|---|
| `SKIP_UP_TO_DATE_CHECK` (RequestVote) | 89 / 100 caught | **0 / 100** | PreVote's own log check filters stale candidates first, so the broken RequestVote check is never reached |
| … and `PREVOTE_SKIPS_LOG_CHECK` too | | 56 / 100 | with both checks broken, the bug is visible again |
| `PREVOTE_SKIPS_LOG_CHECK` alone | | 0 / 300 (safe) | the real RequestVote check still protects safety: PreVote is a liveness feature |
| `READ_WITHOUT_QUORUM_CHECK` | 76 / 100 | 11 / 100 | CheckQuorum shrinks the window where a deposed leader still thinks it leads, but **doesn't close it** |

Two lessons:
- **Defence in depth masks bugs.** A mutation test must run with the masking layer off, or it passes
  for the wrong reason. The original mutation tests now use `withHardening(false, false)`, and the
  masking itself is pinned as a test (`preVoteMasksTheMissingUpToDateCheckUntilItSkipsItToo`).
- **CheckQuorum is not a safety mechanism for reads.** It runs on a timer, so between "lost the
  majority" and "noticed" there's a window. 11/100 runs still served a stale read without ReadIndex's
  round. That's why ReadIndex stays (`checkQuorumNarrowsButDoesNotCloseTheStaleReadWindow`), and why
  lease reads (which rely on exactly that kind of timing) were refused in M4.

## 5. gRPC transport

### 5.1 The schema and the mapping

`raft-proto/src/main/proto/raft.proto` describes every message once:

```
message RaftMessage {
  int32 from = 1;  int32 to = 2;  int64 term = 3;
  oneof body {                       // exactly one of these is set
    RequestVote request_vote = 10;   RequestVoteResponse request_vote_response = 11;
    PreVote pre_vote = 12;           PreVoteResponse pre_vote_response = 13;
    AppendEntries append_entries = 14; AppendEntriesResponse append_entries_response = 15;
    InstallSnapshot install_snapshot = 16; InstallSnapshotResponse install_snapshot_response = 17;
  }
}
service RaftPeer { rpc Stream(stream RaftMessage) returns (Ack); }
```

`ProtoMapping.toProto / fromProto` convert to and from our `Message` records. Every record constructor
validates its fields, so a malformed message from the wire (missing body, negative index) throws, and
the server counts it as malformed and drops it. The core never sees it. `ProtoMappingProperties` checks
`fromProto(toProto(m)) == m` for 2,000 random messages of every type.

### 5.2 One stream per peer, a bounded queue, drop when full

```mermaid
flowchart LR
    subgraph n1["node n1"]
        LOOP["event loop<br/>transport.send(m)"] -- "offer (never blocks)" --> Q2[["queue to n2<br/>10,000"]]
        LOOP -- "offer" --> Q3[["queue to n3"]]
        Q2 --> S2["sender thread n2<br/>waits for isReady"]
        Q3 --> S3["sender thread n3"]
    end
    S2 == "one long-lived HTTP/2 stream" ==> R2["n2: GrpcPeerServer<br/>fromProto → mailbox"]
    S3 == "stream" ==> R3["n3"]
    Q2 -. "full → drop + count" .-> X(("dropped"))
```

The event loop must **never** block on the network: one slow peer would freeze the whole node,
heartbeats to the healthy peers included. So `send` is `queue.offer(m)`, and if the queue is full the
message is dropped and counted (`raft_transport_dropped_total`). That's safe because Raft already
assumes a lossy network: the next heartbeat re-sends whatever a follower is missing. When the peer is
down, the sender thread retries the stream every 100 ms; when it's up but slow, gRPC flow control
(`isReady`) holds the sender back, the queue fills, and messages are dropped.
`GrpcTransportTest.anUnreachablePeerCostsBoundedMemoryAndNeverBlocksTheSender` checks exactly that.

## 6. The real node: one thread owns Raft

```mermaid
flowchart TB
    subgraph threads["threads that only put things in the mailbox"]
        H["HTTP handlers<br/>(virtual threads)"]
        G["gRPC server threads"]
        T["ticker (10 ms)"]
    end
    H -- "write(bytes) → future" --> M[["mailbox (50,000)"]]
    G -- "peer Message" --> M
    T -- "Tick (at most one waiting)" --> M
    M --> L["raft-loop thread<br/>driver.handle(event):<br/>persist + fsync → send → apply → notify"]
    L -- "complete future" --> H
    L -- "publish View" --> V["volatile View<br/>(immutable)"]
    V -. "read" .-> ST["/status, /metrics"]
```

`RaftServer` (`raft-server/.../RaftServer.java`) is decision E1a made real:

- **One mailbox, one loop thread** (`runLoop`, line 188). Every input becomes a closure in the mailbox;
  the loop runs each through the `NodeDriver` before taking the next. The core, the log, the WAL and the
  state machine are touched by one thread only, so the simulator's single-threaded reasoning still holds.
  No locks anywhere in Raft code.
- **Clients wait on futures.** `write(bytes)` creates a `CompletableFuture`, puts "propose this with id
  N" in the mailbox, and the HTTP handler waits (up to 3 s). When the driver reports
  `ProposalOutcome.Committed/Rejected/Lost/Unknown` for id N, the loop completes the future.
- **Ticks coalesce** (`tick`, line 175). If the loop falls behind (a slow fsync), at most one tick waits
  in the mailbox, so the node doesn't come back to a burst of 50 ticks that would fire elections at
  once.
- **Others read a snapshot** (`publishView`, line 235). After every event the loop publishes an
  immutable `View`; `/status` and metrics read only that, never the driver.
- **Fail-stop** (`halt`, line 242). A failed fsync (`NodeHaltedException`) means the node can't know
  what's durable. It stops, fails waiting clients, and `Main` exits the process with status 1. Restarting
  then recovers from the WAL, which is the tested path.
- **Inputs are checked at the edge.** A message not addressed to this node, or from a non-member, is
  counted and dropped (`onPeerMessage`, line 164). In the core that would be an
  `IllegalArgumentException`, a programming error.

## 7. The client API and the CLI

```mermaid
sequenceDiagram
    participant C as raft-cli (ClientSession)
    participant N1 as n1 (follower)
    participant N2 as n2 (leader)
    C->>N1: POST /v1/write [clientId 4711, seq 1, Put x=5]
    N1-->>C: 421 {"leaderId":2}
    C->>N2: POST /v1/write [same bytes: same seq]
    Note over N2: append → replicate → commit → apply<br/>session table: 4711 → (1, reply)
    N2-->>C: 200 [previous: none]
```

- **`HttpClusterClient`** (raft-client) drives the same pure `ClientSession` the simulator used for 5,000
  × 4 runs. Each HTTP outcome becomes a `Reply`: 200 → `Ok`, 421 → `NotLeader(hint)`, 503 "retry" →
  `Retry`, anything else (timeout, refused, 504) → `onTimeout`, which tries another node. The retry rules
  aren't re-implemented, just reused. If the whole operation takes too long, `abandon` frees the session
  for the next operation (new seq) and the caller gets a `TimeoutException`: the write's outcome is
  unknown, but it can't happen twice.
- **JSON for people**, `curl`-able (`ClientApi`): `PUT /kv/x {"value":"5"}` → `{"previous":null}`.
  Optional `Client-Id` + `Seq` headers give exactly-once over curl: `RaftServerTest.aRetryWithTheSameClientIdAndSeqIsExecutedOnce`
  shows a retried PUT not undoing another client's write in between (the M4 §0 example, on a real
  cluster).
- **Status codes:** 421 not leader (+ `leaderId`); 503 `retry` (the entry was overwritten or covered by
  a snapshot: resend the same request); 503 `unavailable`; 504 no answer in 3 s; 409 stale seq; 400 bad
  request.

## 8. Metrics

`GET /metrics` serves Prometheus text. What each metric is for:

| Metric | Type | Tells you |
|---|---|---|
| `raft_term`, `raft_role`, `raft_is_leader` | gauge | who leads; a term climbing fast means elections keep happening |
| `raft_commit_index`, `raft_last_applied`, `raft_last_log_index` | gauge | progress; applied far behind commit = slow state machine |
| `raft_replication_lag{peer}` | gauge (leader) | entries each follower is behind; one growing = a slow or broken follower |
| `raft_elections_total`, `raft_prevote_rounds_total` | counter | pre-votes that never become elections = PreVote absorbing disruptions |
| `raft_leader_changes_total`, `raft_checkquorum_stepdowns_total` | counter | instability; step-downs = this leader lost its majority |
| `raft_fsync_seconds` (count, sum, p50, p99, histogram) | timer | the dominant write cost (M6 benchmarks it) |
| `raft_transport_sent_total{peer}`, `..._dropped_total{peer}`, `raft_transport_queued{peer}` | counter / gauge | a full queue to one peer = that peer or its link is slow |
| `raft_mailbox_size`, `raft_halted` | gauge | event-loop overload; fail-stop |

The counters aren't incremented inside the core (it stays pure). `NodeMetrics.observe(prev, next)`
compares two consecutive views: role went to `CANDIDATE` = an election, `LEADER → FOLLOWER` in the same
term = a CheckQuorum step-down, and so on.

Real example, after `docker compose kill node2` and a restart of node2:

```
raft_prevote_rounds_total{node="n2"} 1.0    ← it timed out once while starting up and asked
raft_elections_total{node="n2"} 0.0         ← nobody said yes: n1 was leader, so no election
raft_term{node="n2"} 2.0                    ← it simply followed the new leader's term
```

## 9. Verified with real processes

### 9.1 In-process cluster tests (`RaftServerTest`, part of `./gradlew build`)

Three `RaftServer`s in one JVM: real gRPC over localhost, real files. Six tests: writes and reads
through any node; the JSON API and the 421 redirect; exactly-once with headers; `/status` and
`/metrics`; stopping the leader (new leader, every acknowledged write still there, the old leader
restarts from its files and catches up past several snapshots); and the CLI.

### 9.2 kill -9 (`KillNineIntegrationTest`, `./gradlew :raft-server:integrationTest`)

Three server **processes**. Four clients write unique values (`c3-17`) to three keys the whole time.
Every 0.8–1.5 s a node gets `SIGKILL` (half the time the current leader) and is restarted from its
data directory 0.3–1.2 s later. Then a 4 s quiet period. At the end:
- the history the clients saw goes through the simulator's `LinearizabilityChecker` (invariant 7);
- every node must have applied up to the leader's commit index;
- no `Stale` answers.

Measured (2026-11-25, on the owner's MacBook; the clients never stop during kills):

| Run | Kills (of the leader) | Client ops | Timed out (unknown) | Commit index | Checker steps | Result |
|---|---|---|---|---|---|---|
| 1 | 12 (9) | 9,355 | 0 | 6,603 | 9,847 | linearizable, all nodes caught up |
| 2 | 30 (20) | 20,634 | 0 | 14,529 | 21,878 | linearizable, all nodes caught up |
| 3 | 30 (24) | 17,031 | 0 | 11,986 | 18,128 | linearizable, all nodes caught up |
| 4 | 30 (21) | 18,680 | 0 | 13,120 | 19,848 | linearizable, all nodes caught up |
| 5 | 30 (20) | 20,731 | 0 | 14,588 | 21,871 | linearizable, all nodes caught up |
| 6 | 30 (22) | 22,857 | 0 | 16,062 | 24,019 | linearizable, all nodes caught up |

In total: 162 SIGKILLs (116 of them on the leader), 109,288 client operations, 0 violations. No
operation hit the client's 4 s give-up limit: every leader kill was followed by a new leader quickly
enough for the retries to land. Each run takes about 90 s, which is why it isn't part of
`./gradlew build`.

### 9.3 Docker

```
docker compose up -d --build
curl -X PUT localhost:8081/kv/city -d '{"value":"Bengaluru"}'   → 421 {"error":"not_leader","leaderId":2}
curl -X PUT localhost:8082/kv/city -d '{"value":"Bengaluru"}'   → 200 {"previous":null}
docker compose kill node2                                        # SIGKILL the leader
curl localhost:8081/status   → {"id":1,"role":"LEADER","term":2,...,"commitIndex":3}
raft-cli get city            → Bengaluru
docker compose start node2   → {"id":2,"role":"FOLLOWER","term":2,"leaderId":1,"commitIndex":3,...}
```

(That's a real run from 2026-11-25. The Dockerfile builds with the project's Gradle wrapper in a JDK
image and runs on a JRE image. Named volumes keep each node's WAL across kills.)

## 10. The gate, and a failure that wasn't a bug

The 5,000-seed gate runs with PreVote and CheckQuorum **on** (they're the simulator default now):

| Config | Elections | Max term | Crashes (mid-write) | Client ops | Dedup hits | Result |
|---|---|---|---|---|---|---|
| chaos, 3 | 32,792 | 18 | 41,813 (18,739) | 2,717,114 | 559,220 | 0 violations |
| chaos, 5 | 32,118 | 20 | 45,214 (21,717) | 3,617,108 | 1,062,344 | 0 violations |
| crash loop, 3 | 42,240 | 25 | 255,991 (93,011) | 1,585,290 | 522,169 | 0 violations |
| crash loop, 5 | 61,617 | 32 | 300,777 (135,155) | 2,449,733 | 1,308,437 | 0 violations |

Runtime 3 min 39 s. The max term in chaos dropped from 62 (M4) to 18–20: PreVote at work.

**The first run failed** on chaos, 5 nodes, seed 3064: *"a client completed nothing in the last 1000 ms
of the quiet period"*. That's a liveness check, not safety. The investigation:

1. The replayed trace (`-Psim.trace=3000000`) showed a **stable** leader (n2, term 8) for the last
   3.5 s, with every node following it. No election, no PreVote involvement.
2. Client c1 sent five attempts in a row to n2. Three requests were dropped on the client link, and the
   replies to the other two were dropped on the way back. The link drops 5% each way, and one attempt
   also took a long-delay hit.
3. So was the 1 s window simply too tight? **Measured, not guessed:** the slowest client's idle time at
   the end of every run, over 5,000 seeds × {3, 5} nodes × hardening {on, off}:

| | p50 | p99 | p99.9 | max |
|---|---|---|---|---|
| hardening on, 3 nodes | 161 ms | 509 ms | 730 ms | 786 ms |
| hardening on, 5 nodes | 161 ms | 529 ms | 790 ms | **1,089 ms** (seed 3064) |
| hardening off, 3 nodes | 160 ms | 506 ms | 783 ms | 880 ms |
| hardening off, 5 nodes | 163 ms | 517 ms | 759 ms | 953 ms |

The distribution is the same with the features on or off, so PreVote/CheckQuorum aren't the cause. The
1 s window sat right at the tail of normal bad luck. The client window is now 2 s (harness note H6),
the cluster liveness checks keep 1 s, and `RegressionSeedsTest.seed3064UnluckyClientLink` pins the
seed at an idle time between 1 and 2 s. After that, the gate passed with the numbers above.

## 11. All M5 tests

| Where | Tests | What |
|---|---|---|
| `raft-core` `PreVoteTest`, `CheckQuorumTest` | 15 + 8 | the rules (§3.4) |
| `raft-sim` `HardeningScenarioTest` | 10 | flags on/off measured, `PREVOTE_BUMPS_TERM` caught |
| `raft-sim` `MutationSanityTest` | +3 | masking (§4.1) |
| `raft-sim` `RegressionSeedsTest` | +1 | seed 3064 |
| `raft-transport` `ProtoMappingProperties`, `GrpcTransportTest` | 4 + 5 | wire format; order, reconnect, bounded memory, malformed input |
| `raft-client` `ClientSessionTest` | +2 | `abandon` |
| `raft-server` `ServerConfigTest`, `RaftServerTest` | 3 + 6 | env contract; a real 3-node cluster in one JVM |
| `raft-server` `KillNineIntegrationTest` | 1 (separate task) | 3 processes, SIGKILL, linearizability |

## 12. What M5 doesn't build

Listed in DEVIATIONS.md R1–R4. **No TLS or authentication** (anyone on the network could send Raft
messages). **No membership changes** (the member list is fixed at start; thesis ch. 4's joint
consensus is a milestone of its own). **No leadership transfer** (§3.10: a planned restart of the leader
costs one election timeout). **No back-pressure** beyond "mailbox full → 503". And a SIGKILL isn't power
loss: the OS page cache survives a killed process, so these runs test process crashes. Power loss is
covered only by the simulator's `SimDisk` (H3).

## 13. Study questions (with answers)

1. **Why doesn't a PreVote raise the receiver's term, when every other message does?**
   Because its term is only a proposal. If it raised the receiver's term, a cut-off node's pre-votes
   would cause exactly the disruption PreVote exists to prevent.
2. **A node is in term 7 and the cluster is in term 12. How does it catch up if it uses PreVote?**
   Its pre-vote (term 8) is refused with a "no" carrying term 12, and a "no" *is* adopted, so it moves
   to 12 and follows the leader's next heartbeat.
3. **Is PreVote needed for safety?** No. `PREVOTE_SKIPS_LOG_CHECK` passed 300/300 seeds: the real
   RequestVote check still enforces §5.4.1. PreVote is a liveness and stability feature.
4. **Why does stickiness need CheckQuorum?** Without it, followers stay loyal to a leader that may have
   lost its majority, and nothing would ever make that leader step down. With CheckQuorum it steps down
   within an election timeout, and loyalty ends.
5. **Why count replies, not sends, for CheckQuorum?** A send proves nothing: with a one-way partition
   the leader's messages arrive but it hears nothing back. Only a reply proves both directions work.
6. **CheckQuorum makes a minority leader step down within ~200 ms. Why still do ReadIndex?** Because
   ~200 ms isn't zero. Measured: without ReadIndex's round, 11/100 runs still served a stale read with
   CheckQuorum on. Safety can't rest on a timer.
7. **Why did turning on PreVote make a mutation test pass?** PreVote checks the log before RequestVote
   does, so breaking only the RequestVote check had no visible effect. Mutation tests must disable
   layers that mask the bug under test.
8. **Why doesn't `GrpcTransport.send` block when a peer is slow?** The event loop calls it. Blocking
   would stop heartbeats to healthy peers too, and with them the whole node. Dropping is safe because
   Raft re-sends through heartbeats.
9. **Why one event-loop thread instead of locks?** Every rule was proven and tested for one-at-a-time
   execution. Locks would bring races, deadlocks and a second set of reasoning. Throughput is bounded
   by fsync anyway, not CPU.
10. **What does a 421 tell the client, and why not forward the request to the leader?** "Not the
    leader; try node N." Forwarding adds a hop and a new failure mode (the leader answers, but the
    forwarding node crashes). Redirecting keeps the client's retry rules in one place.
11. **A client times out on a write. Did it happen?** Unknown, maybe. But it can't happen twice: the
    session table remembers (clientId, seq). That's why the kill -9 test records timeouts as "unknown"
    operations, which the checker may place anywhere after their start, or nowhere.
12. **What does `kill -9` test that the simulator doesn't?** Real threads, sockets, gRPC reconnects, the
    real file system and the JVM. What it **doesn't** test: power loss (the page cache survives).
13. **The seed 3064 failure: bug or not, and how did you decide?** Not a bug. A stable leader, and five
    lost round trips on a 5%-lossy client link. Decided by measuring the idle-time distribution over
    20,000 runs (max 1,089 ms, same with features off), not by guessing.

## 14. Glossary additions

| Term | Meaning |
|---|---|
| **pre-candidate** | the role between follower and candidate when PreVote is on; same term as before |
| **`heardFromLeaderRecently`** | leader, or follower with a known leader and the election timer below the minimum timeout |
| **`recentlyActive`** | peers whose replies the leader got in the current CheckQuorum window |
| **masking** | one safety layer hiding a bug in another, so tests pass for the wrong reason |
| **client-streaming RPC** | one gRPC call over which the client sends many messages and gets one reply at the end |
| **flow control (`isReady`)** | gRPC telling the sender to wait because the receiver's buffer is full |
| **event loop / mailbox** | one thread processing one queue of events, each to completion |
| **coalescing** | merging repeated requests into one (at most one tick waiting) |
| **View** | the immutable snapshot of node state the loop publishes for other threads |
| **fail-stop** | on an error you can't reason about (failed fsync), stop completely rather than continue wrongly |
| **integration test** | a test of the real pieces together; here 3 JVMs and SIGKILL |
| **H6** | the harness note that widened the client-liveness window to 2 s, with the measurement behind it |

---

# M6: Benchmarks (group commit, raft-bench, the dashboard)

**Status:** done (2026-11-27). The measured numbers with charts are in [BENCHMARKS.md](BENCHMARKS.md) and the
dashboard's **Benchmarks** tab. Decisions: DESIGN.md M6-A to M6-D. Limits: DEVIATIONS.md BM1–BM5. Interview
answers about all of this: [INTERVIEW_PREP.md](INTERVIEW_PREP.md) §9.

## 0. Words you need first

| Term | Meaning |
|---|---|
| **throughput** | how many operations finish per second (ops/s) |
| **latency** | how long one operation takes, from the client's send to its answer |
| **percentile (p50, p99)** | p50 = half of the operations were faster than this (the typical case); p99 = 99% were faster (the slow tail users still notice) |
| **tail latency** | the slow end of the distribution (p99, max); what makes a system *feel* slow |
| **closed-loop client** | sends one request, waits for its answer, then sends the next. More clients = more load |
| **open-loop load** | requests arrive on a fixed schedule whether or not earlier ones finished (like real users) |
| **warm-up** | the first seconds of a run, not counted: the JVM is still compiling code (JIT) and caches are cold |
| **median of repeats** | run each setting several times and report the middle value, so one unlucky run doesn't decide the result |
| **fsync** | the call that forces written data from memory onto the disk. Slow (≈ 3 ms here) and the bottleneck of a durable system |
| **group commit** | saving many waiting writes with one fsync instead of one fsync each |
| **batch** | the set of events handled together, with one fsync |
| **Little's law** | in a steady system, *items inside = arrival rate × time inside*. For closed-loop clients: clients = throughput × latency |
| **Nagle's algorithm** | TCP holds back a small packet until the previous one is acknowledged, to avoid sending many tiny packets |
| **delayed ACK** | the receiver waits a little (up to 40 ms on Linux) before acknowledging, hoping to combine the ACK with a reply |
| **TCP_NODELAY** | a socket option that turns Nagle's algorithm off |
| **F_FULLFSYNC** | the macOS call that really forces data onto the flash; plain `fsync` on macOS stops at the drive's cache |
| **confusion matrix** | a 2×2 table of (bug planted or not) × (flagged or not): caught, missed, false alarm, clean pass |
| **false alarm** | a clean run flagged as broken. For a checker, the worst outcome: it means the checker itself is wrong |

### Why fsync decides everything: an example

```
Without group commit (one fsync per write, ≈ 3–6 ms each):
  write A: [append][== fsync ==][send][wait majority] ok
  write B:                                            [append][== fsync ==] ...
  → about 150 writes/s, no matter how many clients wait

With group commit:
  writes A..Z arrive while the previous fsync runs
  batch:   [append A..Z][== one fsync ==][send all][wait majority] 26 × ok
  → the fsync cost is shared; at 64 clients one fsync carries about 45 writes
```

## 1. What M6 builds

- **Group commit** in the driver, the server and the simulator, with a new planted bug
  (`SEND_BEFORE_SYNC`) and a gate run with batching on.
- **`raft-bench`**: starts real server processes, drives load with real clients, kills leaders, saves every
  run as JSON. Commands `load`, `failover`, `matrix`, and `load --attach` for an already-running cluster.
- **`raft-dashboard`** (`MainApplication`, http://localhost:8090): a localhost lab with Simulator, Blind
  bug test, Throughput & latency, Leader failover, Compare runs and Benchmarks tabs.
- **The measurements**: a 96-run matrix, 200 leader kills, a Docker run, a macOS fsync probe.
- **A bug fix the measurements found**: the 40 ms Nagle stall on Linux (§6).

## 2. Group commit

### 2.1 The idea

The disk flush costs about 3 ms whatever you write, 100 bytes or 100 KB. So the cheap thing is to flush
**more data per flush**. While one flush runs, new requests keep arriving in the mailbox. When the flush
ends, the event loop takes **all** of them, steps the core for each, writes all their log records, and
flushes **once**.

```mermaid
sequenceDiagram
    participant C as clients
    participant MB as mailbox
    participant L as event loop
    participant D as disk
    C->>MB: write 1
    MB->>L: batch [1]
    L->>D: fsync (≈3 ms)
    C->>MB: writes 2, 3, 4 arrive meanwhile
    D-->>L: done → send, apply, answer 1
    MB->>L: batch [2, 3, 4] (drained at once)
    L->>D: ONE fsync for 2, 3, 4
    D-->>L: done → send, apply, answer 2, 3, 4
```

There is **no timer**: the loop never waits for a batch to fill. With one client every batch has one event
and latency is the same as before. The batch grows only when there is waiting work, which is exactly when
it helps. Measured: 1.2 events per fsync at 1 client, 3.6 at 4, 12.7 at 16, 45 at 64.

### 2.2 Why it is still safe (rule E1, per event)

E1 says: persist + fsync → send → apply → notify. `NodeDriver.handleBatch` keeps that order **for every
event in the batch**: no message from any event is sent until the one fsync that covers all of them has
returned.

A natural worry: the core steps event 2 while event 1's entries are written but **not yet synced**. Is that
allowed? Yes, because of D1: the core never reads storage. It keeps its own in-memory log and already
behaves as if its writes were durable. Nobody else can see them until the fsync, because nothing is sent
before it. If the node crashes inside the fsync, the whole batch is lost together, and no other node ever
heard about any of it.

### 2.3 The planted bug: `SEND_BEFORE_SYNC`

The mutation sends each event's messages as soon as it is stepped, **before** the batch's fsync. Now a
crash inside the fsync is dangerous: other nodes have already received votes and acknowledgements that the
crashed node no longer has after restart.

```mermaid
sequenceDiagram
    participant A as node A (buggy)
    participant B as node B
    Note over A: batch: grant vote to B in term 7
    A->>B: VoteGranted (sent BEFORE the fsync)
    Note over A: crash inside the fsync: the vote is lost
    Note over A: restarts, votedFor = none in term 7
    A->>A: grants its vote again in term 7 → two leaders possible
```

Measured (crash loop + batching, 3 nodes): caught in **78/100** seeds (Durability checker 74, Election
Safety 4). With the durability checkers switched off, so only the *consequences* can catch it, it is still
caught in **97/300** (Leader Completeness 75, Election Safety 22). The control run (no mutation) is clean.
With group commit off it shows much less (3 of 10 in a quick dashboard run), because single-event batches
rarely have a crash between send and sync. That's why it is tested under the crash loop with batching.

### 2.4 In the simulator

`SimConfig.withBatching(2)` holds each node's incoming events for up to 2 ms of virtual time, then hands
them to `handleBatch` together, like the real mailbox. So simulated crashes land **inside** batched
fsyncs, the dangerous case. The gate runs every fault mix with and without batching (§9).

## 3. How to benchmark without fooling yourself

1. **Measure at the client.** Latency is timed from the client's call to its answer, retries included,
   because that's what a user sees. Server-side numbers (fsync time, batch size) come from the leader's
   `/metrics`, to explain the client numbers.
2. **Warm up.** The first 3 s are thrown away: the JVM is still compiling hot code.
3. **Report percentiles, not averages.** An average hides the slow tail. p50 and p99 come from an
   HdrHistogram, which records every latency exactly.
4. **Repeat and take the median.** Each setting ran 3 × 15 s. Most repeats agreed within 15%; the worst
   setting varied 39%. Repeats tell you how much to trust a difference: 148 → 2,075 is real; 142 vs 149 is
   noise.
5. **Check the numbers against a law.** With closed-loop clients, Little's law says
   *clients = throughput × latency*. 64 / 148 ops/s ≈ 432 ms; measured p50 442 ms. 64 / 2,075 ≈ 31 ms;
   measured 31 ms. If these disagreed, something in the measurement would be wrong.
6. **Write down the limits** (one laptop, apps open, closed loop): DEVIATIONS.md BM1–BM5.

**Closed vs open loop.** A closed-loop client slows down when the server slows down (it waits for each
answer), so it can hide how bad overload is. That is called *coordinated omission*. Real users arrive
open-loop. For comparing settings on one machine closed loop is fine and simpler; it's listed as BM3.

## 4. Results in one table

| | Result |
|---|---|
| Group commit, 3 nodes, 64 clients | 148 → **2,075** writes/s (14×), p99 541 → **50** ms |
| 5 nodes, same | 119 → 1,234 writes/s |
| Idle read vs write | 0.4 ms vs 8.0 ms (ReadIndex: no log entry, no fsync) |
| Failover, 3 nodes, 100 kills | election p50 199, p99 386, max 409 ms |
| Failover, 5 nodes, 100 kills | election p50 186, p99 247, max 250 ms |
| Docker, 64 clients (after the fix) | 4,655 writes/s, p99 24 ms |

Full tables and charts: BENCHMARKS.md.

## 5. Failover: what "200 ms" is made of

```mermaid
gantt
    title One leader kill (3 nodes, typical)
    dateFormat x
    axisFormat %L ms
    section Followers
    waiting for heartbeats (random 150–300 ms)   :0, 190
    PreVote + vote round                          :190, 199
    section Client
    retries hit the dead leader, then find the new one :0, 212
```

1. The leader dies; heartbeats stop.
2. Each follower's election timer (random 150–300 ms) runs out; the first one starts PreVote, then the
   real vote. On localhost the vote round takes a few ms.
3. The client's next retry reaches the new leader: the client gap is 10–20 ms longer than the election.

The 3-node p99 (386 ms) comes from **2 kills out of 100** where both followers timed out close together,
split the vote, and needed a second round (the term rose by 2). The 5-node run had no split vote. That is
what the random timeout is for: it makes split votes rare, not impossible.

## 6. The 40 ms bug (found by the Docker benchmark)

**Symptom:** on Docker one client got 20 writes/s, each about 51 ms. On the Mac: 149/s.

**Narrowing it down, one layer at a time:**

| Test | Result | Conclusion |
|---|---|---|
| `curl` PUT to the leader | 5 ms | Raft and the disk are not the problem |
| Java client, PUT | 50 ms | something in how Java talks to it |
| Java client, GET `/status` (no body, no Raft) | 45 ms | not the request body, not Raft |
| Java client forced to HTTP/1.1 | 50 ms | not HTTP/2 negotiation |
| `curl`, 6 requests on **one reused** connection | 3.5 ms, then **42 ms** each | it's connection reuse |
| same against a local (macOS) node | 1.2 ms, then 0.5 ms | Linux only |

**Cause:**

```mermaid
sequenceDiagram
    participant S as server (Linux, Nagle on)
    participant C as client
    C->>S: request 2 on a kept-alive connection
    S->>C: response headers (small packet)
    Note over S: body ready, but Nagle holds it:<br/>an earlier packet is still un-ACKed
    Note over C: delayed ACK: waits up to 40 ms<br/>hoping to piggyback the ACK
    C->>S: ACK (after ~40 ms)
    S->>C: response body
```

The JDK HTTP server writes headers and body as two writes. Nagle holds the second until the first is
acknowledged; the Linux receiver delays that acknowledgement. Two reasonable optimisations deadlock for
40 ms on every request. A new connection doesn't show it (no un-ACKed data yet), which is why `curl` was
fast.

**Fix:** `TCP_NODELAY` via `sun.net.httpserver.nodelay=true`, set in `ClientApi` before the server classes
load, pinned by `ClientApiNoDelayTest`. Result: 20 → **543** writes/s for one client, 1,396 → **4,655** at
64. Local numbers unchanged (re-measured 142 vs 149 and 2,140 vs 2,075 ops/s).

**Lessons:** measure each layer separately; benchmark on the OS you deploy to; a test pinned the setting
because the symptom can't be reproduced on macOS.

## 7. Is the Mac's fsync real?

DEVIATIONS.md S1 used to say Java's `force` on macOS is plain `fsync`, which stops at the drive's cache. A
probe measured all three on the same SSD: `fsync` 0.03 ms, `F_FULLFSYNC` 2.97 ms, Java `force(true)` 2.96 ms.
`force(true)` costs exactly what the full flush costs, so it is the full flush on this JDK, and S1 was
corrected. Docker's VM flushes in 0.5–0.9 ms; that one is **not** verified, so its numbers are for
comparison only.

## 8. The dashboard and the blind bug test

`./gradlew :raft-dashboard:run` (or ▶ on `MainApplication`) serves http://localhost:8090. Each run is saved
in `results/` and can be reopened or compared later.

**Blind bug test.** You choose bugs and how many seeds get each. They are hidden among clean seeds. Only
at the end do you see the answer key:

```
                 flagged by a checker    not flagged
bug planted      CAUGHT                  MISSED      (the bug's situation never occurred)
clean            FALSE ALARM (!)         CLEAN PASS
```

- **False alarms must be 0.** A false alarm means a checker reports a violation in correct code, so its
  other reports can't be trusted either. In every blind run so far: 0.
- **Misses are expected.** A planted bug only breaks something when the random faults create its
  situation. For example, the Figure 8 bug needs a rare sequence of elections and was caught 0 of 10 in a
  600-seed blind run, while the lying-disk bug was caught 10 of 10. Each missed seed says why.
- Detection rates per bug match the dedicated mutation tests (MILESTONES.md).

## 9. The gate with group commit

The usual gate, doubled: 5,000 seeds × {3, 5} nodes × {chaos, crash loop} × group commit {off, on} =
**40,000 runs, 0 violations** of invariants 1–7, vote durability, replica state and liveness (7 min 40 s).

With batching on, the crash loop still crashed nodes about 255,000 times on 3 nodes, about 92,000 of them
**inside an fsync**, now often a batched fsync carrying several events. Batches in the simulator average
1.5–1.7 events (up to 170): smaller than the server's 45 at 64 clients, because the simulator's 5 clients
make less load, but large enough that every crash-inside-a-batch case gets exercised. Table:
MILESTONES.md M6.

**What this proves:** group commit changed *how many* fsyncs happen, not *what* is guaranteed. Every
checker that held one event at a time still holds with batches.

## 10. All M6 tests

| Test | What it checks |
|---|---|
| `NodeDriverBatchTest` | one fsync per batch before anything is sent; no fsync if nothing was persisted; a failed fsync halts and sends nothing; 5 proposals commit with one fsync and answer in order; a batch ends in the same state as one-by-one; reads wait in a batch; the mutation sends first |
| `ChaosTest` (+ 4 batching configs) | invariants 1–7 and liveness with group commit on |
| `MutationSanityTest` (`SEND_BEFORE_SYNC` ×2, control) | the new bug is caught, the control is clean |
| `ServerMetricsTest` | Prometheus parsing; p99 from histogram buckets (and the `quantile=` vs `le=` trap) |
| `LatencyTest`, `ResultStoreTest` | percentile summaries; saved runs, including path-traversal ids |
| `BlindTestTest`, `SimJobTest` | the blind plan (counts, shuffling, validation), failed seeds keep their stats |
| `ClientApiNoDelayTest` | the client API turns Nagle off |

`./gradlew build`: 411 tests, green.

## 11. What M6 doesn't do

- No multi-machine run (BM1): every number is from one laptop.
- No open-loop load generator (BM3).
- Read latency under load equals write latency; the cause (queueing on the event loop) is a guess (BM5).
- Parallel leader fsync (thesis §10.2.1) and pipelining are not built: they'd change E1's ordering.

## 12. Study questions (with answers)

1. **Why does throughput stay at about 150 writes/s without group commit, even with 64 clients?** Each
   write needs its own fsync, one after another on one event loop; at about 3–6 ms per fsync plus the
   follower's fsync, that's the ceiling. More clients only make the queue longer.
2. **Why did latency get better with group commit, not worse?** The latency was mostly waiting in the
   queue for earlier fsyncs. Batching empties the queue faster, so waiting shrinks (541 → 50 ms p99).
3. **Can a batch break "persist before send"?** No. All of a batch's messages are sent after its one
   fsync. The core stepping ahead is fine because it never reads storage (D1) and nothing leaves the node
   early.
4. **What does `SEND_BEFORE_SYNC` break, concretely?** A vote or an acknowledgement reaches other nodes,
   then the node crashes before the fsync and forgets it. It can vote twice in one term, or the leader can
   count an entry as replicated that the follower no longer has.
5. **Why is there no batch timer?** A timer adds latency when the system is idle. Draining what is already
   waiting gives the benefit exactly when there is load, and costs nothing otherwise.
6. **How do you know 64 clients / 148 ops/s should give 432 ms?** Little's law for a closed system:
   clients = throughput × latency.
7. **Why report p99 and not the average?** Averages hide the slow tail; at scale every user hits the p99
   regularly.
8. **Why median of 3 runs?** A single run can be disturbed by other programs. The median ignores one bad
   run, and the spread shows how big a difference must be before it means something.
9. **Why is the 3-node failover p99 386 ms when the median is 199?** Two of 100 kills had a split vote and
   needed a second election round.
10. **Why was Docker 20 ops/s, and why didn't the Mac show it?** Nagle + Linux delayed ACK on a reused
    connection: 40 ms per request. macOS loopback acknowledges at once.
11. **Why is Docker faster than the Mac after the fix?** Its VM's fsync takes 0.5–0.9 ms against 3 ms. Not
    verified as durable, so not the reference.
12. **What does a false alarm in the blind test mean, and why does it matter more than a miss?** A checker
    flagged correct code, so the checker is wrong and none of its verdicts can be trusted. A miss only means
    the random run never reached the bug's situation.
13. **Why do 5 nodes give lower throughput than 3?** Two more followers to send to, one more fsync to wait
    for (3 of 5), and here all 5 share one laptop. More nodes buy fault tolerance, not speed.

## 13. Glossary additions

| Term | Meaning |
|---|---|
| **group commit** | one fsync for every event that was waiting, instead of one per event |
| **`handleBatch`** | the driver method that steps a batch, fsyncs once, then sends, applies and answers |
| **`SEND_BEFORE_SYNC`** | the M6 planted bug: messages leave before the batch's fsync |
| **closed loop** | each client waits for its answer before sending again |
| **HdrHistogram** | a histogram that records latencies precisely across a huge range, used for p50/p99 |
| **Little's law** | clients = throughput × latency (closed loop) |
| **client gap** | the longest pause a writing client sees around a leader kill |
| **split vote** | two candidates in the same term, neither gets a majority; a new round follows |
| **Nagle + delayed ACK** | two TCP optimisations that together stall a two-part response for up to 40 ms |
| **TCP_NODELAY** | turns Nagle off on a socket |
| **F_FULLFSYNC** | the macOS flush that reaches the flash |
| **blind test** | bugs hidden among clean seeds; the answer key is revealed only at the end |
| **false alarm** | a clean seed flagged as broken |

---

# Interview prep: defending the resume bullets

These are the four resume bullets written at the end of M3 (2026-11-24). This chapter takes each one
phrase by phrase and answers four questions about it:

- **What** is it, in plain words?
- **How** does this project do it, with file names?
- **Why** was it done this way?
- **Why not** the alternatives an interviewer might suggest?

After that come the follow-up questions you're likely to get, and the **traps**: wording that sounds
bigger than what was measured. Know them before the interviewer finds them.

## 0. Where every number comes from

All the numbers are from the **M3 gate** (MILESTONES.md M3, and M3 §14 in this document): 5,000 seeds
for each of 4 configurations, 2 min 31 s in total. Nothing on the resume was rounded up.

| Resume claim | Where it's measured | Arithmetic |
|---|---|---|
| 20,000 runs | M3 gate | 5,000 seeds × {3, 5 nodes} × {chaos, crash loop} |
| 3- and 5-node clusters | the same gate | both sizes, every seed |
| 6 correctness invariants | `raft-sim` checkers | invariants 1–6 (listed in §1.6) |
| ~718,000 injected crashes | the "Crashes" column | 44,904 + 46,656 + 301,100 + 324,898 = **717,558** |
| 345,000 of them mid-disk-sync | the "mid-fsync" column | 22,326 + 23,194 + 140,956 + 159,198 = **345,674** |
| at most 190 entries in memory | "Longest log in memory" | the maximum of 189, 190, 120, 137 |
| ~81,000 snapshot installs | the "Installs" column | 14,167 + 35,673 + 5,631 + 25,879 = **81,350** |
| 250 automated tests | `./gradlew build` at the end of M3 | (411 at the end of M6) |
| 7 injected bugs, all caught | MILESTONES.md M2 and M3 mutation tables | listed in §4.3 |
| the Figure 8 bug in my own checker | the first M3 gate run, seed 327 | story in §4.4 |

**If they ask "is that the current state?"** The bullets describe the project at M3. It went further
afterwards: M4 added clients and linearizable reads, M5 hardening and the real server, M6 benchmarks. The
current totals are in §5. Use whichever version is on the resume you sent, and be ready for both.

---

## 1. Bullet 1: consensus

> Built a fault-tolerant, replicated key-value store implementing Raft leader election, log replication
> and accelerated log backtracking; 0 safety violations across 20,000 randomized fault-injection runs on
> 3- and 5-node clusters, each checked against 6 formal correctness invariants under message drops,
> duplicates, reordering, one-way network partitions and node crashes.

### 1.1 "fault-tolerant, replicated key-value store"

**What.** Each of 3 (or 5) nodes keeps a full copy of the data. The store keeps working, and loses no
acknowledged write, as long as a majority is up: it survives 1 failure out of 3 nodes, or 2 out of 5. In
general, `2f + 1` nodes survive `f` failures.

**How.** A write never changes the data directly. It becomes an **entry in a replicated log**. Once a
majority stores the entry, it's committed, and every node applies the committed entries **in the same
order** to its `KvStateMachine`. Same starting state + same commands in the same order = same data
everywhere. This is called **state machine replication**.

**Why.** One machine is a single point of failure: when it dies the data is unavailable, and if its disk
dies the data is gone. Replication fixes both, but only if the copies **agree**. Raft is the agreement
part.

**Why not:**

| Alternative | Why not here |
|---|---|
| Primary–backup (one primary copies to backups) | Who decides the primary is dead? A network glitch can make the backup take over while the old primary is still alive: two primaries ("split brain"). It needs an outside coordinator, and that coordinator needs consensus itself |
| Leaderless quorums (Dynamo, Cassandra) | High availability, but **eventual** consistency: concurrent writes conflict, and reads can be stale. Not linearizable |
| Chain replication | Strong consistency, but it needs a separate master to reconfigure the chain after failures |
| Paxos | Equally correct, but the paper describes agreement on one value. A full system (log, leader, membership) is left to the implementer. Raft specifies the whole system and was designed to be understandable |
| Use etcd/raft or Apache Ratis | The goal was to learn consensus by building it. In production you would use a library: it's battle-tested |

### 1.2 "Raft leader election"

**What.** At most one leader per **term** (a numbered period). Only the leader accepts writes. When it
dies, the others notice the silence and elect a new one.

**How** (`RaftNodeCore`):
- A follower that hears nothing for its **election timeout** becomes a candidate (`startElection`). The
  timeout is random: 100–190 ms in the simulator, 150–300 ms on the real server.
- The candidate does `term + 1`, votes for itself, **persists term and vote**, and sends RequestVote.
- A node grants its vote (`onRequestVote`) only if:
  - it hasn't voted for someone else in this term, and
  - the candidate's log is at least as up to date as its own: higher last term, or same last term and
    at least as long (§5.4.1).
- A majority of votes makes the candidate leader (`becomeLeader`). It appends a no-op and sends
  heartbeats.

**Why:**
- **Why random timeouts:** if all followers timed out at once, they'd all vote for themselves and nobody
  would get a majority (a **split vote**), again and again. Randomness makes one node usually time out
  first and win.
- **Why persist the vote before replying:** a node that votes, crashes and forgets could vote again in
  the same term, which gives two leaders in one term. This is caught by the vote-durability checker and
  by the "lying fsync" mutation.
- **Why the log check:** it guarantees the winner holds every committed entry (Leader Completeness), so
  no committed write is lost when leaders change.

**Why not:**
- **Fixed priorities or the bully algorithm** ("highest ID wins"): a slow but alive high-ID node keeps
  winning and then failing. And priority alone ignores who has the newest log.
- **An external lock service** (ZooKeeper): that's just moving consensus somewhere else.

### 1.3 "log replication"

**What.** The leader sends its log entries to the followers, and decides when an entry is **committed**
(safe to apply and to answer the client).

**How:**
- `sendAppend` sends `AppendEntries(prevLogIndex, prevLogTerm, entries, commitIndex)`.
- A follower accepts only if its log has an entry at `prevLogIndex` with term `prevLogTerm`. This is the
  **consistency check**, and by induction it makes logs identical up to that point (Log Matching).
- On a conflict, the follower deletes the conflicting entry and everything after it, then appends the
  leader's entries (`mergeEntries`).
- The leader commits index N when a majority has it **and the entry at N is from the current term**
  (`maybeAdvanceCommit`, the Figure 8 rule).

**Why:**
- **Why a majority:** any two majorities overlap in at least one node. A future leader needs a majority
  of votes, so at least one voter has the entry, and the log check forces the winner to have it too.
- **Why "current term" only:** Figure 8 shows that an old-term entry stored on a majority can still be
  overwritten by a later leader. Committing it by counting replicas would lose an acknowledged write. It
  only becomes safe once an entry of the leader's own term commits on top of it.

**Why not wait for every node?** One slow or dead node would stall every write. A majority is the
smallest group that is guaranteed to overlap.

### 1.4 "accelerated log backtracking"

**What.** When a follower's log diverges from the leader's, the leader has to find the last point where
they agree. The basic algorithm moves back **one entry per round trip**. Accelerated backtracking skips
a whole term's worth of entries per round trip.

**How** (`onAppendEntriesResponse`, thesis §5.3):
- A rejection carries `conflictTerm` (the follower's term at `prevLogIndex`, or 0 if its log is too short)
  and `conflictIndex` (the first index of that term in its log, or its last index + 1).
- The leader then picks the next `nextIndex`:
  - **log too short** → jump to the follower's end;
  - **the leader also has entries of `conflictTerm`** → resume right after its own last entry of that term;
  - **otherwise** → skip the follower's whole run of that term.

```
leader:    1:t1 2:t1 3:t2 4:t4 5:t4 6:t4
follower:  1:t1 2:t1 3:t2 4:t3 5:t3 6:t3 7:t3 8:t3

basic:        nextIndex 9 → 8 → 7 → 6 → 5 → 4   (6 round trips)
accelerated:  reject at 8 says "conflictTerm 3, starts at 4"
              the leader has no t3 entries → nextIndex = 4   (1 round trip)
```

**Why.** It was **measured, not assumed**. Decrement-by-one was safe, but under chaos (long partitions
leave long divergent tails) followers caught up too slowly. The simulator's liveness check ("commits
resume within 3 s of the faults stopping") failed. With fast backup it passes.

**Why not:**
- **Binary search** over the log: more round trips, more code, and no gain over term-skipping.
- **Send the whole log** on any mismatch: correct, but wastes bandwidth.
- **Skip it entirely**: the paper itself says it may be unnecessary in practice. Here it was necessary,
  so the evidence decided.

### 1.5 "0 safety violations across 20,000 randomized fault-injection runs"

**What.** 20,000 independent runs of a simulated cluster under random faults. In none of them did any
safety checker fire.

**How:**
- Each **seed** determines every random choice in a run: delays, drops, crashes, timeouts and client
  requests.
- The checkers run **after every single event**, not only at the end. A violation is reported at the
  exact step where it happened.
- "Chaos" mixes faults all the time. "Crash loop" keeps crashing and restarting nodes, often in the
  middle of a disk write.

**Why.** Consensus bugs live in rare interleavings, such as "a message from term 28 arrives after a crash
and restart". You can't think of them all and write unit tests for each. Thousands of random runs, with
checkers that know the rules, find the ones you didn't think of. (Seed 327 is exactly such a case, §4.4.)

**Why not:**

| Alternative | Why not (or: what it would add) |
|---|---|
| Only unit tests | They check the cases you thought of. The dangerous ones are the ones you didn't |
| Jepsen-style tests on real machines | Finds real bugs, but it's slow (minutes per run) and a failure usually can't be replayed exactly. M5 added a smaller version (`kill -9` on real processes) as a complement |
| TLA+ model checking | Proves the **design** correct for small models, but checks a spec, not this Java code. It would be a good addition, not a replacement |

**Trap.** "0 violations" is **evidence, not proof**. Say *"found no violations in 20,000 runs"*, never
*"proved correct"*. If they push: *"Random testing can't prove absence of bugs. What gives me
confidence is that the same checkers caught every bug I planted (§4.3), so I know they can see the kind of bug they're for."*

### 1.6 "6 formal correctness invariants"

**What.** The properties from the Raft paper (Figure 3), plus durability:

| # | Invariant | Plain meaning | Checker |
|---|---|---|---|
| 1 | Election Safety | at most one leader per term | `ElectionSafetyChecker` |
| 2 | Leader Append-Only | a leader never deletes or overwrites its own entries | `LeaderAppendOnlyChecker` |
| 3 | Log Matching | same index + same term ⇒ same entry and identical logs before it | `LogMatchingChecker` |
| 4 | Leader Completeness | a committed entry is in every later leader's log | `LeaderCompletenessChecker` |
| 5 | State Machine Safety | no two nodes apply different commands at the same index | `StateMachineSafetyChecker` |
| 6 | Durability | a restart recovers exactly what was synced, and no committed entry is lost | `DurabilityChecker` |

Alongside these the gate also checked vote durability, replica-state agreement and liveness.

**How.** The checkers see every node's state after each event. Logs are tracked through
`TrackedStorage` → `NodeLogTracker` using **prefix hashes**, so comparing two logs is cheap.

**Trap: the word "formal".** It means the invariants are **precisely defined** properties taken from
the paper. It does **not** mean formal verification (no TLA+ or Coq proofs). If asked, say so
immediately: *"Formally stated, from Figure 3 of the paper, and checked at runtime, not proven."* A
safer wording for the resume: **"6 safety invariants from the Raft paper"**.

### 1.7 "under message drops, duplicates, reordering, one-way network partitions and node crashes"

**What and how** (`NetworkConfig`, `FaultConfig`):

| Fault | In the simulator | What it tests |
|---|---|---|
| Drops | 5% of messages | retries, heartbeats resending, nextIndex moving only on replies |
| Duplicates | 2% of messages | handlers must be idempotent: a second AppendEntries or vote reply changes nothing |
| Reordering | random delay per message, and 1% delayed 10–50× | an old message arriving late (seed 327 was one) |
| One-way partitions | directed links blocked | A hears B but B doesn't hear A: the nastiest cases (a node keeps starting elections, or a leader can send but never hears acks) |
| Crashes | random crash and restart, including in the middle of an fsync | durability and recovery |

**Why one-way partitions?** Real networks fail asymmetrically: a misconfigured firewall, a full send
buffer, a broken NIC queue. Symmetric "cut in half" partitions miss a whole class of bugs.

### Likely follow-ups for bullet 1

| Question | Short answer |
|---|---|
| What's a term, and why do you need it? | A logical clock. Every message carries one, and a node seeing a higher term steps down. Terms make stale leaders and stale messages detectable without real clocks |
| Can two leaders exist at the same time? | Yes, in **different** terms: an old one that hasn't heard the news yet. It can't commit anything, because a majority has moved to the newer term. Never two in the same term |
| What happens to uncommitted entries when the leader dies? | They may survive (if the new leader has them) or be overwritten. Clients never got "ok" for them, so nothing acknowledged is lost |
| Why must the leader commit a no-op? | To commit entries from earlier terms safely (the Figure 8 rule needs an entry of its own term) |
| How do you test something this nondeterministic? | Make it deterministic: a simulator where one seed controls all randomness (§4.1) |
| Why 3 or 5 nodes, not 4? | 4 still tolerates only 1 failure (a majority is 3) but costs one more machine, and an even count raises the risk of split votes |

---

## 2. Bullet 2: durable storage

> Designed durable distributed storage with a segmented write-ahead log, CRC32C checksums, recovery that
> truncates half-written records, and atomic snapshot files; survived ~718,000 injected crashes,
> including 345,000 mid-disk-sync, with no committed data lost.

### 2.1 "segmented write-ahead log"

**What.** An append-only file of records describing every change: save term and vote, append entries,
truncate, compaction mark. To recover, replay it from the start. "Write-ahead" means the change is on
disk **before** the node tells anyone about it.

**How** (`FileWalStorage`, `WalRecord`, `WalCodec`):
- Each `PersistOp` in a `Ready` becomes one record: `SaveHardState`, `Entries`, `Truncate` or
  `SnapshotMark`.
- The driver writes all the records for a step, fsyncs **once**, and only then sends messages (rule E1).
- The log is split into **segment** files (64 MB by default). A new segment starts only right after a
  successful sync.
- Old segments are deleted after a snapshot covers them (**checkpoint**).
- Even a truncate is appended as a record ("delete from index 5"): nothing is ever rewritten in place.

**Why:**
- **Append-only:** sequential writes are the fastest thing a disk does, and a crash can damage only the
  end of the file, never the middle.
- **Segments:** space can be reclaimed by deleting whole old files, instead of rewriting one huge file.
- **One fsync per step:** fewer, bigger flushes. M6 extended this to one fsync per batch (group commit,
  14× throughput).

**Why not:**

| Alternative | Why not |
|---|---|
| An embedded DB (RocksDB, SQLite) | It hides exactly what the project was meant to teach. It also adds its own write-ahead log, so every write is logged twice |
| Rewrite a state file on every change | Slow (rewriting everything), and a crash halfway leaves a broken file |
| One big log file | You can't free space without rewriting it, and recovery always reads all of it |

### 2.2 "CRC32C checksums"

**What.** Each record is stored as `length | CRC32C | payload`. On reading, the CRC is recomputed. A
mismatch means the bytes are damaged.

**Why:**
- Without a checksum, half-written or garbage bytes could be replayed as a real log entry, which is
  silent data corruption.
- **Why CRC32C specifically:** modern CPUs (x86 SSE4.2, ARMv8) compute it in hardware, and Java's
  `java.util.zip.CRC32C` uses those instructions, so it costs almost nothing. It detects every error
  burst up to 32 bits, and it's widely used in storage (iSCSI, ext4 metadata, RocksDB).

**Why not:**
- **Plain CRC32:** the same idea, but the C (Castagnoli) polynomial has better error detection and has
  the hardware support.
- **SHA-256:** a cryptographic hash protects against an attacker. Here the threat is accidents (torn
  writes, bad sectors), so it would be slower for no benefit.

### 2.3 "recovery that truncates half-written records"

**What.** If the machine crashes during a write, the last record may be only partly on disk: a **torn
tail**. Recovery detects it (bad length or CRC) and cuts it off, then continues normally.

**How** (`FileWalStorage` recovery):
- Damage in the **last** segment = a torn tail → cut it off and continue.
- Damage in any **older** segment = real corruption → **fail-stop** (refuse to start).

This rule is sound only because segments roll right after a successful sync. Only the last segment can
ever contain unsynced bytes.

**Why is dropping the tail safe?** Those bytes were never successfully fsynced, so by rule E1 the node
never sent a message or answered a client based on them. Nobody outside knows they existed.

**Why not:**
- **Refuse to start on any damage:** every ordinary power cut would brick the node.
- **Skip the bad record and keep reading:** records after a hole would be replayed out of context (for
  example an append without the truncate before it). Order matters, so stop at the first bad byte.

The mutation `SKIP_TORN_TAIL_CUT` (keep the torn bytes) was caught in 100 of 100 crash-loop seeds.

### 2.4 "atomic snapshot files"

**What.** A snapshot is replaced as a whole: after a crash you find the old one or the new one, never a
mix.

**How** (`SnapshotStore.saveSteps`):
1. write `snapshot.snap.tmp`;
2. **fsync** the temp file;
3. **rename** it to `snapshot.snap`. Rename is atomic on POSIX file systems;
4. **fsync the directory**, which makes the rename itself durable.

Plus one ordering rule: the snapshot is durable **before** the log entries it covers are deleted
(`CompactLog`).

**Why each step:**
- **Without step 2,** the rename can reach the disk before the data does. A crash then leaves an empty or
  garbled file under the real name. The mutation `SKIP_SNAPSHOT_DATA_FSYNC` does exactly this; it was
  caught in 59 of 100 seeds (it needs a crash that happens to lose those unsynced bytes).
- **Without step 4,** after a crash the directory may still point to the old file. That's not corrupt,
  but the node would wrongly believe the new one is saved.
- **Without the ordering rule,** a crash could leave neither the log entries nor the snapshot.

**Why not overwrite the file in place?** A crash halfway destroys both the old and the new version.

### 2.5 "survived ~718,000 injected crashes, including 345,000 mid-disk-sync, with no committed data lost"

**What.** Over the 20,000 gate runs, the simulator crashed nodes 717,558 times. 345,674 of those crashes
happened **in the middle of an fsync**. Every restart ran real recovery on the real WAL code, and no
durability check failed.

**How:**
- Simulated nodes run the real `FileWalStorage` on a `SimDisk`.
- `SimDisk` models a page cache: **synced bytes survive a crash; unsynced bytes are lost or torn** at a
  random point.
- `failNextFsync()` crashes the node during a sync.
- `DurabilityChecker` checks three things:
  - (a) each restart recovers **exactly** what was synced;
  - (b) committed entries are on a majority;
  - (c) no node at or past the commit term ever deletes a committed entry.

**Why simulate?** You can't pull a real power plug 718,000 times. And a failure found on a real machine
usually can't be replayed, while a simulated one can, from its seed.

**Trap (be upfront).** These are crashes of a **disk model**, not real power cuts. The model assumes:
- fsync is honest;
- synced data stays intact;
- damage only happens to unsynced bytes.

Real disks can break those assumptions (firmware that lies about fsync, bit rot), and that's what the CRC
is for, partly. The real-process complement is the M5 `kill -9` test, but that exercises a **process**
crash, not a power loss (the OS page cache survives a `kill -9`). Say: *"simulated crashes against a
page-cache disk model, plus kill -9 tests on real processes."*

### Likely follow-ups for bullet 2

| Question | Short answer |
|---|---|
| What exactly must be on disk before a node replies? | Its term and vote (before voting) and its log entries (before acknowledging AppendEntries or counting itself in a majority) |
| What happens if fsync fails? | Fail-stop: the node halts (`NodeHaltedException`). After a failed fsync, the state of the page cache is unknown, so retrying is unsafe (the "fsyncgate" lesson from PostgreSQL, 2018) |
| Why not keep everything in memory and rely on replication? | If all nodes lose power together (one data centre, one rack), in-memory data is gone. Raft's safety proof assumes votes and log entries survive restarts |
| How do you know the crash model is right? | `SimDisk` has its own tests, and the mutations prove the model bites: the lying fsync, the torn-tail mutation and the snapshot-fsync mutation are all caught |
| How long does recovery take? | Proportional to the WAL since the last checkpoint. Snapshots keep it short |

---

## 3. Bullet 3: bounded memory

> Bounded each node's in-memory log to at most 190 entries (previously unbounded) using snapshot-based
> log compaction and chunked snapshot transfer to lagging followers (~81,000 snapshot installs in
> testing).

### 3.1 "bounded the in-memory log to at most 190 entries (previously unbounded)"

**What.** Before M3, every write stayed in every node's log forever: in M2 runs logs grew to about 630
entries, and in principle without limit. With snapshots, the largest log any node held in **any** of the
20,000 runs was 190 entries.

**How:**
- The driver takes a snapshot every N applied entries (`maybeSnapshot`, after each batch is applied).
- In the simulator, N is drawn per node from [40, 80), so nodes snapshot at different points, which
  exercises more cases.
- The log then only holds the entries after the snapshot.

**Why it matters:** memory, restart time (less WAL to replay), and disk (old segments are deleted).

**Trap: "190" is not a hard limit.** It's what was **measured** with that snapshot interval. The real
bound is roughly *snapshot interval + entries not yet applied*, and the second part grows if a node can't
commit (no majority). Say: *"bounded by the snapshot interval, measured at most 190 entries in the
tests."*

**Why not:**
- **Snapshot by time** ("every minute"): log size then depends on traffic.
- **Snapshot by bytes:** actually the better production choice, since entries vary in size. Entry count
  was simpler and enough here.
- **Leader-coordinated snapshots:** not needed. Every node's applied state is identical at a given index,
  so each node snapshots on its own.

**An honest weakness.** The snapshot serializes the whole KV map on the node's single event-loop thread,
so the node pauses briefly while it runs. Production systems use copy-on-write or incremental
snapshots. Mention it before they do.

### 3.2 "snapshot-based log compaction"

**What and how:**
1. Serialize the state machine at exactly `lastApplied`.
2. Save it durably (§2.4).
3. Tell the core (`SnapshotCreated`). The core sets a new **log base** (`resetBase`: entries up to the
   snapshot are gone, but the base index and term are remembered) and emits `CompactLog`.
4. The WAL writes a `SnapshotMark`, and a later checkpoint deletes the old segments.

**Why `lastApplied` and not `commitIndex`?** The snapshot is a picture of the state machine, which only
contains applied entries. If the snapshot claimed a higher index, the committed but unapplied entries
would be deleted from the log while missing from the snapshot.

**Why keep the base term?** The consistency check needs `prevLogTerm` for the entry just before
`nextIndex`. If that entry is the last one in the snapshot, its term must still be known.

### 3.3 "chunked snapshot transfer to lagging followers (~81,000 installs)"

**What.** If a follower needs entries the leader has already compacted away, the leader can't send them
any more. It sends its **snapshot** instead, in chunks (InstallSnapshot, Figure 13).

**How** (`sendSnapshotChunk`, `onInstallSnapshot`):
- Each chunk carries an **offset**. The follower acknowledges the offset it has reached, and the next
  chunk continues from there.
- If the leader has taken a newer snapshot in the meantime, the transfer restarts at offset 0.
- When it's complete, the follower:
  - **ignores** it if it's not newer than the follower's own commit index;
  - otherwise **keeps** its log suffix if it holds the snapshot's last entry (same index and term), or
    **discards** its whole log;
  - saves the snapshot durably and resets the state machine from it.
- The simulator uses 64-byte chunks, so even small snapshots take many chunks and every path runs.

**Why chunks?**
- Real snapshots can be gigabytes, bigger than any sensible message (gRPC's default limit is 4 MB).
- With one message, a single loss means resending everything.

**Why not:**
- **Just keep the log forever** so followers can always catch up: that brings back the unbounded growth.
- **Let the follower fetch the snapshot over a side channel** (HTTP download): possible, and some systems
  do it, but it needs a second protocol. Figure 13 keeps it inside Raft.

**Trap: "81,000" is high on purpose.** The simulator uses tiny snapshot intervals and constant crashes,
so followers fall behind a compaction point all the time. In production, installs are rare. The point of
the number is that **that path was exercised tens of thousands of times**, not that it happens that often.

The mutation `NAIVE_INSTALL_SNAPSHOT` (installs stale snapshots, or always discards the log) was caught
in 98 of 100 seeds.

### Likely follow-ups for bullet 3

| Question | Short answer |
|---|---|
| Can a snapshot lose data? | Only if it's taken at the wrong index or compaction runs before it's durable. Both are prevented, and both have mutations that are caught |
| What if the leader crashes mid-transfer? | The new leader starts its own transfer from offset 0. The follower drops the partial one |
| Why does the follower ignore a snapshot older than its commitIndex? | It already has everything the snapshot contains, so installing it would move its state backwards |
| Does the snapshot include client sessions? | From M4, yes (format v2). Otherwise a retry after a restore could be applied twice |

---

## 4. Bullet 4: testing

> Wrote a deterministic, seed-replayable simulator and 250 automated tests; mutation testing caught all 7
> deliberately injected protocol and storage bugs and exposed a commit-rule bug (Raft paper, Figure 8) in
> my own checker, which I traced and fixed.

### 4.1 "deterministic, seed-replayable simulator"

**What.** The whole cluster (nodes, network, disks, clients and time) runs in **one thread** on **virtual
time**. One seed drives one random generator that makes every choice. **Same seed ⇒ the exact same run,
event for event.** `SimulationDeterminismTest` checks that a run's trace hash is identical every time.

**How is that possible?**
- The protocol core is pure: `step(event) → Ready`. No threads, no clock, no I/O.
- The simulator feeds it events in an order chosen by the seed and runs the **real** `NodeDriver` and
  the **real** WAL on a simulated disk.
- So the simulator tests the production code, not a copy.

**Why.** A consensus bug that shows up once in 10,000 runs is impossible to debug if you can't replay it.
With seeds, `./gradlew :raft-sim:test -Psim.seed=327` reproduces it exactly, with a trace of every event
before the failure. Seeds 327 (M3), 4811 (M4) and 3064 (M5) were each debugged this way.

**Why not:**
- **Real threads and `sleep`s in tests:** flaky, and a failure can't be reproduced.
- **Black-box testing only (Jepsen):** finds real-world bugs, but slowly and not replayably. It
  complements the simulator, it doesn't replace it.

The approach is known from FoundationDB (deterministic simulation testing) and TigerBeetle (VOPR).
Mentioning that shows you know where the idea comes from.

**Trap.** The simulator is deterministic. The **real server is not**: it adds gRPC, threads and real
disks. The core and driver are the same code, but the glue around them is only covered by the real-process
tests (M5 `kill -9`).

### 4.2 "250 automated tests"

At the end of M3: unit tests on the pure core (one event in, check the effects), storage tests including
**property tests** (jqwik: crash at every byte offset of a write and check recovery), state-machine tests,
and simulator tests (the gate, mutation checks, determinism). `./gradlew build` ran them all in about 20 s.
By the end of M6 there were 411.

### 4.3 "mutation testing caught all 7 deliberately injected protocol and storage bugs"

**What.** A test that never fails proves nothing. So each checker was shown to catch the bug it's meant
to catch: one-line bugs are switched on in test runs, and the gate must fail.

**How.** `ProtocolMutation` and `StorageMutation` flags. Each hook is a single line marked
`// MUTATION (test only)`. Production code never sets them.

| # | Planted bug | What it breaks | Caught by (measured) |
|---|---|---|---|
| 1 | `SKIP_UP_TO_DATE_CHECK`: vote without comparing logs (§5.4.1) | a leader without committed entries | Leader Completeness, 97 of 100 |
| 2 | `COMMIT_OLD_TERM_BY_COUNT`: the Figure 8 bug | an old-term entry committed, then overwritten | Leader Completeness, 11 of 1,000 (batch size 1) |
| 3 | `TRUNCATE_ON_MATCH`: truncate even when entries match (§5.3) | committed entries deleted by a late message | 100 of 100 (Leader Completeness, replica divergence, apply-order guard) |
| 4 | Lying fsync: the disk returns without flushing | votes and entries lost on crash | Vote durability 50 of 50, Durability 50 of 50 |
| 5 | `SKIP_TORN_TAIL_CUT`: recovery keeps the torn bytes | garbage replayed | Durability, 100 of 100 |
| 6 | `SKIP_SNAPSHOT_DATA_FSYNC`: rename before the data is synced | an empty snapshot after a crash | Durability, 59 of 100 |
| 7 | `NAIVE_INSTALL_SNAPSHOT`: install stale snapshots or always discard the log | committed entries deleted on a follower | Durability, 98 of 100 |

Plus **control runs** with no mutation, which must show 0 violations: they prove the checkers don't cry
wolf.

**Know the rates, not just "all caught".** Two need explaining:
- **Figure 8: 11 of 1,000.** The bug needs a very specific history (an old-term entry on a majority, then
  a particular leader change). With normal batching the no-op travels together with the old entries and
  the window never opens (0 of 200), so the test uses `withMaxEntriesPerAppend(1)` to reach it.
  Designing the fault so the bug is reachable is part of the work.
- **Snapshot fsync: 59 of 100.** It needs a crash that happens to lose the unsynced snapshot bytes.

**Why planted bugs instead of a mutation tool (PIT)?** Generic tools flip random operators, and most of
those mutants break something trivial that any test catches. These seven are the bugs real Raft
implementations have actually had, aimed at specific checkers.

### 4.4 "exposed a commit-rule bug (Raft paper, Figure 8) in my own checker, which I traced and fixed"

Tell this as a story. It's the best one in the project.

1. **The symptom.** The first 5,000-seed gate run failed once (crash loop, 5 nodes, seed 327):
   *"Durability violated: n5 truncated committed entry 224."*
2. **Trace it.** I replayed the seed:
   - Entry 224 (term 27) was on several nodes but not committed. n3, which lacked it, won term 28.
   - n4 won term 29 and committed 224 through a majority **that didn't include n5**.
   - n5 crashed and restarted, still at term 27.
   - A **delayed** term-28 AppendEntries from n3 reached n5. Term 28 is newer than 27, so n5 correctly
     accepted it and overwrote its 224.
3. **Diagnosis.** The protocol was right; **my checker was wrong**. It assumed "a committed entry is never
   deleted by any node that has it". But Raft only guarantees that for nodes that have seen the commit
   term: a node stuck in an older term can still follow an old leader. That's the Figure 8 lesson: what
   matters is which terms a node has seen, not just which entries it holds.
4. **Fix.** Check only nodes whose term is at least the commit term (those follow only leaders that hold
   the entry, by Leader Completeness). The seed passed, every mutation was still caught at the same rate,
   and the gate was clean.

**Why it's worth telling:**
- It shows that testing tools need testing too.
- It shows the difference between "the code is wrong" and "my understanding of the spec is wrong".
- It shows the value of a replayable seed.
- It shows that you checked the fix didn't weaken the checker: the mutation rates stayed the same.

**Trap.** Don't call it "a bug in Raft" or "a bug in my Raft". It was a **false alarm in the checker**.
Saying it accurately is what makes the story credible.

### Likely follow-ups for bullet 4

| Question | Short answer |
|---|---|
| How do you know your checkers are right? | Mutations show they catch real bugs. Control runs show they don't fire on correct code. Seed 327 shows I fix the checker when it's wrong |
| What does a seed actually control? | Every random choice: delays, drops, duplicates, partitions, crash times, election timeouts, client operations |
| How long does the gate take? | 2 min 31 s for 20,000 runs at M3, because there's no real I/O or real waiting |
| What would you add next? | TLA+ for the design, follower reads, membership changes, a multi-machine benchmark |
| Biggest thing you learned? | Durability ordering (fsync before you speak) and Figure 8: committed means "on a majority **and** safe under any future leader", not just "on a majority" |

---

## 5. If they ask about the current state (end of M6)

| | At M3 (the bullets) | At the end of M6 |
|---|---|---|
| Gate | 20,000 runs, 0 violations | 5,000 seeds × 8 configurations = 40,000 runs, 0 violations |
| Invariants | 1–6 | 1–7 (adds linearizability of what clients saw) |
| Planted bugs | 7, all caught | 11, all caught |
| Tests | 250 | 411 |
| Beyond M3 | | exactly-once writes, ReadIndex reads, PreVote, CheckQuorum, gRPC, a real HTTP server, `kill -9` tests, Docker, group commit (14× write throughput), leader failover p50 199 ms |

## 6. Wording fixes worth considering for the resume

| Current wording | Risk | Safer |
|---|---|---|
| "6 formal correctness invariants" | sounds like formal verification | "6 safety invariants from the Raft paper, checked after every event" |
| "survived ~718,000 injected crashes" | sounds like real crashes | "~718,000 simulated crashes (345,000 mid-fsync)" |
| "Bounded … to at most 190 entries" | sounds like a hard limit | "kept each node's log under 190 entries (measured)" |
| "0 safety violations" | fine, if you never say "proved" | keep |

## 7. One-minute pitch

*"I built a Raft-based key-value store from scratch in Java: election, log replication, a write-ahead
log with crash recovery, and snapshots. The core is a pure function, step(event) returns effects, so
the same code runs in the server and in a deterministic simulator. The simulator injects drops,
duplicates, delays, one-way partitions and crashes, including in the middle of a disk sync, and checks
the Raft safety invariants after every event. 20,000 runs found no violations. To trust that, I planted
seven known Raft bugs, such as the Figure 8 commit bug and a lying fsync, and the checkers caught all of
them. The best moment was a failure on seed 327 that turned out to be my checker misunderstanding
Figure 8. I replayed it, fixed the checker, and confirmed it still caught every bug."*
