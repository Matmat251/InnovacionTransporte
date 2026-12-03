package pe.edu.utp.innovaciontransporte;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class LiveRiskServiceEndToEndTest {

    private static final DateTimeFormatter OPEN_METEO_HOUR_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm").withZone(ZoneOffset.UTC);

    private static final Object LIFECYCLE_LOCK = new Object();
    private static final AtomicReference<String> LAST_METEO_QUERY = new AtomicReference<>("");
    private static Process riskProcess;
    private static HttpServer meteoServer;
    private static int riskPort;
    private static int meteoPort;
    private static boolean shutdownHookRegistered = false;

    @LocalServerPort
    private int port;

    @Autowired
    private ObjectMapper objectMapper;

    @DynamicPropertySource
    static void registerLiveProperties(DynamicPropertyRegistry registry) throws Exception {
        ensureLiveDependenciesStarted();
        registry.add("app.risk-service-url", () -> "http://127.0.0.1:" + riskPort);
        registry.add("app.open-meteo-base-url", () -> "http://127.0.0.1:" + meteoPort + "/v1/forecast");
        registry.add("app.senamhi-wfs-url", () -> "http://127.0.0.1:19997");
        registry.add("app.mtc-concessions-geojson-url", () -> "http://127.0.0.1:19997");
        registry.add("app.mtc-alt-routes-geojson-url", () -> "http://127.0.0.1:19997");
        registry.add("app.sutran-alerts-url", () -> "http://127.0.0.1:19997");
        registry.add("app.groq-api-key", () -> "");
    }

    private static void ensureLiveDependenciesStarted() throws Exception {
        synchronized (LIFECYCLE_LOCK) {
            if (meteoServer == null) {
                meteoServer = startEmbeddedOpenMeteoServer();
                meteoPort = meteoServer.getAddress().getPort();
            }
            if (riskProcess == null || !riskProcess.isAlive()) {
                startLiveRiskProcess();
            }
            if (!shutdownHookRegistered) {
                Runtime.getRuntime().addShutdownHook(new Thread(LiveRiskServiceEndToEndTest::stopLiveDependencies));
                shutdownHookRegistered = true;
            }
        }
    }

    @AfterAll
    static void stopLiveDependencies() {
        synchronized (LIFECYCLE_LOCK) {
            if (riskProcess != null && riskProcess.isAlive()) {
                riskProcess.destroy();
                try {
                    if (!riskProcess.waitFor(3, TimeUnit.SECONDS)) {
                        riskProcess.destroyForcibly();
                    }
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    riskProcess.destroyForcibly();
                }
            }
            riskProcess = null;
            if (meteoServer != null) {
                meteoServer.stop(0);
                meteoServer = null;
            }
        }
    }

    private static HttpServer startEmbeddedOpenMeteoServer() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ObjectMapper jsonMapper = new ObjectMapper();
        server.createContext("/v1/forecast", exchange -> {
            LAST_METEO_QUERY.set(exchange.getRequestURI().getRawQuery());
            Instant start = Instant.now().truncatedTo(ChronoUnit.HOURS).minus(2, ChronoUnit.HOURS);
            int totalHours = 16 * 24 + 3;
            List<String> times = new ArrayList<>(totalHours);
            List<Double> precip = new ArrayList<>(totalHours);
            List<Integer> prob = new ArrayList<>(totalHours);
            List<Double> temp = new ArrayList<>(totalHours);
            List<Double> wind = new ArrayList<>(totalHours);
            List<Integer> vis = new ArrayList<>(totalHours);
            List<Integer> code = new ArrayList<>(totalHours);
            for (int h = 0; h < totalHours; h++) {
                times.add(OPEN_METEO_HOUR_FMT.format(start.plus(h, ChronoUnit.HOURS)));
                precip.add(4.8);
                prob.add(88);
                temp.add(1.1);
                wind.add(32.0);
                vis.add(1800);
                code.add(75);
            }
            Map<String, Object> hourly = new LinkedHashMap<>();
            hourly.put("time", times);
            hourly.put("precipitation", precip);
            hourly.put("precipitation_probability", prob);
            hourly.put("temperature_2m", temp);
            hourly.put("wind_speed_10m", wind);
            hourly.put("visibility", vis);
            hourly.put("weather_code", code);

            byte[] payload = jsonMapper.writeValueAsBytes(Map.of("hourly", hourly));
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, payload.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(payload);
            }
        });
        server.start();
        return server;
    }

    private static void startLiveRiskProcess() throws Exception {
        Path riskDir = resolveRiskDirectory();
        String pythonExe = resolvePythonWithDependencies(riskDir);

        Path metadataPath = riskDir.resolve("artifacts").resolve("model_metadata.json");
        if (!Files.exists(metadataPath)) {
            Process trainProc = new ProcessBuilder(pythonExe, "-m", "app.train_demo")
                    .directory(riskDir.toFile())
                    .redirectErrorStream(true)
                    .start();
            String trainOut = new String(trainProc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (!trainProc.waitFor(60, TimeUnit.SECONDS) || trainProc.exitValue() != 0) {
                throw new IllegalStateException("No se pudo entrenar artefacto demo para FastAPI risk: " + trainOut);
            }
        }

        try (ServerSocket ss = new ServerSocket(0)) {
            riskPort = ss.getLocalPort();
        }

        ProcessBuilder pb = new ProcessBuilder(
                pythonExe, "-m", "uvicorn", "app.main:app", "--host", "127.0.0.1", "--port", String.valueOf(riskPort)
        );
        pb.directory(riskDir.toFile());
        pb.redirectErrorStream(true);
        pb.environment().put("RISK_MODEL_MODE", "REAL");
        riskProcess = pb.start();

        List<String> tailLogs = Collections.synchronizedList(new ArrayList<>());
        Thread logDrainer = new Thread(() -> {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(riskProcess.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (tailLogs.size() > 60) {
                        tailLogs.remove(0);
                    }
                    tailLogs.add(line);
                }
            } catch (IOException ignored) {
            }
        }, "risk-uvicorn-log-drainer");
        logDrainer.setDaemon(true);
        logDrainer.start();

        HttpClient client = HttpClient.newHttpClient();
        URI healthUri = URI.create("http://127.0.0.1:" + riskPort + "/health");
        long deadline = System.currentTimeMillis() + 25_000L;
        while (System.currentTimeMillis() < deadline) {
            if (!riskProcess.isAlive()) {
                throw new IllegalStateException("FastAPI risk terminó prematuramente. Logs: " + String.join("\n", tailLogs));
            }
            try {
                HttpResponse<String> healthRes = client.send(
                        HttpRequest.newBuilder(healthUri).GET().build(),
                        HttpResponse.BodyHandlers.ofString()
                );
                if (healthRes.statusCode() == 200) {
                    return;
                }
            } catch (Exception ignored) {
            }
            Thread.sleep(250);
        }
        throw new IllegalStateException("Timeout esperando /health de FastAPI risk en puerto " + riskPort
                + ". Logs:\n" + String.join("\n", tailLogs));
    }

    private static Path resolveRiskDirectory() {
        List<Path> candidates = List.of(
                Path.of("..", "..", "services", "risk").toAbsolutePath().normalize(),
                Path.of("services", "risk").toAbsolutePath().normalize()
        );
        for (Path dir : candidates) {
            if (Files.isDirectory(dir) && Files.exists(dir.resolve("app").resolve("main.py"))) {
                return dir;
            }
        }
        throw new IllegalStateException("No se encontró el directorio services/risk desde " + Path.of("").toAbsolutePath());
    }

    private static String resolvePythonWithDependencies(Path riskDir) {
        List<String> candidates = List.of(
                riskDir.resolve(".venv").resolve("Scripts").resolve("python.exe").toString(),
                riskDir.resolve(".venv").resolve("bin").resolve("python").toString(),
                "python3",
                "python"
        );
        for (String exe : candidates) {
            if ((exe.contains("\\") || exe.contains("/")) && !Files.isExecutable(Path.of(exe))) {
                continue;
            }
            try {
                Process p = new ProcessBuilder(exe, "-c", "import fastapi, uvicorn, sklearn")
                        .redirectErrorStream(true)
                        .start();
                if (p.waitFor(10, TimeUnit.SECONDS) && p.exitValue() == 0) {
                    return exe;
                }
            } catch (Exception ignored) {
            }
        }
        throw new IllegalStateException("No se encontró intérprete Python con fastapi, uvicorn y sklearn para E2E en vivo.");
    }

    @Test
    void liveFastApiScoresFutureTripBeyond72HoursAndExecutesBatchWhatIf() throws Exception {
        SessionClient admin = login("admin", "Demo2026!");

        HttpResponse<String> metaRes = admin.get("/api/v1/risk-model/metadata");
        assertThat(metaRes.statusCode()).isEqualTo(200);
        JsonNode metaJson = objectMapper.readTree(metaRes.body());
        assertThat(metaJson.path("mode").asText()).isEqualTo("REAL");
        List<String> routeScope = new ArrayList<>();
        metaJson.path("routeScope").forEach(n -> routeScope.add(n.asText()));
        assertThat(routeScope).contains("LIM-HYO-01");

        String busId = createBus(admin, "E2E-701");
        Instant dep = Instant.now().plus(5, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MINUTES);
        Instant arr = dep.plus(8, ChronoUnit.HOURS);
        String tripId = createTrip(admin, busId, dep, arr);

        HttpResponse<String> weatherRes = admin.post("/api/v1/trips/" + tripId + "/weather-refreshes?force=true", Map.of());
        assertThat(weatherRes.statusCode()).isEqualTo(200);
        JsonNode weatherJson = objectMapper.readTree(weatherRes.body());
        assertThat(weatherJson.path("overallStatus").asText()).isEqualTo("VIGENTE");
        assertThat(LAST_METEO_QUERY.get()).contains("forecast_days=16");

        HttpResponse<String> riskRes = admin.post("/api/v1/trips/" + tripId + "/risk-assessments", Map.of());
        assertThat(riskRes.statusCode()).isEqualTo(200);
        JsonNode riskJson = objectMapper.readTree(riskRes.body());
        assertThat(riskJson.path("status").asText()).isEqualTo("OK");
        assertThat(riskJson.path("mode").asText()).isEqualTo("REAL");
        assertThat(riskJson.path("calibrated").asBoolean()).isTrue();
        assertThat(riskJson.path("delayProbability").asDouble()).isGreaterThan(0.0);
        assertThat(Set.of("BAJO", "MEDIO", "ALTO")).contains(riskJson.path("riskLevel").asText());
        assertThat(riskJson.path("topFactors").size()).isEqualTo(3);

        HttpResponse<String> whatIfRes = admin.post("/api/v1/trips/" + tripId + "/what-if-dispatch", Map.of());
        assertThat(whatIfRes.statusCode()).isEqualTo(200);
        JsonNode whatIfJson = objectMapper.readTree(whatIfRes.body());
        assertThat(whatIfJson.path("scenarios").size()).isGreaterThanOrEqualTo(6);
        assertThat(whatIfJson.path("scenarios").get(0).path("delayProbability").isNumber()).isTrue();
    }

    @Test
    void futureTripBeyond16DaysReturnsInsufficientWeatherWithout409OrSnapping() throws Exception {
        SessionClient admin = login("admin", "Demo2026!");
        String busId = createBus(admin, "E2E-702");
        Instant dep = Instant.now().plus(25, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MINUTES);
        Instant arr = dep.plus(8, ChronoUnit.HOURS);
        String tripId = createTrip(admin, busId, dep, arr);

        HttpResponse<String> weatherRes = admin.post("/api/v1/trips/" + tripId + "/weather-refreshes?force=true", Map.of());
        assertThat(weatherRes.statusCode()).isEqualTo(200);
        JsonNode weatherJson = objectMapper.readTree(weatherRes.body());
        assertThat(weatherJson.path("overallStatus").asText()).isEqualTo("INFORMACION_INSUFICIENTE");

        HttpResponse<String> riskRes = admin.post("/api/v1/trips/" + tripId + "/risk-assessments", Map.of());
        assertThat(riskRes.statusCode()).isEqualTo(200);
        JsonNode riskJson = objectMapper.readTree(riskRes.body());
        assertThat(riskJson.path("status").asText()).isEqualTo("INFORMACION_INSUFICIENTE");
        assertThat(riskJson.path("riskLevel").asText()).isEqualTo("INFORMACION_INSUFICIENTE");
    }

    private String createBus(SessionClient admin, String plate) throws Exception {
        HttpResponse<String> busRes = admin.post("/api/v1/buses", Map.of(
                "plate", plate,
                "model", "Volvo B430R E2E",
                "seatCapacity", 40,
                "enabledSeats", 40,
                "cargoCapacityKg", 1400.0,
                "homeTerminalCode", "LIM-YERB",
                "turnaroundMinutes", 20
        ));
        assertThat(busRes.statusCode()).isEqualTo(201);
        return objectMapper.readTree(busRes.body()).path("id").asText();
    }

    private String createTrip(SessionClient admin, String busId, Instant dep, Instant arr) throws Exception {
        HttpResponse<String> tripRes = admin.post("/api/v1/trips", Map.of(
                "routeCode", "LIM-HYO-01",
                "busId", busId,
                "scheduledDepartureUtc", dep.toString(),
                "scheduledArrivalUtc", arr.toString(),
                "turnaroundMinutes", 20,
                "baseFarePen", 65.00
        ));
        assertThat(tripRes.statusCode()).isEqualTo(201);
        return objectMapper.readTree(tripRes.body()).path("id").asText();
    }

    private SessionClient login(String username, String password) throws Exception {
        CookieManager cm = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        HttpClient http = HttpClient.newBuilder().cookieHandler(cm).build();
        SessionClient client = new SessionClient("http://127.0.0.1:" + port, http, cm, objectMapper);
        HttpResponse<String> loginRes = client.post("/api/v1/auth/login",
                Map.of("username", username, "password", password));
        assertThat(loginRes.statusCode()).isEqualTo(200);
        client.refreshCsrf();
        return client;
    }

    private static final class SessionClient {
        private final String baseUrl;
        private final HttpClient http;
        private final CookieManager cm;
        private final ObjectMapper mapper;
        private String csrfToken = "";

        SessionClient(String baseUrl, HttpClient http, CookieManager cm, ObjectMapper mapper) {
            this.baseUrl = baseUrl;
            this.http = http;
            this.cm = cm;
            this.mapper = mapper;
        }

        void refreshCsrf() throws Exception {
            HttpResponse<String> r = get("/api/v1/auth/csrf");
            if (r.statusCode() == 200) {
                csrfToken = mapper.readTree(r.body()).path("token").asText();
            }
            cm.getCookieStore().getCookies().stream()
                    .filter(c -> "XSRF-TOKEN".equals(c.getName()))
                    .findFirst()
                    .ifPresent(c -> csrfToken = c.getValue());
        }

        HttpResponse<String> get(String path) throws Exception {
            HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + path)).GET().build();
            return http.send(req, HttpResponse.BodyHandlers.ofString());
        }

        HttpResponse<String> post(String path, Object body) throws Exception {
            String json = mapper.writeValueAsString(body);
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(baseUrl + path))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json));
            if (csrfToken != null && !csrfToken.isBlank()) {
                b.header("X-XSRF-TOKEN", csrfToken);
            }
            return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
        }
    }
}
