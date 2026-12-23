package com.projects.raftkv.sim;

import com.projects.raftkv.client.ClientSession;
import com.projects.raftkv.client.ClientSession.Attempt;
import com.projects.raftkv.client.ClientSession.Decision;
import com.projects.raftkv.client.ClientSession.Reply;
import com.projects.raftkv.core.EntryPayload;
import com.projects.raftkv.core.Event;
import com.projects.raftkv.core.LogEntry;
import com.projects.raftkv.core.LogView;
import com.projects.raftkv.core.Message;
import com.projects.raftkv.core.NodeId;
import com.projects.raftkv.core.PersistentState;
import com.projects.raftkv.core.RaftConfig;
import com.projects.raftkv.core.RaftNodeCore;
import com.projects.raftkv.core.RaftStatus;
import com.projects.raftkv.core.Role;
import com.projects.raftkv.core.SoftState;
import com.projects.raftkv.node.NodeDriver;
import com.projects.raftkv.node.ProposalOutcome;
import com.projects.raftkv.node.ReadOutcome;
import com.projects.raftkv.statemachine.KvCodec;
import com.projects.raftkv.statemachine.KvCommand;
import com.projects.raftkv.statemachine.KvResult;
import com.projects.raftkv.statemachine.KvStateMachine;
import com.projects.raftkv.storage.disk.SimDisk;
import com.projects.raftkv.storage.wal.FileWalStorage;
import com.projects.raftkv.storage.wal.WalOptions;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.SortedMap;
import java.util.SplittableRandom;
import java.util.stream.IntStream;

/**
 * A simulated cluster steered by hand instead of by a fault schedule: the browser playground
 * (raft-playground, DESIGN.md P1). Like {@link Simulation}, each node is the real NodeDriver, core, state
 * machine and write-ahead log on a {@link SimDisk}, on virtual time, with the safety checkers run after
 * every event. What differs: the caller advances time and crashes, cuts off and restarts nodes, there is
 * one client whose operations the caller queues, and messages in flight are visible so they can be drawn.
 *
 * <p>Links are slower (40–70 ms) and timeouts longer than in {@link Simulation}, so that a person can follow
 * a slowed-down run; no message is lost unless it crosses a cut or its receiver is down. No snapshots.
 */
public final class LiveCluster {
    private static final int TICK_MS = 10;
    private static final int ELECTION_TICKS = 40;    // 400–800 ms
    private static final int HEARTBEAT_TICKS = 15;   // 150 ms
    private static final int MIN_DELAY_MS = 40, MAX_DELAY_MS = 70;
    private static final ClientSession.Config CLIENT = new ClientSession.Config(1_000, 200);
    private static final int LOG_SHOWN = 8, NEWS_KEPT = 200, OPS_KEPT = 50;
    private static final int CLIENT_END = 0;         // the client's id as a packet's end

    private record Scheduled(long time, long seq, Runnable action) {}

    /** A message on the wire, for drawing. A lost one is shown leaving and never arrives. */
    private record Packet(long id, int from, int to, String kind, long sentAt, long arrivesAt, boolean lost) {}

    /** A client request a node received: which attempt it was, and which node must answer it. */
    private record Delivery(long attemptId, int node) {}

    private record News(long id, long atMs, String kind, String text) {}

    private static final class Node {
        final NodeId id;
        final SimDisk disk;
        final NodeLogTracker tracker;
        NodeDriver driver;           // null while crashed
        KvStateMachine data;
        int incarnation;
        boolean cutOff;
        SoftState lastSoft;
        long lastApplied = -1;

        Node(NodeId id, SimDisk disk, NodeLogTracker tracker) {
            this.id = id;
            this.disk = disk;
            this.tracker = tracker;
        }
    }

    /** One client operation, from the click to the answer. */
    public static final class Op {
        private final int number;
        private final KvCommand command;
        private long startedAt = -1, doneAt = -1;
        private int attempts;
        private boolean ok;
        private String result;       // a read's value; null if the key is absent

        private Op(int number, KvCommand command) {
            this.number = number;
            this.command = command;
        }
        public boolean done() { return doneAt >= 0; }
        public boolean ok() { return ok; }
        public String result() { return result; }
    }

    private final List<NodeId> members;
    private final List<Node> nodes = new ArrayList<>();
    private final SplittableRandom netRng, nodeRng;
    private final PriorityQueue<Scheduled> queue = new PriorityQueue<>(
            (a, b) -> a.time != b.time ? Long.compare(a.time, b.time) : Long.compare(a.seq, b.seq));
    private final List<Packet> packets = new ArrayList<>();
    private final Deque<News> news = new ArrayDeque<>();
    private final ClientSession session;
    private final List<Op> ops = new ArrayList<>();   // ops.get(n - 1) is operation n
    private int nextOp;                               // index in ops of the next one to start
    private final Map<Long, Delivery> deliveries = new HashMap<>();

    private final ElectionSafetyChecker electionSafety = new ElectionSafetyChecker();
    private final VoteDurabilityChecker voteDurability = new VoteDurabilityChecker();
    private final LogMatchingChecker logMatching = new LogMatchingChecker();
    private final LeaderAppendOnlyChecker leaderAppendOnly = new LeaderAppendOnlyChecker();
    private final StateMachineSafetyChecker stateMachineSafety = new StateMachineSafetyChecker();
    private final ReplicaStateChecker replicaState = new ReplicaStateChecker();
    private final LeaderCompletenessChecker leaderCompleteness = new LeaderCompletenessChecker();
    private final DurabilityChecker durability;

    private long now, seq, packetIds, newsIds, deliveryIds, eventsChecked;
    private String violation;

    public LiveCluster(long seed, int clusterSize) {
        SplittableRandom root = new SplittableRandom(seed);
        netRng = root.split();
        nodeRng = root.split();
        SplittableRandom diskRng = root.split();
        members = IntStream.rangeClosed(1, clusterSize).mapToObj(NodeId::new).toList();
        durability = new DurabilityChecker(members, true);
        session = new ClientSession(1, members, root.split(), CLIENT);
        for (NodeId id : members) {
            nodes.add(new Node(id, new SimDisk(diskRng.split()), new NodeLogTracker(leaderCompleteness::committedHashAt)));
        }
        for (Node n : nodes) start(n);
        say("info", "The cluster starts. Nobody leads yet: the first server to time out will ask for votes.");
    }

    // ---------------------------------------------------------------- what the visitor can do

    /** Runs the cluster for {@code ms} of its own time. Stops for good at a safety violation. */
    public void advance(int ms) {
        long end = now + ms;
        checked(() -> {
            while (!queue.isEmpty() && queue.peek().time <= end) {
                Scheduled s = queue.poll();
                now = s.time;
                s.action.run();
            }
        });
        now = end;
        packets.removeIf(p -> p.arrivesAt <= now);
    }

    private void checked(Runnable action) {
        if (violation != null) return;
        try {
            action.run();
        } catch (InvariantViolation e) {
            violation = e.getMessage();
            say("bad", "SAFETY VIOLATION: " + violation);
        }
    }

    /** Power loss: memory is gone, unsynced disk writes are lost or torn. */
    public void crash(int id) {
        Node n = node(id);
        if (n.driver == null) return;
        boolean led = n.driver.status().soft().role() == Role.LEADER;
        n.disk.crash();
        n.driver = null;
        n.data = null;
        say("bad", "Server " + id + " crashed" + (led
                ? ". It was the leader, so its heartbeats stop and the others will soon notice." : "."));
    }

    public void restart(int id) {
        Node n = node(id);
        if (n.driver != null) return;
        checked(() -> start(n));
        if (violation != null) return;
        say("info", "Server " + id + " restarted and recovered " + n.driver.log().lastIndex()
                + " log entries from its disk. The leader will send what it missed.");
    }

    /** Nodes that are cut off can reach each other, but not the rest. The client can reach everyone. */
    public void setCutOff(int id, boolean cutOff) {
        Node n = node(id);
        if (n.cutOff == cutOff) return;
        n.cutOff = cutOff;
        say(cutOff ? "bad" : "info", "Server " + id + (cutOff ? " is cut off from the main network. It keeps running."
                : " is back on the main network."));
    }

    /** Queues a write; returns the operation's number. */
    public int put(String key, String value) { return submit(new KvCommand.Put(key, value)); }

    /** Queues a linearizable read (ReadIndex); returns the operation's number. */
    public int get(String key) { return submit(new KvCommand.Get(key)); }

    // ---------------------------------------------------------------- what the visitor can see

    public Op op(int number) { return ops.get(number - 1); }

    public boolean isUp(int id) { return node(id).driver != null; }

    /** The leader of the highest term among running nodes, or 0. */
    public int leader() {
        int leader = 0;
        long term = -1;
        for (Node n : nodes) {
            if (n.driver == null) continue;
            RaftStatus s = n.driver.status();
            if (s.hard().currentTerm() > term) {
                term = s.hard().currentTerm();
                leader = 0;
            }
            if (s.hard().currentTerm() == term && s.soft().role() == Role.LEADER) leader = n.id.value();
        }
        return leader;
    }

    /** The key-value data node {@code id} has applied (empty while it is down). */
    public SortedMap<String, String> data(int id) {
        KvStateMachine d = node(id).data;
        return d == null ? new java.util.TreeMap<>() : d.view();
    }

    /** The first safety violation, or null. */
    public String violation() { return violation; }

    /** Everything the page draws, as one JSON object. */
    public String stateJson() {
        Json j = new Json();
        j.open('{').field("now", now).field("leader", leader()).field("eventsChecked", eventsChecked)
                .field("violation", violation);
        j.name("nodes").open('[');
        for (Node n : nodes) node(j, n);
        j.close(']').name("packets").open('[');
        for (Packet p : packets) {
            j.open('{').field("id", p.id).field("from", p.from).field("to", p.to).field("kind", p.kind)
                    .field("sentAt", p.sentAt).field("arrivesAt", p.arrivesAt).field("lost", p.lost).close('}');
        }
        j.close(']').name("ops").open('[');
        for (Op o : ops.subList(Math.max(0, ops.size() - OPS_KEPT), ops.size())) {
            j.open('{').field("n", o.number).field("read", o.command instanceof KvCommand.Get).field("key", o.command.key())
                    .field("value", o.command instanceof KvCommand.Put p ? p.value() : null)
                    .field("startedAt", o.startedAt).field("doneAt", o.doneAt).field("attempts", o.attempts)
                    .field("ok", o.ok).field("result", o.result).close('}');
        }
        j.close(']').name("news").open('[');
        for (News w : news) {
            j.open('{').field("id", w.id).field("at", w.atMs).field("kind", w.kind).field("text", w.text).close('}');
        }
        return j.close(']').close('}').toString();
    }

    private void node(Json j, Node n) {
        j.open('{').field("id", n.id.value()).field("up", n.driver != null).field("cutOff", n.cutOff);
        if (n.driver != null) {
            RaftStatus s = n.driver.status();
            LogView log = n.driver.log();
            j.field("role", s.soft().role().name()).field("term", s.hard().currentTerm())
                    .field("commit", s.commitIndex()).field("last", log.lastIndex());
            j.name("log").open('[');
            for (long i = Math.max(1, log.lastIndex() - LOG_SHOWN + 1); i <= log.lastIndex(); i++) {
                LogEntry e = log.entryAt(i).orElseThrow();
                j.open('{').field("i", i).field("term", e.term()).field("text", describe(e))
                        .field("committed", i <= s.commitIndex()).close('}');
            }
            j.close(']').name("data").open('{');
            n.data.view().forEach(j::field);
            j.close('}');
        }
        j.close('}');
    }

    private static String describe(LogEntry e) {
        return switch (e.payload()) {
            case EntryPayload.Noop x -> "new leader";
            case EntryPayload.Command c -> KvCodec.decodeRequest(c.data()).command() instanceof KvCommand.Put p
                    ? p.key() + " = " + p.value() : "?";
        };
    }

    // ---------------------------------------------------------------- nodes

    private Node node(int id) { return nodes.get(id - 1); }

    private void at(long time, Runnable action) { queue.add(new Scheduled(time, seq++, action)); }

    private void start(Node n) {
        int incarnation = ++n.incarnation;
        FileWalStorage wal = FileWalStorage.open(n.disk, WalOptions.DEFAULTS);
        PersistentState recovered = wal.loadAll();
        durability.onRecover(now, n.id, recovered);
        n.tracker.restart(recovered);
        stateMachineSafety.onRestart(n.id);
        n.data = new KvStateMachine();
        RaftConfig config = new RaftConfig(n.id, members, ELECTION_TICKS, HEARTBEAT_TICKS, 64)
                .withPreVote(true).withCheckQuorum(true);
        n.driver = NodeDriver.create(new RaftNodeCore(config, recovered, nodeRng.split()),
                new TrackedStorage(wal, n.tracker, durability, n.id), this::send, n.data,
                this::onProposal, this::onRead, 0);
        n.lastSoft = null;
        n.lastApplied = -1;
        observe(n);
        at(now + 1 + nodeRng.nextInt(TICK_MS), () -> tick(n, incarnation));
    }

    private void tick(Node n, int incarnation) {
        if (n.driver == null || n.incarnation != incarnation) return;   // the process died
        handle(n, new Event.Tick());
        at(now + TICK_MS, () -> tick(n, incarnation));
    }

    private void handle(Node n, Event e) {
        n.driver.handle(e);
        observe(n);
    }

    /** Every safety checker, against this node's state right after an event (as in {@link Simulation}). */
    private void observe(Node n) {
        eventsChecked++;
        RaftStatus s = n.driver.status();
        LogView log = n.driver.log();
        NodeLogTracker.Change change = n.tracker.refresh(log);
        electionSafety.observe(now, s);
        voteDurability.observe(now, s);
        leaderAppendOnly.observe(now, s, n.tracker.lastIndex(), change.truncated());
        logMatching.observe(now, s.id(), log, n.tracker, change.fromIndex());
        stateMachineSafety.observe(now, s, log);
        leaderCompleteness.observe(now, s, n.tracker);
        durability.observeCommit(now, s, log);
        if (s.lastApplied() != n.lastApplied) {
            replicaState.observe(now, s.id(), s.lastApplied(), n.data.stateHash());
            n.lastApplied = s.lastApplied();
        }
        if (!s.soft().equals(n.lastSoft)) {
            narrate(n, n.lastSoft, s.soft());
            n.lastSoft = s.soft();
        }
    }

    private void narrate(Node n, SoftState before, SoftState after) {
        Role was = before == null ? Role.FOLLOWER : before.role();
        if (was == after.role()) return;
        String who = "Server " + n.id.value();
        switch (after.role()) {
            case PRE_CANDIDATE -> say("vote", who + " has not heard from a leader and asks the others whether it could win an election.");
            case CANDIDATE -> say("vote", who + " asks for votes in term " + after.term() + ".");
            case LEADER -> say("good", who + " is the leader of term " + after.term() + ": a majority voted for it.");
            case FOLLOWER -> {
                if (was == Role.LEADER) say("info", who + " stops leading: it "
                        + (after.term() > before.term() ? "learned of a newer term." : "can no longer reach a majority."));
            }
        }
    }

    // ---------------------------------------------------------------- network

    private int delay() { return MIN_DELAY_MS + netRng.nextInt(MAX_DELAY_MS - MIN_DELAY_MS + 1); }

    private long launch(int from, int to, String kind, boolean lost) {
        long arrivesAt = now + delay();
        packets.add(new Packet(++packetIds, from, to, kind, now, arrivesAt, lost));
        return arrivesAt;
    }

    private void send(Message m) {
        Node from = node(m.from().value()), to = node(m.to().value());
        boolean lost = from.cutOff != to.cutOff;
        long arrivesAt = launch(from.id.value(), to.id.value(), kind(m), lost);
        if (lost) return;
        at(arrivesAt, () -> {
            if (to.driver != null) handle(to, new Event.MessageReceived(m));
        });
    }

    private static String kind(Message m) {
        return switch (m) {
            case Message.AppendEntries a -> a.entries().isEmpty() ? "heartbeat" : "entries";
            case Message.AppendEntriesResponse a -> "ack";
            case Message.PreVote v -> "voteRequest";
            case Message.RequestVote v -> "voteRequest";
            case Message.PreVoteResponse v -> v.granted() ? "voteYes" : "voteNo";
            case Message.RequestVoteResponse v -> v.voteGranted() ? "voteYes" : "voteNo";
            case Message.InstallSnapshot s -> "entries";
            case Message.InstallSnapshotResponse s -> "ack";
        };
    }

    // ---------------------------------------------------------------- the client

    private int submit(KvCommand c) {
        ops.add(new Op(ops.size() + 1, c));
        startNextOp();
        return ops.size();
    }

    private void startNextOp() {
        if (session.busy() || nextOp == ops.size()) return;
        Op op = ops.get(nextOp++);
        op.startedAt = now;
        dispatch(op, op.command instanceof KvCommand.Get g ? session.read(g.key()) : session.write(op.command));
    }

    private void dispatch(Op op, Attempt a) {
        at(now + a.delayMs(), () -> {
            op.attempts++;
            Node to = node(a.target().value());
            at(launch(CLIENT_END, to.id.value(), a.read() ? "read" : "write", false), () -> {
                if (to.driver == null) return;
                long delivery = ++deliveryIds;
                deliveries.put(delivery, new Delivery(a.attemptId(), to.id.value()));
                if (a.read()) {
                    to.driver.read(delivery, a.payload());
                    observe(to);
                } else {
                    handle(to, new Event.ProposeCommand(delivery, a.payload()));
                }
            });
            at(now + CLIENT.timeoutMs(), () -> {
                Decision d = session.onTimeout(a.attemptId());
                if (d instanceof Decision.Send) say("info", "The client got no answer from server " + a.target().value() + " and tries another server.");
                act(op, d);
            });
        });
    }

    private void onProposal(ProposalOutcome o) {
        reply(o.proposalId(), switch (o) {
            case ProposalOutcome.Committed c -> new Reply.Ok(c.result());
            case ProposalOutcome.Rejected r -> new Reply.NotLeader(r.leaderHint());
            case ProposalOutcome.Lost l -> new Reply.Retry();
            case ProposalOutcome.Unknown u -> new Reply.Retry();
        });
    }

    private void onRead(ReadOutcome o) {
        reply(o.readId(), switch (o) {
            case ReadOutcome.Ok ok -> new Reply.Ok(ok.result());
            case ReadOutcome.Rejected r -> new Reply.NotLeader(r.leaderHint());
        });
    }

    private void reply(long delivery, Reply r) {
        Delivery d = deliveries.remove(delivery);
        Op op = ops.get(nextOp - 1);                   // one in flight; the session ignores older attempts
        at(launch(d.node(), CLIENT_END, r instanceof Reply.Ok ? "answer" : "redirect", false),
                () -> act(op, session.onReply(d.attemptId(), r)));
    }

    private void act(Op op, Decision d) {
        switch (d) {
            case Decision.Ignore i -> { }
            case Decision.Send s -> dispatch(op, s.attempt());
            case Decision.Completed c -> {
                op.doneAt = now;
                KvResult r = KvCodec.decodeResult(c.result());
                op.ok = r instanceof KvResult.Value;
                boolean read = op.command instanceof KvCommand.Get;
                if (read && r instanceof KvResult.Value v) op.result = v.value().orElse(null);
                String key = "\"" + op.command.key() + "\"";
                say("good", read ? "The client read " + key + ": " + (op.result == null ? "no such key." : "\"" + op.result + "\".")
                        : "The write to " + key + " is confirmed: a majority has it on disk.");
                startNextOp();
            }
        }
    }

    private void say(String kind, String text) {
        news.addLast(new News(++newsIds, now, kind, text));
        if (news.size() > NEWS_KEPT) news.removeFirst();
    }
}
