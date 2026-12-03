package pe.edu.utp.innovaciontransporte;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "app.risk-service-url=http://127.0.0.1:19999",
                "app.open-meteo-base-url=http://127.0.0.1:19998",
                "app.senamhi-wfs-url=http://127.0.0.1:19997",
                "app.mtc-concessions-geojson-url=http://127.0.0.1:19997",
                "app.mtc-alt-routes-geojson-url=http://127.0.0.1:19997",
                "app.sutran-alerts-url=http://127.0.0.1:19997",
                "app.groq-api-key="
        }
)
@ActiveProfiles("test")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class OperationalFlowsIntegrationTest {

    private static final String TRIP_1_ID = "55555555-5555-5555-5555-555555555501";
    private static final String TRIP_2_ID = "55555555-5555-5555-5555-555555555502";
    private static final String BUS_VIABLE_ID = "66666666-6666-6666-6666-666666666602";
    private static final String PASSENGER_1_ID = "70000000-0000-0000-0000-000000000001";
    private static final String HYO_TICLIO_SEGMENT_ID = "44444444-4444-4444-4444-444444444503";

    @LocalServerPort
    private int port;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    @Order(1)
    void rbacAndCsrfProtectionWorkAcrossRoles() throws Exception {
        SessionClient operador = login("operador.hyo", "Demo2026!");
        HttpResponse<String> meOp = operador.get("/api/v1/auth/me");
        assertThat(meOp.statusCode()).isEqualTo(200);
        assertThat(objectMapper.readTree(meOp.body()).path("role").asText()).isEqualTo("OPERADOR");

        HttpResponse<String> forbiddenUsers = operador.get("/api/v1/users");
        assertThat(forbiddenUsers.statusCode()).isEqualTo(403);

        HttpResponse<String> forbiddenBus = operador.post("/api/v1/buses",
                Map.of("plate", "OPR-001", "model", "Test", "seatCapacity", 30, "cargoCapacityKg", 800,
                        "homeTerminalCode", "LIM-YERB", "turnaroundMinutes", 20), null);
        assertThat(forbiddenBus.statusCode()).isEqualTo(403);

        HttpResponse<String> forbiddenTrip = operador.post("/api/v1/trips",
                Map.of("routeCode", "LIM-HYO-01", "busId", BUS_VIABLE_ID,
                        "scheduledDepartureUtc", "2026-11-25T12:00:00Z", "scheduledArrivalUtc", "2026-11-25T20:00:00Z",
                        "turnaroundMinutes", 20, "baseFarePen", "65.00"), null);
        assertThat(forbiddenTrip.statusCode()).isEqualTo(403);

        // Mutación sin cabecera CSRF debe rechazarse con 403
        HttpResponse<String> missingCsrf = operador.postRawWithoutCsrf("/api/v1/passengers",
                Map.of("documentType", "DNI", "documentNumber", "79999999", "fullName", "Sin CSRF"));
        assertThat(missingCsrf.statusCode()).isEqualTo(403);

        SessionClient admin = login("admin", "Demo2026!");
        HttpResponse<String> okUsers = admin.get("/api/v1/users");
        assertThat(okUsers.statusCode()).isEqualTo(200);
        assertThat(objectMapper.readTree(okUsers.body()).path("items").size()).isGreaterThanOrEqualTo(2);

        HttpResponse<String> okBus = admin.post("/api/v1/buses",
                Map.of("plate", "ADM-777", "model", "Scania K410", "seatCapacity", 28, "cargoCapacityKg", 900,
                        "homeTerminalCode", "LIM-YERB", "turnaroundMinutes", 20), null);
        assertThat(okBus.statusCode()).isEqualTo(201);
        String newBusId = objectMapper.readTree(okBus.body()).path("id").asText();

        HttpResponse<String> okTrip = admin.post("/api/v1/trips",
                Map.of("routeCode", "LIM-HYO-01", "busId", newBusId,
                        "scheduledDepartureUtc", "2026-11-25T12:00:00Z", "scheduledArrivalUtc", "2026-11-25T20:00:00Z",
                        "turnaroundMinutes", 20, "baseFarePen", "70.00"), null);
        assertThat(okTrip.statusCode()).isEqualTo(201);
        String newTripId = objectMapper.readTree(okTrip.body()).path("id").asText();

        HttpResponse<String> seatsRes = admin.get("/api/v1/trips/" + newTripId + "/seats");
        assertThat(seatsRes.statusCode()).isEqualTo(200);
        assertThat(objectMapper.readTree(seatsRes.body()).path("seats").size()).isEqualTo(28);

        // Contraseña menor a 8 caracteres debe rechazarse con 400 Bad Request
        HttpResponse<String> weakPwd = admin.post("/api/v1/users",
                Map.of("username", "short.pwd", "fullName", "Short Pwd", "role", "OPERADOR", "password", "1234"), null);
        assertThat(weakPwd.statusCode()).isEqualTo(400);

        // Bloqueo temporal (429) tras 5 intentos fallidos consecutivos de login
        CookieManager lockCm = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        SessionClient brute = new SessionClient("http://127.0.0.1:" + port, HttpClient.newBuilder().cookieHandler(lockCm).build(), lockCm, objectMapper);
        brute.refreshCsrf();
        for (int attempt = 0; attempt < 5; attempt++) {
            HttpResponse<String> bad = brute.post("/api/v1/auth/login", Map.of("username", "locked.user.test", "password", "Wrong!"), null);
            assertThat(bad.statusCode()).isEqualTo(401);
        }
        HttpResponse<String> locked = brute.post("/api/v1/auth/login", Map.of("username", "locked.user.test", "password", "Wrong!"), null);
        assertThat(locked.statusCode()).isEqualTo(429);
    }

    @Test
    @Order(2)
    void concurrentSalesEnforceSingleSeatLockIdempotencyAndCancellation() throws Exception {
        SessionClient clientA = login("operador.hyo", "Demo2026!");
        SessionClient clientB = login("admin", "Demo2026!");

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);

        Callable<HttpResponse<String>> buySeat25A = () -> {
            ready.countDown();
            start.await();
            return clientA.post("/api/v1/sales",
                    Map.of("tripId", TRIP_2_ID, "seatNumber", 25, "passengerId", PASSENGER_1_ID, "amountPen", "65.00"),
                    "idem-seat-25-a");
        };
        Callable<HttpResponse<String>> buySeat25B = () -> {
            ready.countDown();
            start.await();
            return clientB.post("/api/v1/sales",
                    Map.of("tripId", TRIP_2_ID, "seatNumber", 25, "passengerId", PASSENGER_1_ID, "amountPen", "65.00"),
                    "idem-seat-25-b");
        };

        Future<HttpResponse<String>> fA = pool.submit(buySeat25A);
        Future<HttpResponse<String>> fB = pool.submit(buySeat25B);
        ready.await();
        start.countDown();

        HttpResponse<String> rA = fA.get();
        HttpResponse<String> rB = fB.get();
        pool.shutdown();

        List<Integer> statuses = List.of(rA.statusCode(), rB.statusCode());
        assertThat(statuses).containsExactlyInAnyOrder(201, 409);

        HttpResponse<String> winner = rA.statusCode() == 201 ? rA : rB;
        SessionClient winnerClient = rA.statusCode() == 201 ? clientA : clientB;
        String winnerKey = rA.statusCode() == 201 ? "idem-seat-25-a" : "idem-seat-25-b";

        JsonNode winnerJson = objectMapper.readTree(winner.body());
        String saleId = winnerJson.path("saleId").asText();
        String ticketId = winnerJson.path("ticketId").asText();

        // Reintento con igual clave de idempotencia y contenido recupera la misma respuesta
        HttpResponse<String> replay = winnerClient.post("/api/v1/sales",
                Map.of("tripId", TRIP_2_ID, "seatNumber", 25, "passengerId", PASSENGER_1_ID, "amountPen", "65.00"),
                winnerKey);
        assertThat(replay.statusCode()).isEqualTo(201);
        JsonNode replayJson = objectMapper.readTree(replay.body());
        assertThat(replayJson.path("saleId").asText()).isEqualTo(saleId);
        assertThat(replayJson.path("ticketId").asText()).isEqualTo(ticketId);
        assertThat(replayJson.path("idempotentReplay").asBoolean()).isTrue();

        // Misma clave con contenido diferente devuelve 409 Conflict
        HttpResponse<String> mismatch = winnerClient.post("/api/v1/sales",
                Map.of("tripId", TRIP_2_ID, "seatNumber", 26, "passengerId", PASSENGER_1_ID, "amountPen", "65.00"),
                winnerKey);
        assertThat(mismatch.statusCode()).isEqualTo(409);

        // Anulación libera asiento y permite consultar boleto anulado
        HttpResponse<String> cancel = winnerClient.post("/api/v1/sales/" + saleId + "/cancel",
                Map.of("reason", "Cambio solicitado por pasajero"), null);
        assertThat(cancel.statusCode()).isEqualTo(200);

        HttpResponse<String> ticketRes = winnerClient.get("/api/v1/tickets/" + ticketId);
        assertThat(ticketRes.statusCode()).isEqualTo(200);
        assertThat(objectMapper.readTree(ticketRes.body()).path("status").asText()).isEqualTo("ANULADO");
    }

    @Test
    @Order(3)
    void parcelsEnforceStateTransitionsAndReportsSeparateRevenues() throws Exception {
        SessionClient op = login("operador.hyo", "Demo2026!");

        HttpResponse<String> created = op.post("/api/v1/parcels",
                Map.of("tripId", TRIP_1_ID, "senderName", "Remitente Test", "recipientName", "Destinatario Test",
                        "weightKg", 12.5, "amountPen", "30.00"),
                null);
        assertThat(created.statusCode()).isEqualTo(201);
        String parcelId = objectMapper.readTree(created.body()).path("id").asText();

        // Transición inválida RECIBIDA -> ENTREGADA devuelve 409
        HttpResponse<String> invalid = op.post("/api/v1/parcels/" + parcelId + "/status-transitions",
                Map.of("targetStatus", "ENTREGADA", "notes", "Salto inválido"), null);
        assertThat(invalid.statusCode()).isEqualTo(409);

        // Transición válida RECIBIDA -> EN_TRANSPORTE -> ENTREGADA
        HttpResponse<String> step1 = op.post("/api/v1/parcels/" + parcelId + "/status-transitions",
                Map.of("targetStatus", "EN_TRANSPORTE", "notes", "Despachada en ruta"), null);
        assertThat(step1.statusCode()).isEqualTo(200);

        HttpResponse<String> step2 = op.post("/api/v1/parcels/" + parcelId + "/status-transitions",
                Map.of("targetStatus", "ENTREGADA", "notes", "Entregada en terminal"), null);
        assertThat(step2.statusCode()).isEqualTo(200);

        HttpResponse<String> report = op.get("/api/v1/reports/operations?fromUtc=2026-01-01T00:00:00Z&toUtc=2027-12-31T23:59:59Z");
        assertThat(report.statusCode()).isEqualTo(200);
        JsonNode reportJson = objectMapper.readTree(report.body());
        assertThat(reportJson.path("currency").asText()).isEqualTo("PEN");
        assertThat(reportJson.path("fromUtc").asText()).isEqualTo("2026-01-01T00:00:00Z");
        assertThat(reportJson.path("validTicketRevenuePen").asDouble()).isGreaterThanOrEqualTo(1560.0);
        assertThat(reportJson.path("parcelRevenuePen").asDouble()).isGreaterThanOrEqualTo(230.0);
        assertThat(reportJson.path("occupancyPct").asDouble()).isGreaterThan(0.0);

        HttpResponse<String> badReportRange = op.get("/api/v1/reports/operations?fromUtc=2027-01-01T00:00:00Z&toUtc=2026-01-01T00:00:00Z");
        assertThat(badReportRange.statusCode()).isEqualTo(400);

        HttpResponse<String> obs = op.get("/api/v1/reports/observability");
        assertThat(obs.statusCode()).isEqualTo(200);
        JsonNode obsJson = objectMapper.readTree(obs.body());
        assertThat(obsJson.has("providers")).isTrue();
        assertThat(obsJson.has("copilotSummary")).isTrue();
        assertThat(obsJson.has("riskSummary")).isTrue();

        HttpResponse<String> auditLogs = op.get("/api/v1/reports/audit-logs?limit=10");
        assertThat(auditLogs.statusCode()).isEqualTo(200);
        assertThat(objectMapper.readTree(auditLogs.body()).path("items").size()).isGreaterThan(0);

        HttpResponse<String> modelMeta = op.get("/api/v1/risk-model/metadata");
        assertThat(modelMeta.statusCode()).isEqualTo(200);
    }

    @Test
    @Order(4)
    void contingencyAcceptanceDemoHandlesReserveBusStaleVersionClosureAndRiskFallback() throws Exception {
        SessionClient op = login("operador.hyo", "Demo2026!");

        // Degradación controlada cuando fuentes oficiales/externas no responden
        HttpResponse<String> syncDown = op.post("/api/v1/trips/" + TRIP_1_ID + "/official-sources-sync", Map.of(), null);
        assertThat(syncDown.statusCode()).isEqualTo(200);
        assertThat(objectMapper.readTree(syncDown.body()).path("senamhiStatus").asText()).isEqualTo("NO_DISPONIBLE");
        assertThat(objectMapper.readTree(syncDown.body()).path("sutranApiStatus").asText()).isEqualTo("NO_DISPONIBLE");

        // Copiloto IA con respaldo local determinista cuando no hay GROQ_API_KEY
        HttpResponse<String> copilotRes = op.post("/api/v1/trips/" + TRIP_1_ID + "/copilot-advisories", Map.of(), null);
        assertThat(copilotRes.statusCode()).isEqualTo(200);
        JsonNode copilotJson = objectMapper.readTree(copilotRes.body());
        assertThat(copilotJson.path("dictamenEjecutivo").asText()).isNotBlank();
        assertThat(copilotJson.path("justificacionAuditoria").asText()).isNotBlank();

        // Degradación controlada cuando FastAPI y Open-Meteo están caídos
        HttpResponse<String> riskDown = op.post("/api/v1/trips/" + TRIP_1_ID + "/risk-assessments", Map.of(), null);
        assertThat(riskDown.statusCode()).isEqualTo(200);
        JsonNode riskDownJson = objectMapper.readTree(riskDown.body());
        assertThat(riskDownJson.path("status").asText()).isEqualTo("INFORMACION_INSUFICIENTE");
        assertThat(riskDownJson.path("evaluatedAtUtc").asText()).isNotBlank();

        // Simulación sobre viaje 15:40 -> 16:15 (24 pasajes y 8 encomiendas)
        HttpResponse<String> simRes = op.post("/api/v1/trips/" + TRIP_1_ID + "/contingency-simulations",
                Map.of("delayScenariosMinutes", List.of(30, 60)), null);
        assertThat(simRes.statusCode()).isEqualTo(200);
        JsonNode sim = objectMapper.readTree(simRes.body());
        assertThat(sim.path("marginMinutes").asInt()).isEqualTo(15);
        assertThat(sim.path("delay30LostMinutes").asInt()).isEqualTo(15);
        assertThat(sim.path("delay60LostMinutes").asInt()).isEqualTo(45);
        assertThat(sim.path("soldTicketsCount").asInt()).isGreaterThanOrEqualTo(24);
        assertThat(sim.path("parcelCount").asInt()).isEqualTo(8);

        boolean c4r902Viable = false;
        boolean c4r903Rejected = false;
        boolean altPending = false;
        for (JsonNode opt : sim.path("options")) {
            String code = opt.path("optionCode").asText();
            if ("BUS_C4R-902".equals(code)) {
                c4r902Viable = opt.path("viable").asBoolean() && opt.path("confirmable").asBoolean();
            } else if ("BUS_C4R-903".equals(code)) {
                c4r903Rejected = !opt.path("viable").asBoolean()
                        && opt.path("reason").asText().contains("Asientos habilitados insuficientes");
            } else if ("ALT_HYO-LIM-ALT-01".equals(code)) {
                altPending = !opt.path("confirmable").asBoolean()
                        && "Por verificar".equals(opt.path("statusLabel").asText());
            }
        }
        assertThat(c4r902Viable).isTrue();
        assertThat(c4r903Rejected).isTrue();
        assertThat(altPending).isTrue();

        // Confirmar cambio al bus de reserva viable C4R-902
        String simulationId = sim.path("simulationId").asText();
        int tripVersion = sim.path("affectedTripVersion").asInt();

        HttpResponse<String> decisionRes = op.post("/api/v1/trips/" + TRIP_1_ID + "/contingency-decisions",
                Map.of(
                        "simulationId", simulationId,
                        "expectedTripVersion", tripVersion,
                        "actionType", "ASIGNAR_BUS_RESERVA",
                        "reserveBusId", BUS_VIABLE_ID,
                        "rationale", "Mitigar demora de 15 min usando bus de reserva en HYO-TERM"
                ),
                null);
        assertThat(decisionRes.statusCode()).isEqualTo(200);
        JsonNode decisionJson = objectMapper.readTree(decisionRes.body());
        assertThat(decisionJson.path("assignedBusId").asText()).isEqualTo(BUS_VIABLE_ID);
        assertThat(decisionJson.path("reassignedParcels").asInt()).isEqualTo(8);
        assertThat(decisionJson.path("newTripVersion").asInt()).isEqualTo(tripVersion + 1);

        // El bus C4R-902 tiene 36 asientos habilitados: los asientos > 36 quedan bloqueados
        HttpResponse<String> seatsAfterReassign = op.get("/api/v1/trips/" + TRIP_2_ID + "/seats");
        assertThat(seatsAfterReassign.statusCode()).isEqualTo(200);
        JsonNode seat37 = objectMapper.readTree(seatsAfterReassign.body()).path("seats").get(36);
        assertThat(seat37.path("seatNumber").asInt()).isEqualTo(37);
        assertThat(seat37.path("enabled").asBoolean()).isFalse();
        assertThat(seat37.path("status").asText()).isEqualTo("BLOQUEADO");

        // Reintento con versión desactualizada debe devolver 409 Conflict
        HttpResponse<String> stale = op.post("/api/v1/trips/" + TRIP_1_ID + "/contingency-decisions",
                Map.of(
                        "simulationId", simulationId,
                        "expectedTripVersion", tripVersion,
                        "actionType", "MANTENER_PLAN",
                        "rationale", "Intento desactualizado"
                ),
                null);
        assertThat(stale.statusCode()).isEqualTo(409);

        // Registrar cierre vial vigente en Ticlio -> excluye el itinerario y bloquea confirmar MANTENER_PLAN
        HttpResponse<String> alertRes = op.post("/api/v1/road-alerts",
                Map.of(
                        "segmentId", HYO_TICLIO_SEGMENT_ID,
                        "sourceName", "SUTRAN",
                        "referenceUrl", "https://alertasviales.dev.sutran.gob.pe/",
                        "status", "CERRADO",
                        "originType", "OFICIAL_MANUAL",
                        "description", "Cierre temporal por deslizamiento en Ticlio",
                        "validUntilUtc", Instant.now().plus(6, ChronoUnit.HOURS).toString()
                ),
                null);
        assertThat(alertRes.statusCode()).isEqualTo(201);

        HttpResponse<String> simClosedRes = op.post("/api/v1/trips/" + TRIP_1_ID + "/contingency-simulations",
                Map.of("delayScenariosMinutes", List.of(30, 60)), null);
        assertThat(simClosedRes.statusCode()).isEqualTo(200);
        JsonNode simClosed = objectMapper.readTree(simClosedRes.body());
        assertThat(simClosed.path("hasActiveRoadClosure").asBoolean()).isTrue();
        assertThat(simClosed.path("options").get(0).path("confirmable").asBoolean()).isFalse();

        HttpResponse<String> blockedConfirm = op.post("/api/v1/trips/" + TRIP_1_ID + "/contingency-decisions",
                Map.of(
                        "simulationId", simClosed.path("simulationId").asText(),
                        "expectedTripVersion", simClosed.path("affectedTripVersion").asInt(),
                        "actionType", "MANTENER_PLAN",
                        "rationale", "No debe permitirse con cierre vigente"
                ),
                null);
        assertThat(blockedConfirm.statusCode()).isEqualTo(409);

        // Bucle de cierre ML: registrar horas reales y exportar dataset (solo ADMIN)
        String actJson = objectMapper.writeValueAsString(Map.of(
                "actualDepartureUtc", "2026-11-20T12:45:00Z",
                "actualArrivalUtc", "2026-11-20T21:20:00Z",
                "incidentNotes", "Retraso por neblina en Ticlio"
        ));
        HttpRequest putActual = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/trips/" + TRIP_1_ID + "/actual-times"))
                .header("Content-Type", "application/json")
                .header("X-XSRF-TOKEN", op.csrfToken)
                .PUT(HttpRequest.BodyPublishers.ofString(actJson))
                .build();
        HttpResponse<String> putActualRes = op.http.send(putActual, HttpResponse.BodyHandlers.ofString());
        assertThat(putActualRes.statusCode()).isEqualTo(200);

        assertThat(op.get("/api/v1/risk-model/training-dataset").statusCode()).isEqualTo(403);
        SessionClient admin = login("admin", "Demo2026!");
        HttpResponse<String> dsRes = admin.get("/api/v1/risk-model/training-dataset");
        assertThat(dsRes.statusCode()).isEqualTo(200);
        JsonNode dsJson = objectMapper.readTree(dsRes.body());
        assertThat(dsJson.path("count").asInt()).isGreaterThanOrEqualTo(1);
        assertThat(dsJson.path("items").get(0).path("routeCode").asText()).isEqualTo("LIM-HYO-01");
        assertThat(dsJson.path("items").get(0).has("actualDelayMinutes")).isTrue();
    }

    @Test
    @Order(5)
    void cancellationsRelocationWhatIfAndDescentStressWorkEndToEnd() throws Exception {
        SessionClient admin = login("admin", "Demo2026!");

        // 1. Cancelación de encomienda RECIBIDA -> CANCELADA y rechazo posterior 409
        HttpResponse<String> parcelRes = admin.post("/api/v1/parcels",
                Map.of("tripId", TRIP_2_ID, "senderName", "Remitente Cancel", "recipientName", "Dest Cancel",
                        "weightKg", 6.0, "amountPen", "22.00"),
                null);
        assertThat(parcelRes.statusCode()).isEqualTo(201);
        String parcelId = objectMapper.readTree(parcelRes.body()).path("id").asText();

        HttpResponse<String> cancelParcelRes = admin.post("/api/v1/parcels/" + parcelId + "/status-transitions",
                Map.of("targetStatus", "CANCELADA", "notes", "Anulación antes de despacho"), null);
        assertThat(cancelParcelRes.statusCode()).isEqualTo(200);
        assertThat(objectMapper.readTree(cancelParcelRes.body()).path("status").asText()).isEqualTo("CANCELADA");

        HttpResponse<String> blockedAfterCancel = admin.post("/api/v1/parcels/" + parcelId + "/status-transitions",
                Map.of("targetStatus", "EN_TRANSPORTE", "notes", "No debe avanzar"), null);
        assertThat(blockedAfterCancel.statusCode()).isEqualTo(409);

        // 2. Física de descenso andino (masa real + energía potencial + pendiente)
        HttpResponse<String> descentRes = admin.get("/api/v1/trips/" + TRIP_1_ID + "/descent-stress");
        assertThat(descentRes.statusCode()).isEqualTo(200);
        JsonNode descent = objectMapper.readTree(descentRes.body());
        assertThat(descent.path("totalGrossMassKg").asDouble()).isGreaterThanOrEqualTo(14000.0);
        assertThat(descent.path("segments").size()).isEqualTo(5);
        boolean hasNegativeGradeWithEnergy = false;
        for (JsonNode seg : descent.path("segments")) {
            if (seg.path("gradePct").asDouble() < 0 && seg.path("potentialEnergyMj").asDouble() > 0) {
                hasNegativeGradeWithEnergy = true;
            }
        }
        assertThat(hasNegativeGradeWithEnergy).isTrue();

        // 3. Análisis contrafactual What-If (-2h a +3h)
        HttpResponse<String> whatIfRes = admin.post("/api/v1/trips/" + TRIP_2_ID + "/what-if-dispatch", Map.of(), null);
        assertThat(whatIfRes.statusCode()).isEqualTo(200);
        JsonNode whatIf = objectMapper.readTree(whatIfRes.body());
        assertThat(whatIf.path("scenarios").size()).isGreaterThanOrEqualTo(6);

        // 4. Cancelación formal de viaje bloqueado por cierre vial (LIM-TRM-01 no afecta TRIP_1/TRIP_2)
        HttpResponse<String> busTrmRes = admin.post("/api/v1/buses",
                Map.of("plate", "TRM-910", "model", "Volvo 9800", "seatCapacity", 36, "cargoCapacityKg", 1100,
                        "homeTerminalCode", "LIM-YERB", "turnaroundMinutes", 20), null);
        assertThat(busTrmRes.statusCode()).isEqualTo(201);
        String busTrmId = objectMapper.readTree(busTrmRes.body()).path("id").asText();

        HttpResponse<String> tripTrmRes = admin.post("/api/v1/trips",
                Map.of("routeCode", "LIM-TRM-01", "busId", busTrmId,
                        "scheduledDepartureUtc", "2026-12-21T13:00:00Z", "scheduledArrivalUtc", "2026-12-21T20:30:00Z",
                        "turnaroundMinutes", 20, "baseFarePen", "55.00"), null);
        assertThat(tripTrmRes.statusCode()).isEqualTo(201);
        String tripTrmId = objectMapper.readTree(tripTrmRes.body()).path("id").asText();

        HttpResponse<String> trmSale = admin.post("/api/v1/sales",
                Map.of("tripId", tripTrmId, "seatNumber", 3, "passengerId", PASSENGER_1_ID, "amountPen", "55.00"),
                "idem-cancel-trip-" + UUID.randomUUID());
        assertThat(trmSale.statusCode()).isEqualTo(201);
        String trmTicketId = objectMapper.readTree(trmSale.body()).path("ticketId").asText();

        HttpResponse<String> trmParcel = admin.post("/api/v1/parcels",
                Map.of("tripId", tripTrmId, "senderName", "Rem Trm", "recipientName", "Dest Trm",
                        "weightKg", 5.0, "amountPen", "19.00"), null);
        assertThat(trmParcel.statusCode()).isEqualTo(201);

        JsonNode routes = objectMapper.readTree(admin.get("/api/v1/routes").body()).path("items");
        String trmSegmentId = null;
        for (JsonNode r : routes) {
            if ("LIM-TRM-01".equals(r.path("code").asText())) {
                trmSegmentId = r.path("segments").get(1).path("id").asText();
            }
        }
        assertThat(trmSegmentId).isNotNull();

        HttpResponse<String> trmAlert = admin.post("/api/v1/road-alerts",
                Map.of("segmentId", trmSegmentId, "sourceName", "SUTRAN", "status", "CERRADO",
                        "originType", "OFICIAL_MANUAL", "description", "Cierre prueba LIM-TRM-01",
                        "validUntilUtc", Instant.now().plus(6, ChronoUnit.HOURS).toString()), null);
        assertThat(trmAlert.statusCode()).isEqualTo(201);

        HttpResponse<String> simTrmRes = admin.post("/api/v1/trips/" + tripTrmId + "/contingency-simulations", Map.of(), null);
        assertThat(simTrmRes.statusCode()).isEqualTo(200);
        JsonNode simTrm = objectMapper.readTree(simTrmRes.body());
        assertThat(simTrm.path("hasActiveRoadClosure").asBoolean()).isTrue();
        boolean hasCancelOpt = false;
        for (JsonNode opt : simTrm.path("options")) {
            if ("CANCELAR_VIAJE".equals(opt.path("actionType").asText()) && opt.path("confirmable").asBoolean()) {
                hasCancelOpt = true;
            }
        }
        assertThat(hasCancelOpt).isTrue();

        HttpResponse<String> cancelTripRes = admin.post("/api/v1/trips/" + tripTrmId + "/contingency-decisions",
                Map.of("simulationId", simTrm.path("simulationId").asText(),
                        "expectedTripVersion", simTrm.path("affectedTripVersion").asInt(),
                        "actionType", "CANCELAR_VIAJE",
                        "rationale", "Cierre vial activo en ruta LIM-TRM-01"), null);
        assertThat(cancelTripRes.statusCode()).isEqualTo(200);
        assertThat(objectMapper.readTree(cancelTripRes.body()).path("tripStatus").asText()).isEqualTo("CANCELADO");
        assertThat(objectMapper.readTree(admin.get("/api/v1/tickets/" + trmTicketId).body()).path("status").asText()).isEqualTo("ANULADO");

        // Marcar tramo DESPEJADO debe desactivar automáticamente alertas previas activas del tramo
        HttpResponse<String> clearAlertRes = admin.post("/api/v1/road-alerts",
                Map.of("segmentId", trmSegmentId, "sourceName", "OPERADOR_MANUAL", "status", "DESPEJADO",
                        "originType", "OFICIAL_MANUAL",
                        "validUntilUtc", Instant.now().plus(6, ChronoUnit.HOURS).toString()), null);
        assertThat(clearAlertRes.statusCode()).isEqualTo(201);
        assertThat(objectMapper.readTree(clearAlertRes.body()).path("clearedPreviousAlerts").asInt()).isGreaterThanOrEqualTo(1);
        JsonNode activeAlertsAfterClear = objectMapper.readTree(admin.get("/api/v1/road-alerts").body()).path("items");
        for (JsonNode a : activeAlertsAfterClear) {
            if (trmSegmentId.equals(a.path("segmentId").asText())) {
                assertThat(a.path("status").asText()).isNotEqualTo("CERRADO");
            }
        }

        // 5. Rescate transaccional multi-viaje (CANCELAR_Y_REUBICAR) de HYO-LIM-01 hacia HYO-LIM-ALT-01
        HttpResponse<String> busSrcRes = admin.post("/api/v1/buses",
                Map.of("plate", "RES-911", "model", "Scania K400", "seatCapacity", 36, "cargoCapacityKg", 1100,
                        "homeTerminalCode", "HYO-TERM", "turnaroundMinutes", 20), null);
        HttpResponse<String> busDstRes = admin.post("/api/v1/buses",
                Map.of("plate", "RES-912", "model", "Volvo B430", "seatCapacity", 40, "cargoCapacityKg", 1400,
                        "homeTerminalCode", "HYO-TERM", "turnaroundMinutes", 20), null);
        assertThat(busSrcRes.statusCode()).isEqualTo(201);
        assertThat(busDstRes.statusCode()).isEqualTo(201);
        String busSrcId = objectMapper.readTree(busSrcRes.body()).path("id").asText();
        String busDstId = objectMapper.readTree(busDstRes.body()).path("id").asText();

        HttpResponse<String> tripSrcRes = admin.post("/api/v1/trips",
                Map.of("routeCode", "HYO-LIM-01", "busId", busSrcId,
                        "scheduledDepartureUtc", "2026-12-22T12:00:00Z", "scheduledArrivalUtc", "2026-12-22T20:00:00Z",
                        "turnaroundMinutes", 20, "baseFarePen", "65.00"), null);
        HttpResponse<String> tripDstRes = admin.post("/api/v1/trips",
                Map.of("routeCode", "HYO-LIM-ALT-01", "busId", busDstId,
                        "scheduledDepartureUtc", "2026-12-22T13:00:00Z", "scheduledArrivalUtc", "2026-12-22T22:30:00Z",
                        "turnaroundMinutes", 20, "baseFarePen", "75.00"), null);
        assertThat(tripSrcRes.statusCode()).isEqualTo(201);
        assertThat(tripDstRes.statusCode()).isEqualTo(201);
        String tripSrcId = objectMapper.readTree(tripSrcRes.body()).path("id").asText();
        String tripDstId = objectMapper.readTree(tripDstRes.body()).path("id").asText();

        HttpResponse<String> srcSale = admin.post("/api/v1/sales",
                Map.of("tripId", tripSrcId, "seatNumber", 7, "passengerId", PASSENGER_1_ID, "amountPen", "65.00"),
                "idem-rescue-" + UUID.randomUUID());
        assertThat(srcSale.statusCode()).isEqualTo(201);
        String srcTicketId = objectMapper.readTree(srcSale.body()).path("ticketId").asText();

        HttpResponse<String> srcParcel = admin.post("/api/v1/parcels",
                Map.of("tripId", tripSrcId, "senderName", "Rem Rescate", "recipientName", "Dest Rescate",
                        "weightKg", 9.5, "amountPen", "30.00"), null);
        assertThat(srcParcel.statusCode()).isEqualTo(201);

        HttpResponse<String> simRescueRes = admin.post("/api/v1/trips/" + tripSrcId + "/contingency-simulations", Map.of(), null);
        assertThat(simRescueRes.statusCode()).isEqualTo(200);
        JsonNode simRescue = objectMapper.readTree(simRescueRes.body());
        String relocateOptTripId = null;
        for (JsonNode opt : simRescue.path("options")) {
            if ("CANCELAR_Y_REUBICAR".equals(opt.path("actionType").asText())
                    && tripDstId.equals(opt.path("relocatedTripId").asText())
                    && opt.path("confirmable").asBoolean()) {
                relocateOptTripId = opt.path("relocatedTripId").asText();
            }
        }
        assertThat(relocateOptTripId).isEqualTo(tripDstId);

        HttpResponse<String> rescueConfirm = admin.post("/api/v1/trips/" + tripSrcId + "/contingency-decisions",
                Map.of("simulationId", simRescue.path("simulationId").asText(),
                        "expectedTripVersion", simRescue.path("affectedTripVersion").asInt(),
                        "actionType", "CANCELAR_Y_REUBICAR",
                        "relocatedTripId", tripDstId,
                        "rationale", "Rescate transaccional hacia ruta alterna HYO-LIM-ALT-01"), null);
        assertThat(rescueConfirm.statusCode()).isEqualTo(200);
        JsonNode rescueJson = objectMapper.readTree(rescueConfirm.body());
        assertThat(rescueJson.path("tripStatus").asText()).isEqualTo("CANCELADO");
        assertThat(rescueJson.path("relocatedTripId").asText()).isEqualTo(tripDstId);
        assertThat(rescueJson.path("reassignedTickets").asInt()).isEqualTo(1);
        assertThat(rescueJson.path("reassignedParcels").asInt()).isEqualTo(1);
        assertThat(objectMapper.readTree(admin.get("/api/v1/tickets/" + srcTicketId).body()).path("tripId").asText()).isEqualTo(tripDstId);
    }

    @Test
    @Order(6)
    void historicalTripsAreReadOnlyAndExposeFrozenAuditHistory() throws Exception {
        SessionClient admin = login("admin", "Demo2026!");
        String histCase1Id = "55555555-5555-5555-5555-555555555591";
        String histCase2Id = "55555555-5555-5555-5555-555555555592";

        // Caso 1 (22/03/2026, LIM-HYO-01 COMPLETADO): expone historial completo congelado
        HttpResponse<String> w1 = admin.get("/api/v1/trips/" + histCase1Id + "/weather");
        assertThat(w1.statusCode()).isEqualTo(200);
        JsonNode w1Json = objectMapper.readTree(w1.body());
        assertThat(w1Json.path("overallStatus").asText()).isEqualTo("VIGENTE");
        assertThat(w1Json.path("observations").get(2).path("source").asText()).isEqualTo("OPEN_METEO_ARCHIVE");
        assertThat(w1Json.path("observations").get(2).path("weatherCode").asInt()).isEqualTo(75);

        HttpResponse<String> cop1 = admin.get("/api/v1/trips/" + histCase1Id + "/copilot-advisories");
        assertThat(cop1.statusCode()).isEqualTo(200);
        assertThat(objectMapper.readTree(cop1.body()).path("advisories").size()).isGreaterThanOrEqualTo(1);

        HttpResponse<String> ch1 = admin.get("/api/v1/trips/" + histCase1Id + "/contingency-history");
        assertThat(ch1.statusCode()).isEqualTo(200);
        assertThat(objectMapper.readTree(ch1.body()).path("decisions").size()).isGreaterThanOrEqualTo(1);

        HttpResponse<String> alerts1 = admin.get(
                "/api/v1/road-alerts?routeId=33333333-3333-3333-3333-333333333301&asOfUtc=2026-03-22T18:00:00Z");
        assertThat(alerts1.statusCode()).isEqualTo(200);
        assertThat(objectMapper.readTree(alerts1.body()).path("items").get(0).path("status").asText())
                .isEqualTo("TRANSITO_RESTRINGIDO");

        // Caso 2 (25/02/2026, HYO-LIM-01 CANCELADO): expone rescate CANCELAR_Y_REUBICAR y cierre CERRADO
        HttpResponse<String> ch2 = admin.get("/api/v1/trips/" + histCase2Id + "/contingency-history");
        assertThat(ch2.statusCode()).isEqualTo(200);
        assertThat(objectMapper.readTree(ch2.body()).path("decisions").get(0).path("actionType").asText())
                .isEqualTo("CANCELAR_Y_REUBICAR");

        HttpResponse<String> alerts2 = admin.get(
                "/api/v1/road-alerts?routeId=33333333-3333-3333-3333-333333333302&asOfUtc=2026-02-25T13:00:00Z");
        assertThat(alerts2.statusCode()).isEqualTo(200);
        assertThat(objectMapper.readTree(alerts2.body()).path("items").get(0).path("status").asText())
                .isEqualTo("CERRADO");

        // Toda mutación sobre viaje histórico COMPLETADO devuelve 409 Conflict
        assertThat(admin.post("/api/v1/trips/" + histCase1Id + "/weather-refreshes?force=true", Map.of(), null).statusCode())
                .isEqualTo(409);
        assertThat(admin.post("/api/v1/trips/" + histCase1Id + "/official-sources-sync", Map.of(), null).statusCode())
                .isEqualTo(409);
        assertThat(admin.post("/api/v1/trips/" + histCase1Id + "/risk-assessments", Map.of(), null).statusCode())
                .isEqualTo(409);
        assertThat(admin.post("/api/v1/trips/" + histCase1Id + "/copilot-advisories", Map.of(), null).statusCode())
                .isEqualTo(409);
        assertThat(admin.post("/api/v1/trips/" + histCase1Id + "/what-if-dispatch", Map.of(), null).statusCode())
                .isEqualTo(409);
        assertThat(admin.post("/api/v1/trips/" + histCase1Id + "/contingency-simulations", Map.of(), null).statusCode())
                .isEqualTo(409);
        assertThat(admin.post("/api/v1/sales", Map.of(
                "tripId", histCase1Id,
                "seatNumber", 30,
                "passengerId", PASSENGER_1_ID,
                "amountPen", "65.00"
        ), "hist-readonly-" + UUID.randomUUID()).statusCode()).isEqualTo(409);
        assertThat(admin.post("/api/v1/parcels", Map.of(
                "tripId", histCase1Id,
                "senderName", "Rem Hist",
                "recipientName", "Dest Hist",
                "weightKg", 5.0,
                "amountPen", "20.00"
        ), null).statusCode()).isEqualTo(409);

        String actJson = objectMapper.writeValueAsString(Map.of(
                "actualDepartureUtc", "2026-03-22T18:10:00Z",
                "actualArrivalUtc", "2026-03-23T03:05:00Z",
                "incidentNotes", "Intento de modificación sobre histórico"
        ));
        HttpRequest putActual = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/trips/" + histCase1Id + "/actual-times"))
                .header("Content-Type", "application/json")
                .header("X-XSRF-TOKEN", admin.csrfToken)
                .PUT(HttpRequest.BodyPublishers.ofString(actJson))
                .build();
        assertThat(admin.http.send(putActual, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(409);

        // Guard de ventana Open-Meteo [-6h, +72h] también aplica sobre viajes PROGRAMADO fuera de rango
        assertThat(admin.post("/api/v1/trips/" + TRIP_1_ID + "/weather-refreshes?force=true", Map.of(), null).statusCode())
                .isEqualTo(409);
    }

    private SessionClient login(String username, String password) throws Exception {
        CookieManager cm = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        HttpClient http = HttpClient.newBuilder().cookieHandler(cm).build();
        SessionClient client = new SessionClient("http://127.0.0.1:" + port, http, cm, objectMapper);
        HttpResponse<String> loginRes = client.post("/api/v1/auth/login",
                Map.of("username", username, "password", password), null);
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

        HttpResponse<String> post(String path, Object body, String idempotencyKey) throws Exception {
            String json = mapper.writeValueAsString(body);
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(baseUrl + path))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json));
            if (csrfToken != null && !csrfToken.isBlank()) {
                b.header("X-XSRF-TOKEN", csrfToken);
            }
            if (idempotencyKey != null) {
                b.header("Idempotency-Key", idempotencyKey);
            }
            return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
        }

        HttpResponse<String> postRawWithoutCsrf(String path, Object body) throws Exception {
            String json = mapper.writeValueAsString(body);
            HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + path))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json))
                    .build();
            return http.send(req, HttpResponse.BodyHandlers.ofString());
        }
    }
}
