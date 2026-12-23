package com.projects.raftkv.playground;

import com.projects.raftkv.dashboard.BrowserLab;
import com.projects.raftkv.sim.LiveCluster;
import org.teavm.jso.JSExport;

/**
 * The functions the web pages call: the cluster playground (docs/playground/app.js) and the online dashboard's
 * workers (raft-dashboard, web-static/worker.js). Everything behind them is the project's ordinary Java, compiled
 * to JavaScript by TeaVM; the pages only draw what these return. Seeds are doubles because that is what a
 * JavaScript number is.
 */
public final class Playground {
    private static LiveCluster cluster;

    private Playground() {}

    public static void main(String[] args) {}

    // ---------------------------------------------------------------- the live cluster

    @JSExport public static void reset(int seed, int nodes) { cluster = new LiveCluster(seed, nodes); }

    @JSExport public static void advance(int ms) { cluster.advance(ms); }

    @JSExport public static String state() { return cluster.stateJson(); }

    @JSExport public static void crash(int node) { cluster.crash(node); }

    @JSExport public static void restart(int node) { cluster.restart(node); }

    @JSExport public static void setCutOff(int node, boolean cutOff) { cluster.setCutOff(node, cutOff); }

    @JSExport public static int put(String key, String value) { return cluster.put(key, value); }

    @JSExport public static int get(String key) { return cluster.get(key); }

    // ---------------------------------------------------------------- simulator and blind bug test

    @JSExport public static String options() { return BrowserLab.options(); }

    @JSExport public static String checkSim(int nodes, int seeds, double firstSeed, String mix, boolean preVote,
                                            boolean checkQuorum, int batchWindowMs, String mutation) {
        return BrowserLab.checkSim(nodes, seeds, (long) firstSeed, mix, preVote, checkQuorum, batchWindowMs, mutation);
    }

    @JSExport public static String simRow(double seed, int nodes, String mix, boolean preVote, boolean checkQuorum,
                                          int batchWindowMs, String mutation) {
        return BrowserLab.simRow((long) seed, nodes, mix, preVote, checkQuorum, batchWindowMs, mutation);
    }

    @JSExport public static String blindPlan(int nodes, int seeds, double firstSeed, double planSeed, String bugs, String mix,
                                             boolean preVote, boolean checkQuorum, int batchWindowMs) {
        return BrowserLab.blindPlan(nodes, seeds, (long) firstSeed, (long) planSeed, bugs, mix, preVote, checkQuorum, batchWindowMs);
    }

    @JSExport public static String blindRow(double seed, String bug, String profile, int nodes, String mix, boolean preVote,
                                            boolean checkQuorum, int batchWindowMs) {
        return BrowserLab.blindRow((long) seed, bug, profile, nodes, mix, preVote, checkQuorum, batchWindowMs);
    }
}
