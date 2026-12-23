package com.projects.raftkv.dashboard;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/**
 * The online Simulator and Blind bug test give the results of the local dashboard: the committed raft.js and
 * results.js, run in Node.js, against {@link SimJob#run} and {@link BlindTest#run}. Every planted bug is included,
 * failure messages and traces too, since a broken node is where JavaScript could behave differently from the JVM.
 * Out-of-date files are rebuilt with {@code ./gradlew :raft-playground:site}. Skipped without Node.js.
 */
class LabParityTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final String SCRIPT = """
            const raft = require(process.argv[1]), lab = require(process.argv[2]);
            const { sims, blinds } = JSON.parse(require('fs').readFileSync(process.argv[3], 'utf8'));
            const out = { options: JSON.parse(raft.options()), sims: [], blinds: [] };
            for (const s of sims) {
              const rows = [];
              for (let i = s.seeds - 1; i >= 0; i--) rows.push(JSON.parse(raft.simRow(s.firstSeed + i, ...lab.simArgs(s))));
              out.sims.push(lab.simResult(s, rows, 0));
            }
            for (const s of blinds) {
              const { plan } = JSON.parse(raft.blindPlan(s.nodes, s.seeds, s.firstSeed, s.planSeed, lab.bugArg(s.bugs), ...lab.fixedArgs(s.settings)));
              const rows = plan.map(p => JSON.parse(raft.blindRow(p.seed, p.bug, p.profile, s.nodes, ...lab.fixedArgs(s.settings))));
              out.blinds.push(lab.blindResult(s, s.planSeed, rows, 0, out.options.bugs));
            }
            require('fs').writeFileSync(process.argv[4], JSON.stringify(out));
            """;

    @Test
    void theOnlineLabMatchesTheLocalOne() throws Exception {
        assumeTrue(hasNode(), "Node.js is not installed");
        List<SimSettings> sims = sims();
        List<BlindTest.Spec> blinds = blinds();
        Path dir = Files.createTempDirectory("lab-parity");
        Path in = dir.resolve("in.json"), out = dir.resolve("out.json"), log = dir.resolve("log.txt");
        try {
            JSON.writeValue(in.toFile(), Map.of("sims", sims, "blinds", blinds));
            Process node = new ProcessBuilder("node", "-e", SCRIPT, System.getProperty("playground.js"),
                    System.getProperty("results.js"), in.toString(), out.toString())
                    .redirectErrorStream(true).redirectOutput(log.toFile()).start();
            List<JsonNode> simResults = new ArrayList<>(), blindResults = new ArrayList<>();
            for (SimSettings s : sims) simResults.add(JSON.valueToTree(SimJob.run(s, new AtomicBoolean(), p -> { })));
            for (BlindTest.Spec s : blinds) blindResults.add(JSON.valueToTree(BlindTest.run(s, new AtomicBoolean(), p -> { })));
            assertThat(node.waitFor()).as(Files.readString(log)).isZero();

            JsonNode js = JSON.readTree(out.toFile());
            for (int i = 0; i < sims.size(); i++) same(sims.get(i).label(), js.at("/sims/" + i), simResults.get(i));
            for (int i = 0; i < blinds.size(); i++) same(blinds.get(i).label(), js.at("/blinds/" + i), blindResults.get(i));
            assertThat(blindResults.get(0).path("caught").asInt()).as("the comparison covers caught bugs").isGreaterThan(5);
        } finally {
            for (Path p : List.of(in, out, log, dir)) Files.deleteIfExists(p);
        }
    }

    /** Every mutation under the mix that shows it best, and every mix without one. */
    private static List<SimSettings> sims() {
        List<SimSettings> out = new ArrayList<>();
        for (String mix : SimSettings.MIXES) out.add(new SimSettings(3, 2, 7, mix, true, true, 0, "none"));
        for (String m : SimSettings.mutations()) {
            String mix = m.startsWith("READ_") ? "leaderHunting"
                    : m.startsWith("SEND_") || m.startsWith("SKIP_TORN") || m.startsWith("SKIP_SNAPSHOT") ? "crashLoop" : "chaos";
            out.add(new SimSettings(3, 3, 40, mix, false, false, m.startsWith("SEND_") ? 2 : 0, m));
        }
        return out;
    }

    private static List<BlindTest.Spec> blinds() {
        Map<String, Integer> all = new TreeMap<>();
        for (BlindTest.Bug b : BlindTest.BUGS) all.put(b.name(), 2);
        return List.of(new BlindTest.Spec(5, 30, 1, 42, all, null),
                new BlindTest.Spec(3, 30, 100, 987_654_321, all, new BlindTest.Fixed("crashLoop", false, true, 2)));
    }

    private static void same(String label, JsonNode js, JsonNode java) {
        assertThat(js.path("rows").size()).as(label).isEqualTo(java.path("rows").size());
        for (int i = 0; i < java.path("rows").size(); i++) {
            assertThat(normal(js.path("rows").get(i))).as(label + ", row " + i).isEqualTo(normal(java.path("rows").get(i)));
        }
        assertThat(normal(js)).as(label).isEqualTo(normal(java));
    }

    /** Drops the wall-clock time, writes 3 and 3.0 alike, and spells TeaVM's {@code Optional} text as the JDK does. */
    private static String normal(JsonNode n) {
        if (n.isObject()) {
            TreeMap<String, String> fields = new TreeMap<>();
            for (Map.Entry<String, JsonNode> e : ((ObjectNode) n).properties()) {
                if (!e.getKey().equals("wallMs")) fields.put(e.getKey(), normal(e.getValue()));
            }
            return fields.toString();
        }
        if (n.isArray()) {
            List<String> items = new ArrayList<>();
            n.forEach(x -> items.add(normal(x)));
            return items.toString();
        }
        if (n.isNumber()) return String.valueOf(n.asDouble());
        String s = n.toString().replace("Optional.empty()", "Optional.empty").replaceAll("Optional\\.of\\(([^()]*)\\)", "Optional[$1]");
        return s.substring(0, Math.min(s.length(), 50_000));   // SimJob cuts messages at 60,000, before the respelling
    }

    private static boolean hasNode() throws InterruptedException {
        try {
            return new ProcessBuilder("node", "--version").start().waitFor() == 0;
        } catch (IOException e) {
            return false;
        }
    }
}
