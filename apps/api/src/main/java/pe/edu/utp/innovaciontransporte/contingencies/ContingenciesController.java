package pe.edu.utp.innovaciontransporte.contingencies;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import pe.edu.utp.innovaciontransporte.common.AuditService;
import pe.edu.utp.innovaciontransporte.common.JdbcHelper;
import pe.edu.utp.innovaciontransporte.common.TripOperationsSupport;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1")
public class ContingenciesController {

    private final JdbcTemplate jdbc;
    private final AuditService audit;
    private final ObjectMapper objectMapper;
    private final TripOperationsSupport ops;

    public ContingenciesController(
            JdbcTemplate jdbc,
            AuditService audit,
            ObjectMapper objectMapper,
            TripOperationsSupport ops
    ) {
        this.jdbc = jdbc;
        this.audit = audit;
        this.objectMapper = objectMapper;
        this.ops = ops;
    }

    @PostMapping("/trips/{id}/contingency-simulations")
    @Transactional
    public Map<String, Object> simulateContingency(
            @PathVariable UUID id,
            @RequestBody(required = false) SimulationRequest body,
            Authentication auth
    ) {
        Map<String, Object> initialTrip = ops.requireTrip(id);
        UUID busId = JdbcHelper.uuid(initialTrip.get("bus_id"));
        Instant initialArrivalUtc = JdbcHelper.instant(initialTrip.get("scheduled_arrival_utc"));
        int turnaround = ((Number) initialTrip.get("turnaround_minutes")).intValue();

        List<Map<String, Object>> nextTrips = jdbc.queryForList(
                """
                SELECT t.*, r.code AS route_code, r.name AS route_name, r.road_status_verified
                FROM trips t
                JOIN routes r ON r.id = t.route_id
                WHERE (t.previous_trip_id = ? OR (t.bus_id = ? AND t.id <> ? AND t.scheduled_departure_utc >= ?))
                  AND t.status IN ('PROGRAMADO', 'REPROGRAMADO')
                ORDER BY t.scheduled_departure_utc ASC
                LIMIT 1
                """,
                id, busId, id, JdbcHelper.ts(initialArrivalUtc)
        );

        Map<String, Object> affectedTrip = nextTrips.isEmpty() ? initialTrip : nextTrips.get(0);
        UUID affectedTripId = JdbcHelper.uuid(affectedTrip.get("id"));
        UUID targetRouteId = JdbcHelper.uuid(affectedTrip.get("route_id"));
        UUID initialRouteId = JdbcHelper.uuid(initialTrip.get("route_id"));
        int tripVersion = ((Number) affectedTrip.get("version")).intValue();
        Instant affectedDepUtc = JdbcHelper.instant(affectedTrip.get("scheduled_departure_utc"));
        Instant affectedArrUtc = JdbcHelper.instant(affectedTrip.get("scheduled_arrival_utc"));
        String affectedOrigin = String.valueOf(affectedTrip.get("origin_terminal_code"));
        String affectedDest = String.valueOf(affectedTrip.get("destination_terminal_code"));

        Instant readyBaselineUtc = initialArrivalUtc.plus(turnaround, ChronoUnit.MINUTES);
        long marginMinutes = Duration.between(readyBaselineUtc, affectedDepUtc).toMinutes();
        Instant delay30ReadyUtc = readyBaselineUtc.plus(30, ChronoUnit.MINUTES);
        long delay30Lost = Math.max(0L, Duration.between(affectedDepUtc, delay30ReadyUtc).toMinutes());
        Instant delay60ReadyUtc = readyBaselineUtc.plus(60, ChronoUnit.MINUTES);
        long delay60Lost = Math.max(0L, Duration.between(affectedDepUtc, delay60ReadyUtc).toMinutes());

        int soldTickets = ops.countActiveTickets(affectedTripId);
        int maxSoldSeat = ops.maxActiveSeatNumber(affectedTripId);
        int parcelCount = ops.countTripParcels(affectedTripId);
        BigDecimal parcelWeightKg = ops.sumTripParcelWeight(affectedTripId);

        List<String> closedAlerts = ops.findActiveClosureDescriptions(initialRouteId, targetRouteId);
        boolean hasClosure = !closedAlerts.isEmpty();

        String latestRiskLevel = ops.findLatestRiskLevel(id);
        List<Map<String, Object>> options = new ArrayList<>();

        Map<String, Object> keepOption = new LinkedHashMap<>();
        keepOption.put("optionCode", "MANTENER_PLAN");
        keepOption.put("actionType", "MANTENER_PLAN");
        keepOption.put("label", "Mantener plan y bus actual");
        keepOption.put("viable", !hasClosure);
        keepOption.put("confirmable", !hasClosure);
        keepOption.put("statusLabel", hasClosure ? "Descartado (cierre vial)" : (delay30Lost > 0 ? "Riesgo de demora +" + delay30Lost + " min" : "Vigente"));
        keepOption.put("reason", hasClosure
                ? "Se detectó cierre vial vigente (" + String.join("; ", closedAlerts) + "); itinerario descartado incluso con riesgo bajo."
                : "Bajo escenario +30 min, el viaje posterior saldría con " + delay30Lost + " min de retraso.");
        options.add(keepOption);

        List<Map<String, Object>> candidateBuses = jdbc.queryForList(
                "SELECT id, plate, model, enabled_seats, cargo_capacity_kg, current_terminal_code, status FROM buses WHERE id <> ? ORDER BY plate",
                busId
        );

        for (Map<String, Object> bus : candidateBuses) {
            UUID candId = JdbcHelper.uuid(bus.get("id"));
            String plate = String.valueOf(bus.get("plate"));
            int enabledSeats = ((Number) bus.get("enabled_seats")).intValue();
            BigDecimal cargoCap = JdbcHelper.decimal(bus.get("cargo_capacity_kg"));
            String term = String.valueOf(bus.get("current_terminal_code"));
            String busStatus = String.valueOf(bus.get("status"));

            List<String> rejections = new ArrayList<>();
            if (hasClosure) {
                rejections.add("Tramo de ruta cerrado actualmente");
            }
            if (!"DISPONIBLE".equals(busStatus)) {
                rejections.add("Estado actual del bus: " + busStatus);
            }
            if (!affectedOrigin.equals(term)) {
                rejections.add("Terminal distinto (" + term + " != " + affectedOrigin + ")");
            }
            if (ops.hasBusScheduleOverlap(candId, affectedTripId, affectedDepUtc, affectedArrUtc)) {
                rejections.add("Bus comprometido en otro viaje en ese horario");
            }
            if (enabledSeats < soldTickets) {
                rejections.add("Asientos habilitados insuficientes (" + enabledSeats + " < " + soldTickets + " pasajes)");
            }
            if (enabledSeats < maxSoldSeat) {
                rejections.add("Asientos vendidos fuera de rango (" + maxSoldSeat + " > " + enabledSeats + ")");
            }
            if (cargoCap.compareTo(parcelWeightKg) < 0) {
                rejections.add("Capacidad de carga insuficiente (" + cargoCap + " kg < " + parcelWeightKg + " kg)");
            }

            boolean viable = rejections.isEmpty();
            Map<String, Object> opt = new LinkedHashMap<>();
            opt.put("optionCode", "BUS_" + plate);
            opt.put("actionType", "ASIGNAR_BUS_RESERVA");
            opt.put("reserveBusId", candId);
            opt.put("busPlate", plate);
            opt.put("label", "Asignar bus de reserva " + plate + " (" + enabledSeats + " asientos / " + cargoCap + " kg)");
            opt.put("viable", viable);
            opt.put("confirmable", viable);
            opt.put("statusLabel", viable ? "Viable" : "Rechazado");
            opt.put("reassignedTickets", soldTickets);
            opt.put("reassignedParcels", parcelCount);
            opt.put("totalParcelWeightKg", parcelWeightKg);
            opt.put("reason", viable
                    ? "Cumple terminal " + affectedOrigin + ", disponibilidad, " + enabledSeats + " asientos >= " + soldTickets + " y carga " + cargoCap + " kg >= " + parcelWeightKg + " kg."
                    : String.join(". ", rejections));
            options.add(opt);
        }

        List<Map<String, Object>> altRoutes = jdbc.queryForList(
                """
                SELECT r.code, r.name, r.road_status_verified
                FROM routes r
                JOIN terminals o ON o.id = r.origin_terminal_id
                JOIN terminals d ON d.id = r.destination_terminal_id
                WHERE o.code = ? AND d.code = ? AND r.id <> ? AND r.active = TRUE
                """,
                affectedOrigin, affectedDest, targetRouteId
        );
        for (Map<String, Object> alt : altRoutes) {
            boolean verified = Boolean.TRUE.equals(alt.get("road_status_verified"));
            Map<String, Object> altOpt = new LinkedHashMap<>();
            altOpt.put("optionCode", "ALT_" + alt.get("code"));
            altOpt.put("actionType", "RUTA_ALTERNA");
            altOpt.put("label", "Ruta alterna " + alt.get("code") + " — " + alt.get("name"));
            altOpt.put("viable", verified);
            altOpt.put("confirmable", false);
            altOpt.put("statusLabel", verified ? "Verificada" : "Por verificar");
            altOpt.put("reason", verified
                    ? "Ruta verificada disponible para análisis manual."
                    : "Pendiente: falta verificación de estado vial y aprobación previa antes de poder confirmarse.");
            options.add(altOpt);
        }

        Map<String, Object> reschedOpt = new LinkedHashMap<>();
        reschedOpt.put("optionCode", "REPROGRAMAR_30M");
        reschedOpt.put("actionType", "REPROGRAMAR");
        reschedOpt.put("label", "Reprogramar viaje posterior (+30 min escenario)");
        reschedOpt.put("suggestedDepartureUtc", delay30ReadyUtc.toString());
        reschedOpt.put("viable", !hasClosure);
        reschedOpt.put("confirmable", !hasClosure);
        reschedOpt.put("statusLabel", hasClosure ? "Descartado (cierre vial)" : "Reprogramación lista (" + delay30Lost + " min ajuste)");
        reschedOpt.put("reason", hasClosure
                ? "La ruta tiene un cierre vial vigente; la reprogramación sobre el mismo tramo no puede confirmarse."
                : "Permite mantener el bus original absorbiendo el tiempo de preparación de " + turnaround + " min.");
        options.add(reschedOpt);

        UUID simulationId = UUID.randomUUID();
        String optionsJson;
        try {
            optionsJson = objectMapper.writeValueAsString(options);
        } catch (Exception ex) {
            optionsJson = "[]";
        }
        optionsJson = TripOperationsSupport.truncateText(optionsJson, 3950);

        jdbc.update(
                """
                INSERT INTO contingency_simulations
                (id, initial_trip_id, affected_trip_id, trip_version, risk_level, margin_minutes,
                 delay_30_ready_utc, delay_30_lost_minutes, delay_60_ready_utc, delay_60_lost_minutes, options_json)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                simulationId, id, affectedTripId, tripVersion, latestRiskLevel, marginMinutes,
                JdbcHelper.ts(delay30ReadyUtc), delay30Lost, JdbcHelper.ts(delay60ReadyUtc), delay60Lost, optionsJson
        );
        audit.record(auth, "contingencies", "SIMULATE_CONTINGENCY", "TRIP", affectedTripId.toString(),
                "Simulación +30/60 min generada con versión=" + tripVersion + " cierre=" + hasClosure);

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("simulationId", simulationId);
        response.put("initialTripId", id);
        response.put("affectedTripId", affectedTripId);
        response.put("affectedTripVersion", tripVersion);
        response.put("riskLevel", latestRiskLevel);
        response.put("turnaroundMinutes", turnaround);
        response.put("readyBaselineUtc", readyBaselineUtc.toString());
        response.put("affectedScheduledDepartureUtc", affectedDepUtc.toString());
        response.put("marginMinutes", marginMinutes);
        response.put("delay30ReadyUtc", delay30ReadyUtc.toString());
        response.put("delay30LostMinutes", delay30Lost);
        response.put("delay60ReadyUtc", delay60ReadyUtc.toString());
        response.put("delay60LostMinutes", delay60Lost);
        response.put("soldTicketsCount", soldTickets);
        response.put("parcelCount", parcelCount);
        response.put("totalParcelWeightKg", parcelWeightKg);
        response.put("hasActiveRoadClosure", hasClosure);
        response.put("closedSegmentAlerts", closedAlerts);
        response.put("options", options);
        return response;
    }

    @PostMapping("/trips/{id}/contingency-decisions")
    @Transactional
    public Map<String, Object> confirmDecision(
            @PathVariable UUID id,
            @Valid @RequestBody DecisionRequest body,
            Authentication auth
    ) {
        List<Map<String, Object>> simRows = jdbc.queryForList(
                "SELECT id, initial_trip_id, affected_trip_id, delay_30_ready_utc FROM contingency_simulations WHERE id = ?",
                body.simulationId()
        );
        if (simRows.isEmpty()) {
            throw new NoSuchElementException("Simulación no encontrada: " + body.simulationId());
        }
        Map<String, Object> sim = simRows.get(0);
        UUID targetTripId = JdbcHelper.uuid(sim.get("affected_trip_id"));

        List<Map<String, Object>> lockedTrips = jdbc.queryForList(
                "SELECT id, route_id, bus_id, origin_terminal_code, scheduled_departure_utc, scheduled_arrival_utc, version FROM trips WHERE id = ? FOR UPDATE",
                targetTripId
        );
        if (lockedTrips.isEmpty()) {
            throw new NoSuchElementException("Viaje afectado no encontrado.");
        }
        Map<String, Object> targetTrip = lockedTrips.get(0);
        int currentVersion = ((Number) targetTrip.get("version")).intValue();
        if (currentVersion != body.expectedTripVersion()) {
            throw new IllegalStateException(
                    "El estado del viaje cambió (versión actual " + currentVersion + ", esperada " + body.expectedTripVersion()
                            + "). Actualiza la simulación antes de confirmar."
            );
        }

        UUID initialRouteId = JdbcHelper.uuid(ops.requireTrip(id).get("route_id"));
        UUID targetRouteId = JdbcHelper.uuid(targetTrip.get("route_id"));
        List<String> closedAlerts = ops.findActiveClosureDescriptions(initialRouteId, targetRouteId);
        if (!closedAlerts.isEmpty()) {
            throw new IllegalStateException("No se puede confirmar sobre una ruta con cierre vial vigente: " + String.join("; ", closedAlerts));
        }

        UUID previousBusId = JdbcHelper.uuid(targetTrip.get("bus_id"));
        UUID assignedBusId = previousBusId;
        Instant depUtc = JdbcHelper.instant(targetTrip.get("scheduled_departure_utc"));
        Instant arrUtc = JdbcHelper.instant(targetTrip.get("scheduled_arrival_utc"));
        String originTerm = String.valueOf(targetTrip.get("origin_terminal_code"));

        int soldTickets = ops.countActiveTickets(targetTripId);
        int parcelCount = ops.countTripParcels(targetTripId);
        BigDecimal parcelWeightKg = ops.sumTripParcelWeight(targetTripId);
        Instant newDeparture = null;

        if ("ASIGNAR_BUS_RESERVA".equals(body.actionType())) {
            if (body.reserveBusId() == null) {
                throw new IllegalArgumentException("reserveBusId es obligatorio para ASIGNAR_BUS_RESERVA.");
            }
            List<Map<String, Object>> busRows = jdbc.queryForList(
                    "SELECT id, plate, seat_capacity, enabled_seats, cargo_capacity_kg, current_terminal_code, status FROM buses WHERE id = ? FOR UPDATE",
                    body.reserveBusId()
            );
            if (busRows.isEmpty()) {
                throw new NoSuchElementException("Bus de reserva no encontrado.");
            }
            Map<String, Object> bus = busRows.get(0);
            int seatCapacity = ((Number) bus.get("seat_capacity")).intValue();
            int enabledSeats = ((Number) bus.get("enabled_seats")).intValue();
            BigDecimal cargoCap = JdbcHelper.decimal(bus.get("cargo_capacity_kg"));
            String term = String.valueOf(bus.get("current_terminal_code"));
            String busStatus = String.valueOf(bus.get("status"));

            if (!"DISPONIBLE".equals(busStatus) || !originTerm.equals(term)) {
                throw new IllegalStateException("El bus de reserva ya no está disponible en el terminal " + originTerm + ".");
            }
            if (enabledSeats < soldTickets) {
                throw new IllegalStateException("El bus seleccionado tiene asientos insuficientes (" + enabledSeats + " < " + soldTickets + ").");
            }
            int maxSoldSeat = ops.maxActiveSeatNumber(targetTripId);
            if (enabledSeats < maxSoldSeat) {
                throw new IllegalStateException("El bus seleccionado no cubre el número de asiento vendido (" + maxSoldSeat + " > " + enabledSeats + ").");
            }
            if (cargoCap.compareTo(parcelWeightKg) < 0) {
                throw new IllegalStateException("El bus seleccionado no soporta el peso total de encomiendas.");
            }
            if (ops.hasBusScheduleOverlap(body.reserveBusId(), targetTripId, depUtc, arrUtc)) {
                throw new IllegalStateException("El bus de reserva tiene otra asignación incompatible en el mismo intervalo.");
            }

            assignedBusId = body.reserveBusId();
            jdbc.update("UPDATE trips SET bus_id = ?, version = version + 1 WHERE id = ?", assignedBusId, targetTripId);
            jdbc.update("UPDATE buses SET status = 'EN_SERVICIO' WHERE id = ?", assignedBusId);
            syncTripSeatMap(targetTripId, seatCapacity, enabledSeats);

            if (!previousBusId.equals(assignedBusId)) {
                Integer remainingTrips = jdbc.queryForObject(
                        "SELECT COUNT(*) FROM trips WHERE bus_id = ? AND status IN ('PROGRAMADO', 'EN_CURSO', 'REPROGRAMADO')",
                        Integer.class,
                        previousBusId
                );
                if (remainingTrips == null || remainingTrips == 0) {
                    jdbc.update("UPDATE buses SET status = 'DISPONIBLE' WHERE id = ? AND status = 'EN_SERVICIO'", previousBusId);
                }
            }
        } else if ("REPROGRAMAR".equals(body.actionType())) {
            newDeparture = body.newDepartureUtc() != null && !body.newDepartureUtc().isBlank()
                    ? Instant.parse(body.newDepartureUtc())
                    : JdbcHelper.instant(sim.get("delay_30_ready_utc"));
            long durationMin = Duration.between(depUtc, arrUtc).toMinutes();
            Instant newArrival = newDeparture.plus(durationMin, ChronoUnit.MINUTES);
            jdbc.update(
                    "UPDATE trips SET scheduled_departure_utc = ?, scheduled_arrival_utc = ?, status = 'REPROGRAMADO', version = version + 1 WHERE id = ?",
                    JdbcHelper.ts(newDeparture), JdbcHelper.ts(newArrival), targetTripId
            );
        } else {
            jdbc.update("UPDATE trips SET version = version + 1 WHERE id = ?", targetTripId);
        }

        UUID decisionId = UUID.randomUUID();
        String actor = auth != null ? auth.getName() : "sistema";
        String rationale = body.rationale() != null && !body.rationale().isBlank()
                ? body.rationale().trim()
                : "Decisión confirmada por operador";

        jdbc.update(
                """
                INSERT INTO contingency_decisions
                (id, simulation_id, initial_trip_id, affected_trip_id, action_type, previous_bus_id, assigned_bus_id,
                 new_departure_utc, reassigned_tickets, reassigned_parcels, rationale, decided_by)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                decisionId, body.simulationId(), id, targetTripId, body.actionType(),
                previousBusId, assignedBusId, JdbcHelper.ts(newDeparture),
                soldTickets, parcelCount, rationale, actor
        );
        audit.record(auth, "contingencies", "CONFIRM_DECISION", "TRIP", targetTripId.toString(),
                "Contingencia " + body.actionType() + " aplicada; boletos=" + soldTickets + " encomiendas=" + parcelCount);

        return Map.ofEntries(
                Map.entry("decisionId", decisionId),
                Map.entry("affectedTripId", targetTripId),
                Map.entry("actionType", body.actionType()),
                Map.entry("assignedBusId", assignedBusId),
                Map.entry("newDepartureUtc", newDeparture != null ? newDeparture.toString() : depUtc.toString()),
                Map.entry("reassignedTickets", soldTickets),
                Map.entry("reassignedParcels", parcelCount),
                Map.entry("newTripVersion", currentVersion + 1)
        );
    }

    private void syncTripSeatMap(UUID tripId, int seatCapacity, int enabledSeats) {
        Integer currentMaxObj = jdbc.queryForObject(
                "SELECT COALESCE(MAX(seat_number), 0) FROM trip_seats WHERE trip_id = ?",
                Integer.class,
                tripId
        );
        int currentMaxSeat = currentMaxObj != null ? currentMaxObj : 0;
        if (seatCapacity > currentMaxSeat) {
            List<Object[]> batch = new ArrayList<>();
            for (int seat = currentMaxSeat + 1; seat <= seatCapacity; seat++) {
                boolean enabled = seat <= enabledSeats;
                batch.add(new Object[]{UUID.randomUUID(), tripId, seat, enabled, enabled ? "DISPONIBLE" : "BLOQUEADO"});
            }
            jdbc.batchUpdate(
                    "INSERT INTO trip_seats (id, trip_id, seat_number, enabled, status, active_ticket_id) VALUES (?, ?, ?, ?, ?, NULL)",
                    batch
            );
        }
        jdbc.update(
                "UPDATE trip_seats SET enabled = FALSE, status = 'BLOQUEADO' WHERE trip_id = ? AND seat_number > ? AND status = 'DISPONIBLE'",
                tripId, enabledSeats
        );
        jdbc.update(
                "UPDATE trip_seats SET enabled = TRUE, status = 'DISPONIBLE' WHERE trip_id = ? AND seat_number <= ? AND status = 'BLOQUEADO' AND active_ticket_id IS NULL",
                tripId, enabledSeats
        );
    }

    public record SimulationRequest(List<Integer> delayScenariosMinutes) {
    }

    public record DecisionRequest(
            @NotNull UUID simulationId,
            int expectedTripVersion,
            @Pattern(regexp = "MANTENER_PLAN|ASIGNAR_BUS_RESERVA|REPROGRAMAR") String actionType,
            UUID reserveBusId,
            String newDepartureUtc,
            String rationale
    ) {
    }
}
