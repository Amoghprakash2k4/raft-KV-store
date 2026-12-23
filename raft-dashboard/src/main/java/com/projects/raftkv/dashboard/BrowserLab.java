package com.projects.raftkv.dashboard;

import com.projects.raftkv.sim.Json;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The Simulator and Blind bug test without a server (DESIGN.md P2): compiled to JavaScript by raft-playground
 * and called by web-static/worker.js, one seed per call, so the page can spread seeds over Web Workers. It runs
 * the same {@link SimJob#runOne} and {@link BlindTest#runPlanned} as the local dashboard. Everything goes in as
 * plain values and comes out as JSON, with the field names Jackson gives the same records.
 */
public final class BrowserLab {
    private BrowserLab() {}

    /** What GET /api/options answers, minus the benchmark defaults. */
    public static String options() {
        Json j = new Json().open('{');
        strings(j, "mixes", SimSettings.MIXES);
        strings(j, "mutations", SimSettings.mutations());
        strings(j, "checkers", SimJob.CHECKERS);
        j.name("bugs").open('[');
        for (BlindTest.Bug b : BlindTest.BUGS) {
            j.open('{').field("name", b.name()).field("what", b.what()).field("profile", b.profile().label).close('}');
        }
        return j.close(']').close('}').toString();
    }

    /** Validates simulator settings: {"label"} or {"error"}. */
    public static String checkSim(int nodes, int seeds, long firstSeed, String mix, boolean preVote, boolean checkQuorum,
                                  int batchWindowMs, String mutation) {
        try {
            SimSettings s = new SimSettings(nodes, seeds, firstSeed, mix, preVote, checkQuorum, batchWindowMs, mutation);
            return new Json().open('{').field("label", s.label()).close('}').toString();
        } catch (IllegalArgumentException e) {
            return error(e);
        }
    }

    /** One simulator seed: a {@link SimJob.Row}. */
    public static String simRow(long seed, int nodes, String mix, boolean preVote, boolean checkQuorum, int batchWindowMs,
                                String mutation) {
        SimSettings s = new SimSettings(nodes, 1, 1, mix, preVote, checkQuorum, batchWindowMs, mutation);
        Json j = new Json();
        row(j, SimJob.runOne(seed, s.toConfig()));
        return j.toString();
    }

    /**
     * Validates a blind test and deals out its bugs: {"label", "plan": [{seed, bug, profile}]} or {"error"}.
     *
     * @param bugs "NAME=count,NAME=count"
     * @param mix  empty = each bug under its own profile (the next three are then ignored)
     */
    public static String blindPlan(int nodes, int seeds, long firstSeed, long planSeed, String bugs, String mix,
                                   boolean preVote, boolean checkQuorum, int batchWindowMs) {
        try {
            BlindTest.Spec spec = new BlindTest.Spec(nodes, seeds, firstSeed, planSeed, parse(bugs),
                    fixed(mix, preVote, checkQuorum, batchWindowMs));
            Json j = new Json().open('{').field("label", spec.label()).name("plan").open('[');
            for (BlindTest.Planned p : BlindTest.plan(spec, planSeed)) {
                j.open('{').field("seed", p.seed()).field("bug", p.bug()).field("profile", p.profile().name()).close('}');
            }
            return j.close(']').close('}').toString();
        } catch (IllegalArgumentException e) {
            return error(e);
        }
    }

    /** One seed of a blind test's plan: a {@link BlindTest.Row}. */
    public static String blindRow(long seed, String bug, String profile, int nodes, String mix, boolean preVote,
                                  boolean checkQuorum, int batchWindowMs) {
        BlindTest.Row r = BlindTest.runPlanned(nodes, fixed(mix, preVote, checkQuorum, batchWindowMs),
                new BlindTest.Planned(seed, bug, BlindTest.Profile.valueOf(profile)));
        Json j = new Json().open('{').field("seed", r.seed()).field("bug", r.bug()).field("profile", r.profile())
                .field("flagged", r.flagged()).field("outcome", r.outcome()).field("message", r.message())
                .field("verdict", r.verdict()).name("stats");
        row(j, r.stats());
        return j.close('}').toString();
    }

    private static BlindTest.Fixed fixed(String mix, boolean preVote, boolean checkQuorum, int batchWindowMs) {
        return mix.isEmpty() ? null : new BlindTest.Fixed(mix, preVote, checkQuorum, batchWindowMs);
    }

    private static Map<String, Integer> parse(String bugs) {
        Map<String, Integer> out = new TreeMap<>();
        for (String part : bugs.split(",")) {
            int eq = part.indexOf('=');
            if (eq > 0) out.put(part.substring(0, eq), Integer.parseInt(part.substring(eq + 1)));
        }
        return out;
    }

    private static String error(IllegalArgumentException e) {
        return new Json().open('{').field("error", String.valueOf(e.getMessage())).close('}').toString();
    }

    private static void strings(Json j, String name, List<String> values) {
        j.name(name).open('[');
        values.forEach(j::value);
        j.close(']');
    }

    private static void row(Json j, SimJob.Row r) {
        j.open('{').field("seed", r.seed()).field("outcome", r.outcome()).field("message", r.message())
                .field("elections", r.elections()).field("maxTerm", r.maxTerm()).field("crashes", r.crashes())
                .field("midWriteCrashes", r.midWriteCrashes()).field("partitions", r.partitions()).field("pauses", r.pauses())
                .field("ops", r.ops()).field("writes", r.writes()).field("reads", r.reads()).field("timeouts", r.timeouts())
                .field("redirects", r.redirects()).field("dedupHits", r.dedupHits()).field("unknownAtEnd", r.unknownAtEnd())
                .field("linSteps", r.linSteps()).field("maxCommitIndex", r.maxCommitIndex())
                .field("snapshotsTaken", r.snapshotsTaken()).field("snapshotsInstalled", r.snapshotsInstalled())
                .field("newLeadersAfterScenario", r.newLeadersAfterScenario()).field("stepDownMs", r.stepDownMs())
                .field("slowestClientIdleMs", r.slowestClientIdleMs()).field("avgBatch", r.avgBatch())
                .field("maxBatch", r.maxBatch()).field("events", r.events()).field("failedAtMs", r.failedAtMs()).close('}');
    }
}
