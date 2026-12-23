package com.projects.raftkv.playground;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.projects.raftkv.sim.LiveCluster;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/**
 * The committed docs/playground/raft.js does exactly what the Java does: the same seeds and clicks give the
 * same state, byte for byte, in JavaScript and on the JVM. Fails if raft.js is out of date
 * ({@code ./gradlew :raft-playground:site}). Skipped without Node.js.
 */
class BrowserParityTest {
    private static final int SEEDS = 20, STEPS = 40;

    private static final String SCRIPT = """
            const p = require(process.argv[1]);
            for (let seed = 1; seed <= %d; seed++) {
              const nodes = seed %% 2 ? 3 : 5;
              p.reset(seed, nodes);
              for (let i = 0; i < %d; i++) {
                const id = 1 + (seed + 3 * i) %% nodes;
                switch ((seed * 7 + i) %% 6) {
                  case 0: p.crash(id); break;
                  case 1: case 2: p.restart(id); break;
                  case 3: p.setCutOff(id, i %% 4 < 2); break;
                  case 4: p.get("k" + i %% 3); break;
                  default: p.put("k" + i %% 3, "é" + i);
                }
                p.advance(377);
                console.log(p.state());
              }
            }
            """.formatted(SEEDS, STEPS);

    @Test
    void theBrowserBuildMatchesTheJvm() throws Exception {
        assumeTrue(hasNode(), "Node.js is not installed");
        Path js = Path.of(System.getProperty("playground.js"));
        assertThat(js).exists();
        Path out = Files.createTempFile("playground", ".txt");
        try {
            Process p = new ProcessBuilder("node", "-e", SCRIPT, js.toString()).redirectErrorStream(true)
                    .redirectOutput(out.toFile()).start();
            assertThat(p.waitFor()).as(Files.readString(out)).isZero();
            assertThat(Files.readString(out, StandardCharsets.UTF_8)).isEqualTo(onTheJvm());
        } finally {
            Files.delete(out);
        }
    }

    private static String onTheJvm() {
        StringBuilder sb = new StringBuilder();
        for (int seed = 1; seed <= SEEDS; seed++) {
            int nodes = seed % 2 != 0 ? 3 : 5;
            LiveCluster c = new LiveCluster(seed, nodes);
            for (int i = 0; i < STEPS; i++) {
                int id = 1 + (seed + 3 * i) % nodes;
                switch ((seed * 7 + i) % 6) {
                    case 0 -> c.crash(id);
                    case 1, 2 -> c.restart(id);
                    case 3 -> c.setCutOff(id, i % 4 < 2);
                    case 4 -> c.get("k" + i % 3);
                    default -> c.put("k" + i % 3, "é" + i);
                }
                c.advance(377);
                sb.append(c.stateJson()).append('\n');
            }
        }
        return sb.toString();
    }

    private static boolean hasNode() throws InterruptedException {
        try {
            return new ProcessBuilder("node", "--version").start().waitFor() == 0;
        } catch (IOException e) {
            return false;
        }
    }
}
