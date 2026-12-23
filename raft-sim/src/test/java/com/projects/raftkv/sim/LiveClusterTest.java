package com.projects.raftkv.sim;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.SplittableRandom;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The hand-controlled cluster behind the browser playground: what a visitor can do, and that it stays correct. */
class LiveClusterTest {

    private static LiveCluster withLeader(int nodes, long seed) {
        LiveCluster c = new LiveCluster(seed, nodes);
        until(c, () -> c.leader() != 0, "a first leader");
        return c;
    }

    private static void until(LiveCluster c, java.util.function.BooleanSupplier done, String what) {
        for (int i = 0; i < 2_000 && !done.getAsBoolean(); i++) c.advance(10);
        assertThat(done.getAsBoolean()).as(what + " within 20 s of cluster time").isTrue();
    }

    private static void write(LiveCluster c, String key, String value) {
        int n = c.put(key, value);
        until(c, () -> c.op(n).done(), "write " + key);
        assertThat(c.op(n).ok()).isTrue();
    }

    private static String read(LiveCluster c, String key) {
        int n = c.get(key);
        until(c, () -> c.op(n).done(), "read " + key);
        return c.op(n).result();
    }

    @ParameterizedTest @ValueSource(ints = {3, 5})
    void electsALeaderAndReplicatesAWriteToEveryNode(int nodes) {
        LiveCluster c = withLeader(nodes, 1);
        write(c, "city", "Pune");
        assertThat(read(c, "city")).isEqualTo("Pune");
        c.advance(1_000);
        for (int id = 1; id <= nodes; id++) assertThat(c.data(id)).containsEntry("city", "Pune");
    }

    @Test
    void aCrashedLeaderIsReplacedLosesNothingAndCatchesUpAfterRestart() {
        LiveCluster c = withLeader(3, 2);
        write(c, "a", "1");
        int old = c.leader();
        c.crash(old);
        assertThat(c.isUp(old)).isFalse();
        until(c, () -> c.leader() != 0, "a new leader");
        assertThat(c.leader()).isNotEqualTo(old);
        assertThat(read(c, "a")).isEqualTo("1");
        write(c, "b", "2");
        c.restart(old);
        until(c, () -> "2".equals(c.data(old).get("b")), "the restarted node catching up");
        assertThat(c.data(old)).containsEntry("a", "1");
    }

    @Test
    void aLeaderCutOffFromTheOthersIsReplacedAndRejoins() {
        LiveCluster c = withLeader(5, 3);
        int old = c.leader();
        c.setCutOff(old, true);
        until(c, () -> c.leader() != 0 && c.leader() != old, "a new leader on the majority side");
        write(c, "k", "v");
        assertThat(c.data(old)).doesNotContainKey("k");
        c.setCutOff(old, false);
        until(c, () -> "v".equals(c.data(old).get("k")), "the old leader catching up");
    }

    @Test
    void withoutAMajorityNothingCommitsUntilOneReturns() {
        LiveCluster c = withLeader(3, 4);
        c.crash(1);
        c.crash(2);
        int n = c.put("k", "v");
        c.advance(10_000);
        assertThat(c.op(n).done()).isFalse();
        assertThat(c.leader()).isZero();
        c.restart(1);
        until(c, () -> c.op(n).done(), "the write, once two nodes are up");
        assertThat(c.data(3)).containsEntry("k", "v");
    }

    @Test
    void operationsQueueAndRunInOrder() {
        LiveCluster c = withLeader(3, 5);
        c.put("k", "1");
        c.put("k", "2");
        int last = c.get("k");
        until(c, () -> c.op(last).done(), "the queue");
        assertThat(c.op(last).result()).isEqualTo("2");
    }

    /** Random clicking: every invariant checker runs after every event, and a violation throws. */
    @Test
    void randomClickingNeverBreaksSafety() {
        for (long seed = 1; seed <= 60; seed++) {
            SplittableRandom rng = new SplittableRandom(seed);
            int nodes = rng.nextBoolean() ? 3 : 5;
            LiveCluster c = new LiveCluster(seed, nodes);
            for (int i = 0; i < 80; i++) {
                int id = 1 + rng.nextInt(nodes);
                switch (rng.nextInt(6)) {
                    case 0 -> c.crash(id);
                    case 1, 2 -> c.restart(id);
                    case 3 -> c.setCutOff(id, rng.nextBoolean());
                    case 4 -> c.get("k" + rng.nextInt(3));
                    default -> c.put("k" + rng.nextInt(3), "v" + i);
                }
                c.advance(rng.nextInt(1_500));
            }
            for (int id = 1; id <= nodes; id++) {
                c.restart(id);
                c.setCutOff(id, false);
            }
            int last = c.put("end", "x");
            until(c, () -> c.op(last).done(), "seed " + seed + ": recovery once everything is healed");
            assertThat(c.violation()).as("seed " + seed).isNull();
        }
    }

    @Test
    void sameSeedAndClicksGiveTheSameState() {
        assertThat(scripted()).isEqualTo(scripted());
    }

    private static String scripted() {
        LiveCluster c = withLeader(3, 9);
        c.put("k", "v");
        c.advance(70);
        c.crash(c.leader());
        c.advance(3_000);
        return c.stateJson();
    }

    @Test
    void theJsonEscapesWhatTheVisitorTypes() {
        LiveCluster c = withLeader(3, 1);
        write(c, "q\"\\\n", "<b>\u0001");
        c.advance(500);
        assertThat(c.stateJson()).contains("q\\\"\\\\\\n").contains("<b>\\u0001").doesNotContain("\n");
    }

    @Test
    void packetsInFlightAreReportedAndMessagesAcrossACutAreMarkedLost() {
        LiveCluster c = withLeader(3, 1);
        c.setCutOff(c.leader(), true);
        until(c, () -> c.stateJson().contains("\"lost\":true"), "a lost packet");
    }
}
