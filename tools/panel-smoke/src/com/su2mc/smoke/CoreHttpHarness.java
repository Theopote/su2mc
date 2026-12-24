package com.su2mc.smoke;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Spawns a real out-of-process Core HTTP server for E27 GameTests.
 */
final class CoreHttpHarness implements AutoCloseable {
    private final Path dataDir;
    private final Path logFile;
    private final Path repoRoot;
    private Process process;
    private final int port;
    private final String token;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .build();

    private CoreHttpHarness(
            Path dataDir, Path logFile, Path repoRoot, Process process, int port, String token) {
        this.dataDir = dataDir;
        this.logFile = logFile;
        this.repoRoot = repoRoot;
        this.process = process;
        this.port = port;
        this.token = token;
    }

    static CoreHttpHarness start(Path repoRoot) throws Exception {
        Path dataDir = Files.createTempDirectory("su2mc-e27-core-");
        Path logFile = dataDir.resolve("core.log");
        int port = freePort();
        Path coreSrc = repoRoot.resolve("core-server").resolve("src");
        String python = resolvePython();
        ProcessBuilder pb = new ProcessBuilder(
                python, "-m", "su2mc_core.server",
                "--port", String.valueOf(port),
                "--data-dir", dataDir.toAbsolutePath().toString());
        pb.directory(repoRoot.resolve("core-server").toFile());
        Map<String, String> env = pb.environment();
        env.put("PYTHONPATH", coreSrc.toAbsolutePath().toString());
        pb.redirectErrorStream(true);
        pb.redirectOutput(logFile.toFile());
        Process process = pb.start();
        try {
            String token = waitForToken(dataDir, process, 20_000L);
            CoreHttpHarness harness = new CoreHttpHarness(
                    dataDir, logFile, repoRoot, process, port, token);
            harness.getJson("/v1/status");
            return harness;
        } catch (Exception e) {
            process.destroyForcibly();
            throw e;
        }
    }

    /** Kill Core and relaunch on the same port/dataDir/token (E27-09). */
    void restart() throws Exception {
        if (process != null && process.isAlive()) {
            process.destroy();
            if (!process.waitFor(5, TimeUnit.SECONDS))
                process.destroyForcibly();
            process.waitFor(2, TimeUnit.SECONDS);
        }
        waitPortFree(port, 10_000L);
        Path coreSrc = repoRoot.resolve("core-server").resolve("src");
        ProcessBuilder pb = new ProcessBuilder(
                resolvePython(), "-m", "su2mc_core.server",
                "--port", String.valueOf(port),
                "--data-dir", dataDir.toAbsolutePath().toString());
        pb.directory(repoRoot.resolve("core-server").toFile());
        pb.environment().put("PYTHONPATH", coreSrc.toAbsolutePath().toString());
        pb.redirectErrorStream(true);
        pb.redirectOutput(logFile.toFile());
        process = pb.start();
        waitForToken(dataDir, process, 20_000L);
        long deadline = System.currentTimeMillis() + 15_000L;
        Exception last = null;
        while (System.currentTimeMillis() < deadline) {
            try {
                getJson("/v1/status");
                return;
            } catch (Exception e) {
                last = e;
                if (!process.isAlive())
                    throw new IllegalStateException(
                            "Core died on restart; log=" + readTail(logFile), e);
                Thread.sleep(100L);
            }
        }
        throw new IllegalStateException("Core restart not ready", last);
    }

    private static void waitPortFree(int port, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            try (java.net.ServerSocket socket = new java.net.ServerSocket()) {
                socket.setReuseAddress(true);
                socket.bind(new java.net.InetSocketAddress("127.0.0.1", port));
                return;
            } catch (Exception ignored) {
                Thread.sleep(50L);
            }
        }
    }

    int port() { return port; }
    String token() { return token; }
    Path dataDir() { return dataDir; }

    JsonObject postJson(String path, JsonObject body) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(15))
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json")
                .header("X-SU2MC-Client", "e27-gametest")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() >= 400)
            throw new IllegalStateException(path + " HTTP " + resp.statusCode() + ": " + resp.body());
        if (resp.body() == null || resp.body().isBlank()) return new JsonObject();
        return JsonParser.parseString(resp.body()).getAsJsonObject();
    }

    JsonObject getJson(String path) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer " + token)
                .header("X-SU2MC-Client", "e27-gametest")
                .GET()
                .build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() >= 400)
            throw new IllegalStateException(path + " HTTP " + resp.statusCode() + ": " + resp.body());
        return JsonParser.parseString(resp.body()).getAsJsonObject();
    }

    void bind(String session, int ax, int ay, int az) throws Exception {
        bind(session, "e27-world", ax, ay, az);
    }

    void bind(String session, String worldId, int ax, int ay, int az) throws Exception {
        JsonObject body = new JsonObject();
        body.addProperty("session_id", session);
        body.addProperty("world_id", worldId == null || worldId.isBlank() ? "e27-world" : worldId);
        body.addProperty("dimension", "minecraft:overworld");
        JsonArray anchor = new JsonArray();
        anchor.add(ax); anchor.add(ay); anchor.add(az);
        body.add("anchor", anchor);
        postJson("/v1/bind", body);
    }

    void postScene(String session, String requestId, String block, int instanceX, int baseRevision, boolean replace)
            throws Exception {
        postScene(session, requestId, block, new int[]{instanceX}, baseRevision, replace);
    }

    void postScene(
            String session, String requestId, String block, int[] instanceXs, int baseRevision, boolean replace)
            throws Exception {
        JsonObject scene = cubeScene(session, requestId, block, instanceXs, baseRevision, replace);
        postJson("/v1/scene", scene);
        waitSceneIdle(10_000L);
    }

    void waitSceneIdle(long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            JsonObject status = getJson("/v1/status");
            if (!status.has("scene_job") || status.get("scene_job").isJsonNull()) return;
            JsonObject job = status.getAsJsonObject("scene_job");
            String state = job.has("state") ? job.get("state").getAsString() : "";
            if (!"computing".equals(state)) {
                if ("failed".equals(state))
                    throw new IllegalStateException("scene failed: " + job);
                return;
            }
            Thread.sleep(50L);
        }
        throw new IllegalStateException("scene still computing");
    }

    static JsonObject cubeScene(
            String session, String requestId, String block, int instanceX, int baseRevision, boolean replace) {
        return cubeScene(session, requestId, block, new int[]{instanceX}, baseRevision, replace);
    }

    static JsonObject cubeScene(
            String session, String requestId, String block, int[] instanceXs, int baseRevision, boolean replace) {
        JsonObject scene = new JsonObject();
        scene.addProperty("session_id", session);
        scene.addProperty("request_id", requestId);
        scene.addProperty("base_revision", baseRevision);
        scene.addProperty("replace", replace);
        scene.addProperty("scale", 1);
        JsonArray origin = new JsonArray();
        origin.add(0); origin.add(0); origin.add(0);
        scene.add("origin", origin);
        scene.addProperty("block", block);
        JsonObject mesh = new JsonObject();
        JsonArray verts = new JsonArray();
        for (int[] v : new int[][]{
                {0, 0, 0}, {1, 0, 0}, {1, 1, 0}, {0, 1, 0},
                {0, 0, 1}, {1, 0, 1}, {1, 1, 1}, {0, 1, 1}}) {
            JsonArray row = new JsonArray();
            row.add(v[0]); row.add(v[1]); row.add(v[2]);
            verts.add(row);
        }
        mesh.add("vertices", verts);
        JsonArray tris = new JsonArray();
        for (int[] t : new int[][]{
                {0, 2, 1}, {0, 3, 2}, {4, 5, 6}, {4, 6, 7}, {0, 1, 5}, {0, 5, 4},
                {1, 2, 6}, {1, 6, 5}, {2, 3, 7}, {2, 7, 6}, {3, 0, 4}, {3, 4, 7}}) {
            JsonArray row = new JsonArray();
            row.add(t[0]); row.add(t[1]); row.add(t[2]);
            tris.add(row);
        }
        mesh.add("triangles", tris);
        JsonObject meshes = new JsonObject();
        meshes.add("cube", mesh);
        scene.add("meshes", meshes);
        JsonObject instances = new JsonObject();
        for (int i = 0; i < instanceXs.length; i++) {
            double[] matrix = new double[]{
                    1, 0, 0, instanceXs[i],
                    0, 1, 0, 0,
                    0, 0, 1, 0,
                    0, 0, 0, 1
            };
            JsonArray transform = new JsonArray();
            for (double d : matrix) transform.add(d);
            JsonObject inst = new JsonObject();
            inst.addProperty("mesh_id", "cube");
            inst.add("transform", transform);
            instances.add(i == 0 ? "one" : "inst" + i, inst);
        }
        scene.add("instances", instances);
        scene.add("deleted", new JsonArray());
        return scene;
    }

    @Override
    public void close() {
        try {
            if (process != null && process.isAlive()) {
                process.destroy();
                if (!process.waitFor(3, TimeUnit.SECONDS))
                    process.destroyForcibly();
            }
        } catch (Exception ignored) {}
        try {
            if (Files.isDirectory(dataDir)) {
                try (var walk = Files.walk(dataDir)) {
                    List<Path> paths = new ArrayList<>();
                    walk.sorted(java.util.Comparator.reverseOrder()).forEach(paths::add);
                    for (Path p : paths) Files.deleteIfExists(p);
                }
            }
        } catch (Exception ignored) {}
    }

    private static String waitForToken(Path dataDir, Process process, long timeoutMs) throws Exception {
        Path pairing = dataDir.resolve("connection.json");
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (!process.isAlive())
                throw new IllegalStateException("Core exited early; see " + dataDir.resolve("core.log"));
            if (Files.isRegularFile(pairing)) {
                JsonObject json = JsonParser.parseString(Files.readString(pairing)).getAsJsonObject();
                if (json.has("token") && json.has("port"))
                    return json.get("token").getAsString();
            }
            Thread.sleep(50L);
        }
        throw new IllegalStateException("Core pairing not ready; log=" + readTail(dataDir.resolve("core.log")));
    }

    private static String readTail(Path log) {
        try {
            if (!Files.isRegularFile(log)) return "(no log)";
            List<String> lines = Files.readAllLines(log);
            int from = Math.max(0, lines.size() - 40);
            return String.join("\n", lines.subList(from, lines.size()));
        } catch (Exception e) {
            return "(log unreadable)";
        }
    }

    private static int freePort() throws Exception {
        try (java.net.ServerSocket socket = new java.net.ServerSocket(0)) {
            socket.setReuseAddress(true);
            return socket.getLocalPort();
        }
    }

    private static String resolvePython() {
        String override = System.getenv("SU2MC_PYTHON");
        if (override != null && !override.isBlank() && Files.isRegularFile(Path.of(override)))
            return override;
        Path win = Path.of("C:\\Program Files\\Python313\\python.exe");
        if (Files.isRegularFile(win)) return win.toString();
        String pathEnv = System.getenv("PATH");
        if (pathEnv != null && !pathEnv.isBlank()) {
            String[] dirs = pathEnv.split(java.util.regex.Pattern.quote(java.io.File.pathSeparator));
            for (String candidate : new String[] { "python3", "python" }) {
                for (String dir : dirs) {
                    if (dir == null || dir.isBlank()) continue;
                    Path p = Path.of(dir, candidate);
                    if (Files.isRegularFile(p) && Files.isExecutable(p)) return p.toString();
                }
            }
        }
        return "python";
    }

    static Path findRepoRoot() {
        Path cwd = Path.of("").toAbsolutePath();
        for (Path p = cwd; p != null; p = p.getParent()) {
            if (Files.isDirectory(p.resolve("core-server"))
                    && Files.isDirectory(p.resolve("mc-mod")))
                return p;
        }
        // Gradle run working dir is often mc-mod/
        Path parent = cwd.getParent();
        if (parent != null && Files.isDirectory(parent.resolve("core-server")))
            return parent;
        throw new IllegalStateException("Cannot locate repo root from " + cwd);
    }
}
