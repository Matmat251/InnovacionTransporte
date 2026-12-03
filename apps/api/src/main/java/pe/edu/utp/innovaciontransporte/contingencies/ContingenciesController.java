package pe.edu.utp.innovaciontransporte.contingencies;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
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

    @GetMapping("/trips/{id}/contingency-history")
    public Map<String, Object> listContingencyHistory(@PathVariable UUID id) {
        ops.requireTrip(id);
        List<Map<String, Object>> decisions = jdbc.query(
                """
                SELECT cd.id, cd.simulation_id, cd.initial_trip_id, cd.affected_trip_id, cd.action_type,
                       prevb.plate AS previous_bus_plate, assb.plate AS assigned_bus_plate,
                       cd.relocated_trip_id, relr.code AS relocated_route_code,
                       cd.new_departure_utc, cd.reassigned_tickets, cd.reassigned_parcels,
                       cd.rationale, cd.decided_by, cd.decided_at_utc,
                       cs.risk_level, cs.margin_minutes, cs.options_json
                FROM contingency_decisions cd
                LEFT JOIN buses prevb ON prevb.id = cd.previous_bus_id
                LEFT JOIN buses assb ON assb.id = cd.assigned_bus_id
                LEFT JOIN trips relt ON relt.id = cd.relocated_trip_id
                LEFT JOIN routes relr ON relr.id = relt.route_id
                LEFT JOIN contingency_simulations cs ON cs.id = cd.simulation_id
                WHERE cd.initial_trip_id = ? OR cd.affected_trip_id = ? OR cd.relocated_trip_id = ?
                ORDER BY cd.decided_at_utc DESC
                """,
                (rs, i) -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("id", JdbcHelper.uuid(rs.getString("id")));
                    row.put("simulationId", JdbcHelper.uuid(rs.getString("simulation_id")));
                    row.put("initialTripId", JdbcHelper.uuid(rs.getString("initial_trip_id")));
                    row.put("affectedTripId", rs.getString("affected_trip_id") != null ? JdbcHelper.uuid(rs.getString("affected_trip_id")) : null);
                    row.put("actionType", rs.getString("action_type"));
                    row.put("previousBusPlate", rs.getString("previous_bus_plate") != null ? rs.getString("previous_bus_plate") : "");
                    row.put("assignedBusPlate", rs.getString("assigned_bus_plate") != null ? rs.getString("assigned_bus_plate") : "");
                    row.put("relocatedTripId", rs.getString("relocated_trip_id") != null ? JdbcHelper.uuid(rs.getString("relocated_trip_id")) : null);
                    row.put("relocatedRouteCode", rs.getString("relocated_route_code") != null ? rs.getString("relocated_route_code") : "");
                    Instant newDep = JdbcHelper.instant(rs, "new_departure_utc");
                    row.put("newDepartureUtc", newDep != null ? newDep.toString() : null);
                    row.put("reassignedTickets", rs.getInt("reassigned_tickets"));
                    row.put("reassignedParcels", rs.getInt("reassigned_parcels"));
                    row.put("rationale", rs.getString("rationale"));
                    row.put("decidedBy", rs.getString("decided_by"));
                    row.put("decidedAtUtc", JdbcHelper.instant(rs, "decided_at_utc").toString());
                    row.put("riskLevel", rs.getString("risk_level") != null ? rs.getString("risk_level") : "");
                    row.put("marginMinutes", rs.getObject("margin_minutes") != null ? ((Number) rs.getObject("margin_minutes")).intValue() : null);
                    row.put("optionsJson", rs.getString("options_json") != null ? rs.getString("options_json") : "[]");
                    return row;
                },
                id, id, id
        );
        return Map.of("tripId", id, "decisions", decisions);
    }

    @PostMapping("/trips/{id}/contingency-simulations")
    @Transactional
    public Map<String, Object> simulateContingency(
            @PathVariable UUID id,
            @RequestBody(required = false) SimulationRequest body,
            Authentication auth
    ) {
        Map<String, Object> initialTrip = ops.requireTripMutable(id);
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

        // Opciones de rescate transaccional multi-viaje (CANCELAR_Y_REUBICAR) en rutas abiertas
        List<Map<String, Object>> relocationCandidates = jdbc.queryForList(
                """
                SELECT t.id, t.route_id, r.code AS route_code, r.name AS route_name, b.plate AS bus_plate,
                       b.enabled_seats, b.cargo_capacity_kg, t.scheduled_departure_utc
                FROM trips t
                JOIN routes r ON r.id = t.route_id
                JOIN buses b ON b.id = t.bus_id
                WHERE t.id <> ?
                  AND t.origin_terminal_code = ?
                  AND t.destination_terminal_code = ?
                  AND t.status IN ('PROGRAMADO', 'REPROGRAMADO')
                  AND t.scheduled_departure_utc >= ?
                ORDER BY t.scheduled_departure_utc ASC
                """,
                affectedTripId, affectedOrigin, affectedDest, JdbcHelper.ts(affectedDepUtc.minus(6, ChronoUnit.HOURS))
        );
        for (Map<String, Object> cand : relocationCandidates) {
            UUID candId = JdbcHelper.uuid(cand.get("id"));
            UUID candRouteId = JdbcHelper.uuid(cand.get("route_id"));
            if (!ops.findActiveClosureDescriptions(candRouteId, candRouteId).isEmpty()) {
                continue;
            }
            int candEnabledSeats = ((Number) cand.get("enabled_seats")).intValue();
            int candFreeSeats = candEnabledSeats - ops.countActiveTickets(candId);
            BigDecimal candFreeCargo = JdbcHelper.decimal(cand.get("cargo_capacity_kg"))
                    .subtract(ops.sumTripParcelWeight(candId));
            if (candFreeSeats >= soldTickets && candFreeCargo.compareTo(parcelWeightKg) >= 0) {
                String candRouteCode = String.valueOf(cand.get("route_code"));
                String candPlate = String.valueOf(cand.get("bus_plate"));
                Instant candDepUtc = JdbcHelper.instant(cand.get("scheduled_departure_utc"));
                Map<String, Object> rescueOpt = new LinkedHashMap<>();
                rescueOpt.put("optionCode", "REUBICAR_" + candRouteCode + "_" + candId.toString().substring(0, 6).toUpperCase());
                rescueOpt.put("actionType", "CANCELAR_Y_REUBICAR");
                rescueOpt.put("relocatedTripId", candId);
                rescueOpt.put("suggestedDepartureUtc", candDepUtc.toString());
                rescueOpt.put("label", "Cancelar viaje y reubicar carga/pasajes en " + candRouteCode + " (Bus " + candPlate + ")");
                rescueOpt.put("viable", true);
                rescueOpt.put("confirmable", true);
                rescueOpt.put("statusLabel", hasClosure ? "Rescate ante cierre vial" : "Reubicación disponible");
                rescueOpt.put("reassignedTickets", soldTickets);
                rescueOpt.put("reassignedParcels", parcelCount);
                rescueOpt.put("totalParcelWeightKg", parcelWeightKg);
                rescueOpt.put("reason", "Corredor " + candRouteCode + " sin cierre vial: " + candFreeSeats + " asientos libres (>= "
                        + soldTickets + ") y " + candFreeCargo + " kg disponibles en bodega (>= " + parcelWeightKg + " kg).");
                options.add(rescueOpt);
            }
        }

        String affectedStatus = String.valueOf(affectedTrip.get("status"));
        if ("PROGRAMADO".equals(affectedStatus) || "REPROGRAMADO".equals(affectedStatus)) {
            Map<String, Object> cancelOpt = new LinkedHashMap<>();
            cancelOpt.put("optionCode", "CANCELAR_VIAJE");
            cancelOpt.put("actionType", "CANCELAR_VIAJE");
            cancelOpt.put("label", "Cancelar viaje formalmente (anula boletos vigentes y libera bus)");
            cancelOpt.put("viable", true);
            cancelOpt.put("confirmable", true);
            cancelOpt.put("statusLabel", hasClosure ? "Cancelación habilitada (cierre vial)" : "Cancelación formal");
            cancelOpt.put("reason", "Marca el viaje como CANCELADO, anula ventas/boletos y encomiendas en recepción y libera el bus si no tiene otros servicios.");
            options.add(cancelOpt);
        }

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
                "SELECT id, route_id, bus_id, origin_terminal_code, destination_terminal_code, scheduled_departure_utc, scheduled_arrival_utc, status, version FROM trips WHERE id = ? FOR UPDATE",
                targetTripId
        );
        if (lockedTrips.isEmpty()) {
            throw new NoSuchElementException("Viaje afectado no encontrado.");
        }
        Map<String, Object> targetTrip = lockedTrips.get(0);
        if (TripOperationsSupport.isTripReadOnly(targetTrip)) {
            throw new IllegalStateException(
                    "El viaje histórico está en estado " + targetTrip.get("status")
                            + " (solo lectura auditada) y no admite nuevas decisiones."
            );
        }
        int currentVersion = ((Number) targetTrip.get("version")).intValue();
        if (currentVersion != body.expectedTripVersion()) {
            throw new IllegalStateException(
                    "El estado del viaje cambió (versión actual " + currentVersion + ", esperada " + body.expectedTripVersion()
                            + "). Actualiza la simulación antes de confirmar."
            );
        }

        boolean isCancellationAction = "CANCELAR_VIAJE".equals(body.actionType()) || "CANCELAR_Y_REUBICAR".equals(body.actionType());
        UUID initialRouteId = JdbcHelper.uuid(ops.requireTripMutable(id).get("route_id"));
        UUID targetRouteId = JdbcHelper.uuid(targetTrip.get("route_id"));
        List<String> closedAlerts = ops.findActiveClosureDescriptions(initialRouteId, targetRouteId);
        if (!closedAlerts.isEmpty() && !isCancellationAction) {
            throw new IllegalStateException("No se puede confirmar sobre una ruta con cierre vial vigente: " + String.join("; ", closedAlerts));
        }

        UUID previousBusId = JdbcHelper.uuid(targetTrip.get("bus_id"));
        UUID assignedBusId = previousBusId;
        Instant depUtc = JdbcHelper.instant(targetTrip.get("scheduled_departure_utc"));
        Instant arrUtc = JdbcHelper.instant(targetTrip.get("scheduled_arrival_utc"));
        String originTerm = String.valueOf(targetTrip.get("origin_terminal_code"));
        String destTerm = String.valueOf(targetTrip.get("destination_terminal_code"));

        int soldTickets = ops.countActiveTickets(targetTripId);
        int parcelCount = ops.countTripParcels(targetTripId);
        BigDecimal parcelWeightKg = ops.sumTripParcelWeight(targetTripId);
        Instant newDeparture = null;
        String finalTripStatus = String.valueOf(targetTrip.get("status"));
        String actor = auth != null ? auth.getName() : "sistema";
        String rationale = body.rationale() != null && !body.rationale().isBlank()
                ? body.rationale().trim()
                : "Decisión confirmada por operador";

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
            releaseBusIfIdle(previousBusId, assignedBusId);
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
            finalTripStatus = "REPROGRAMADO";
        } else if ("CANCELAR_VIAJE".equals(body.actionType())) {
            cancelTripAndReleaseInventory(targetTripId, previousBusId, actor, rationale);
            soldTickets = 0;
            parcelCount = 0;
            finalTripStatus = "CANCELADO";
        } else if ("CANCELAR_Y_REUBICAR".equals(body.actionType())) {
            RelocationOutcome outcome = relocateTripPayloadAndCancelSource(
                    targetTripId, previousBusId, originTerm, destTerm,
                    body.relocatedTripId(), parcelWeightKg, actor, rationale
            );
            assignedBusId = outcome.destBusId();
            newDeparture = outcome.destDepartureUtc();
            soldTickets = outcome.movedTickets();
            parcelCount = outcome.movedParcels();
            finalTripStatus = "CANCELADO";
        } else {
            jdbc.update("UPDATE trips SET version = version + 1 WHERE id = ?", targetTripId);
        }

        UUID decisionId = UUID.randomUUID();
        UUID relocatedTripId = "CANCELAR_Y_REUBICAR".equals(body.actionType()) ? body.relocatedTripId() : null;

        jdbc.update(
                """
                INSERT INTO contingency_decisions
                (id, simulation_id, initial_trip_id, affected_trip_id, action_type, previous_bus_id, assigned_bus_id,
                 relocated_trip_id, new_departure_utc, reassigned_tickets, reassigned_parcels, rationale, decided_by)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                decisionId, body.simulationId(), id, targetTripId, body.actionType(),
                previousBusId, assignedBusId, relocatedTripId, JdbcHelper.ts(newDeparture),
                soldTickets, parcelCount, rationale, actor
        );
        audit.record(auth, "contingencies", "CONFIRM_DECISION", "TRIP", targetTripId.toString(),
                "Contingencia " + body.actionType() + " aplicada; boletos=" + soldTickets + " encomiendas=" + parcelCount);

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("decisionId", decisionId);
        response.put("affectedTripId", targetTripId);
        response.put("tripStatus", finalTripStatus);
        response.put("actionType", body.actionType());
        response.put("assignedBusId", assignedBusId);
        response.put("relocatedTripId", relocatedTripId);
        response.put("newDepartureUtc", newDeparture != null ? newDeparture.toString() : depUtc.toString());
        response.put("reassignedTickets", soldTickets);
        response.put("reassignedParcels", parcelCount);
        response.put("newTripVersion", currentVersion + 1);
        return response;
    }

    private void cancelTripAndReleaseInventory(UUID tripId, UUID previousBusId, String actor, String rationale) {
        jdbc.update(
                "UPDATE trips SET status = 'CANCELADO', incident_notes = ?, version = version + 1 WHERE id = ?",
                TripOperationsSupport.truncateText(rationale, 495), tripId
        );
        jdbc.update(
                "UPDATE sales SET status = 'ANULADA', cancelled_by = ?, cancel_reason = ?, cancelled_at = CURRENT_TIMESTAMP WHERE trip_id = ? AND status = 'VIGENTE'",
                actor, TripOperationsSupport.truncateText(rationale, 295), tripId
        );
        jdbc.update(
                "UPDATE tickets SET status = 'ANULADO', active_seat_lock = NULL WHERE trip_id = ? AND status = 'EMITIDO'",
                tripId
        );
        jdbc.update(
                "UPDATE trip_seats SET status = 'DISPONIBLE', active_ticket_id = NULL WHERE trip_id = ? AND status = 'VENDIDO'",
                tripId
        );
        List<Map<String, Object>> openParcels = jdbc.queryForList(
                "SELECT id FROM parcels WHERE trip_id = ? AND status = 'RECIBIDA' FOR UPDATE",
                tripId
        );
        for (Map<String, Object> p : openParcels) {
            UUID parcelId = JdbcHelper.uuid(p.get("id"));
            jdbc.update("UPDATE parcels SET status = 'CANCELADA', updated_at = CURRENT_TIMESTAMP WHERE id = ?", parcelId);
            jdbc.update(
                    "INSERT INTO parcel_status_history (id, parcel_id, from_status, to_status, actor_username, notes) VALUES (?, ?, 'RECIBIDA', 'CANCELADA', ?, ?)",
                    UUID.randomUUID(), parcelId, actor, TripOperationsSupport.truncateText("Viaje cancelado: " + rationale, 295)
            );
        }
        releaseBusIfIdle(previousBusId, null);
    }

    private RelocationOutcome relocateTripPayloadAndCancelSource(
            UUID sourceTripId,
            UUID sourceBusId,
            String originTerm,
            String destTerm,
            UUID destTripId,
            BigDecimal sourceParcelWeightKg,
            String actor,
            String rationale
    ) {
        if (destTripId == null || destTripId.equals(sourceTripId)) {
            throw new IllegalArgumentException("relocatedTripId válido es obligatorio para CANCELAR_Y_REUBICAR.");
        }
        List<Map<String, Object>> destRows = jdbc.queryForList(
                """
                SELECT t.id, t.route_id, r.code AS route_code, t.bus_id, b.cargo_capacity_kg,
                       t.origin_terminal_code, t.destination_terminal_code, t.scheduled_departure_utc, t.status
                FROM trips t
                JOIN routes r ON r.id = t.route_id
                JOIN buses b ON b.id = t.bus_id
                WHERE t.id = ? FOR UPDATE
                """,
                destTripId
        );
        if (destRows.isEmpty()) {
            throw new NoSuchElementException("Viaje destino de reubicación no encontrado.");
        }
        Map<String, Object> dest = destRows.get(0);
        String destStatus = String.valueOf(dest.get("status"));
        if (!"PROGRAMADO".equals(destStatus) && !"REPROGRAMADO".equals(destStatus)) {
            throw new IllegalStateException("El viaje destino ya no está activo para recibir reubicaciones.");
        }
        if (!originTerm.equals(dest.get("origin_terminal_code")) || !destTerm.equals(dest.get("destination_terminal_code"))) {
            throw new IllegalStateException("El viaje destino no coincide en origen/destino (" + originTerm + " -> " + destTerm + ").");
        }
        UUID destRouteId = JdbcHelper.uuid(dest.get("route_id"));
        if (!ops.findActiveClosureDescriptions(destRouteId, destRouteId).isEmpty()) {
            throw new IllegalStateException("El corredor del viaje destino también presenta un cierre vial activo.");
        }

        List<Map<String, Object>> activeTickets = jdbc.queryForList(
                "SELECT id, sale_id, seat_number FROM tickets WHERE trip_id = ? AND status = 'EMITIDO' ORDER BY seat_number ASC FOR UPDATE",
                sourceTripId
        );
        List<Map<String, Object>> freeDestSeats = jdbc.queryForList(
                "SELECT seat_number FROM trip_seats WHERE trip_id = ? AND enabled = TRUE AND status = 'DISPONIBLE' ORDER BY seat_number ASC FOR UPDATE",
                destTripId
        );
        if (freeDestSeats.size() < activeTickets.size()) {
            throw new IllegalStateException("Asientos insuficientes en viaje destino (" + freeDestSeats.size() + " < " + activeTickets.size() + ").");
        }
        BigDecimal destFreeCargo = JdbcHelper.decimal(dest.get("cargo_capacity_kg")).subtract(ops.sumTripParcelWeight(destTripId));
        if (destFreeCargo.compareTo(sourceParcelWeightKg) < 0) {
            throw new IllegalStateException("Bodega insuficiente en viaje destino (" + destFreeCargo + " kg < " + sourceParcelWeightKg + " kg).");
        }

        List<Integer> availableSeatPool = new ArrayList<>();
        for (Map<String, Object> s : freeDestSeats) {
            availableSeatPool.add(((Number) s.get("seat_number")).intValue());
        }
        for (Map<String, Object> tk : activeTickets) {
            UUID ticketId = JdbcHelper.uuid(tk.get("id"));
            UUID saleId = JdbcHelper.uuid(tk.get("sale_id"));
            int origSeat = ((Number) tk.get("seat_number")).intValue();
            int targetSeat = availableSeatPool.contains(origSeat) ? origSeat : availableSeatPool.get(0);
            availableSeatPool.remove(Integer.valueOf(targetSeat));

            jdbc.update("UPDATE trip_seats SET status = 'DISPONIBLE', active_ticket_id = NULL WHERE trip_id = ? AND seat_number = ?", sourceTripId, origSeat);
            jdbc.update("UPDATE sales SET trip_id = ?, seat_number = ? WHERE id = ?", destTripId, targetSeat, saleId);
            jdbc.update("UPDATE tickets SET trip_id = ?, seat_number = ?, active_seat_lock = ? WHERE id = ?",
                    destTripId, targetSeat, destTripId + ":" + targetSeat, ticketId);
            jdbc.update("UPDATE trip_seats SET status = 'VENDIDO', active_ticket_id = ? WHERE trip_id = ? AND seat_number = ?",
                    ticketId, destTripId, targetSeat);
        }

        String destRouteCode = String.valueOf(dest.get("route_code"));
        List<Map<String, Object>> activeParcels = jdbc.queryForList(
                "SELECT id, status FROM parcels WHERE trip_id = ? AND status IN ('RECIBIDA', 'EN_TRANSPORTE') FOR UPDATE",
                sourceTripId
        );
        for (Map<String, Object> p : activeParcels) {
            UUID parcelId = JdbcHelper.uuid(p.get("id"));
            String pStatus = String.valueOf(p.get("status"));
            jdbc.update("UPDATE parcels SET trip_id = ?, route_id = ?, updated_at = CURRENT_TIMESTAMP WHERE id = ?",
                    destTripId, destRouteId, parcelId);
            jdbc.update(
                    "INSERT INTO parcel_status_history (id, parcel_id, from_status, to_status, actor_username, notes) VALUES (?, ?, ?, ?, ?, ?)",
                    UUID.randomUUID(), parcelId, pStatus, pStatus, actor,
                    TripOperationsSupport.truncateText("Reubicada por contingencia a " + destRouteCode, 295)
            );
        }

        jdbc.update("UPDATE trips SET status = 'CANCELADO', incident_notes = ?, version = version + 1 WHERE id = ?",
                TripOperationsSupport.truncateText("Cancelado con rescate a " + destRouteCode + ": " + rationale, 495), sourceTripId);
        jdbc.update("UPDATE trips SET version = version + 1 WHERE id = ?", destTripId);
        releaseBusIfIdle(sourceBusId, null);

        return new RelocationOutcome(
                JdbcHelper.uuid(dest.get("bus_id")),
                JdbcHelper.instant(dest.get("scheduled_departure_utc")),
                activeTickets.size(),
                activeParcels.size()
        );
    }

    private void releaseBusIfIdle(UUID previousBusId, UUID excludedBusId) {
        if (previousBusId == null || previousBusId.equals(excludedBusId)) {
            return;
        }
        Integer remainingTrips = jdbc.queryForObject(
                "SELECT COUNT(*) FROM trips WHERE bus_id = ? AND status IN ('PROGRAMADO', 'EN_CURSO', 'REPROGRAMADO')",
                Integer.class,
                previousBusId
        );
        if (remainingTrips == null || remainingTrips == 0) {
            jdbc.update("UPDATE buses SET status = 'DISPONIBLE' WHERE id = ? AND status = 'EN_SERVICIO'", previousBusId);
        }
    }

    private record RelocationOutcome(UUID destBusId, Instant destDepartureUtc, int movedTickets, int movedParcels) {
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
            @Pattern(regexp = "MANTENER_PLAN|ASIGNAR_BUS_RESERVA|REPROGRAMAR|CANCELAR_VIAJE|CANCELAR_Y_REUBICAR") String actionType,
            UUID reserveBusId,
            UUID relocatedTripId,
            String newDepartureUtc,
            String rationale
    ) {
    }
}
