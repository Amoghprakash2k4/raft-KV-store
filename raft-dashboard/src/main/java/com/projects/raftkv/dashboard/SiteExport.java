package com.projects.raftkv.dashboard;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.projects.raftkv.bench.ResultStore;
import com.projects.raftkv.bench.RunRecord;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Writes the online copy of the dashboard (DESIGN.md P2) for GitHub Pages: the same page, a backend that runs in
 * the browser instead of {@link DashboardServer}, and the committed benchmark runs as plain files.
 * Run by {@code ./gradlew :raft-playground:site}. Arguments: the results folder, the output folder.
 */
public final class SiteExport {
    private static final String APP = "<script src=\"app.js\"></script>";
    private static final ObjectMapper COMPACT = new ObjectMapper();

    private SiteExport() {}

    public static void main(String[] args) throws IOException {
        export(Path.of(args[0]), Path.of(args[1]));
    }

    static void export(Path results, Path out) throws IOException {
        Files.createDirectories(out.resolve("runs"));
        for (String f : List.of("app.js", "benchmarks.js", "style.css", "echarts.min.js")) copy("/web/" + f, out.resolve(f));
        for (String f : List.of("backend.js", "results.js", "worker.js")) copy("/web-static/" + f, out.resolve(f));

        String page = new String(read("/web/index.html"), java.nio.charset.StandardCharsets.UTF_8);
        if (!page.contains(APP)) throw new IllegalStateException("index.html no longer loads app.js as expected");
        Files.writeString(out.resolve("index.html"),
                page.replace(APP, "<script src=\"results.js\"></script>\n<script src=\"backend.js\"></script>\n" + APP));

        List<Map<String, Object>> index = new ArrayList<>();
        for (RunRecord r : new ResultStore(results).list()) {
            if (!r.kind().equals("load") && !r.kind().equals("failover")) continue;   // the others are not committed
            index.add(DashboardServer.summary(r));
            Files.writeString(out.resolve("runs").resolve(r.id() + ".json"), COMPACT.writeValueAsString(r));
        }
        Files.writeString(out.resolve("runs/index.json"), COMPACT.writeValueAsString(index));
    }

    private static void copy(String resource, Path to) throws IOException { Files.write(to, read(resource)); }

    private static byte[] read(String resource) throws IOException {
        try (InputStream in = SiteExport.class.getResourceAsStream(resource)) {
            if (in == null) throw new IllegalStateException("missing " + resource);
            return in.readAllBytes();
        }
    }
}
