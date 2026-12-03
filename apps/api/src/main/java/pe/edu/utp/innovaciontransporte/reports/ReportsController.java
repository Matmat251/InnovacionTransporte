package pe.edu.utp.innovaciontransporte.reports;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import pe.edu.utp.innovaciontransporte.common.ExternalTelemetryService;
import pe.edu.utp.innovaciontransporte.common.JdbcHelper;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1")
public class ReportsController {

    private static final Instant MAX_UTC_BOUND = Instant.parse("2100-01-01T00:00:00Z");

    private final JdbcTemplate jdbc;
    private final ExternalTelemetryService telemetry;

    public ReportsController(JdbcTemplate jdbc, ExternalTelemetryService telemetry) {
        this.jdbc = jdbc;
        this.telemetry = telemetry;
    }

    @GetMapping("/reports/operations")
    public Map<String, Object> operationsReport(
            @RequestParam(required = false) String fromUtc,
            @RequestParam(required = false) String toUtc
    ) {
        Instant from = parseOptionalInstant(fromUtc, "fromUtc");
        Instant to = parseOptionalInstant(toUtc, "toUtc");
        if (from != null && to != null && to.isBefore(from)) {
            throw new IllegalArgumentException("toUtc debe ser igual o posterior a fromUtc.");
        }
        Timestamp fromTs = JdbcHelper.ts(from != null ? from : Instant.EPOCH);
        Timestamp toTs = JdbcHelper.ts(to != null ? to : MAX_UTC_BOUND);

        Map<String, Object> metrics = jdbc.queryForMap(
                """
                SELECT
                    (SELECT COALESCE(SUM(amount_pen), 0) FROM sales WHERE status = 'VIGENTE' AND created_at >= ? AND created_at <= ?) AS ticket_rev,
                    (SELECT COALESCE(SUM(amount_pen), 0) FROM parcels WHERE status <> 'CANCELADA' AND created_at >= ? AND created_at <= ?) AS parcel_rev,
                    (SELECT COUNT(*) FROM tickets WHERE status = 'EMITIDO' AND issued_at >= ? AND issued_at <= ?) AS valid_tickets,
                    (SELECT COUNT(*) FROM trip_seats ts JOIN trips t ON t.id = ts.trip_id WHERE ts.enabled = TRUE AND t.scheduled_departure_utc >= ? AND t.scheduled_departure_utc <= ?) AS enabled_seats,
                    (SELECT COUNT(*) FROM trips WHERE scheduled_departure_utc >= ? AND scheduled_departure_utc <= ?) AS total_trips,
                    (SELECT COUNT(*) FROM trips WHERE actual_arrival_utc IS NOT NULL AND scheduled_departure_utc >= ? AND scheduled_departure_utc <= ?) AS actual_trips,
                    (SELECT COUNT(DISTINCT trip_id) FROM weather_observations WHERE data_status IN ('VIGENTE', 'DEMO') AND expires_at_utc > CURRENT_TIMESTAMP AND fetched_at_utc >= ? AND fetched_at_utc <= ?) AS weather_trips,
                    (SELECT COUNT(*) FROM parcels WHERE status = 'RECIBIDA' AND created_at >= ? AND created_at <= ?) AS p_recibida,
                    (SELECT COUNT(*) FROM parcels WHERE status = 'EN_TRANSPORTE' AND created_at >= ? AND created_at <= ?) AS p_transporte,
                    (SELECT COUNT(*) FROM parcels WHERE status = 'ENTREGADA' AND created_at >= ? AND created_at <= ?) AS p_entregada,
                    (SELECT COUNT(*) FROM parcels WHERE status = 'CANCELADA' AND created_at >= ? AND created_at <= ?) AS p_cancelada
                """,
                fromTs, toTs,
                fromTs, toTs,
                fromTs, toTs,
                fromTs, toTs,
                fromTs, toTs,
                fromTs, toTs,
                fromTs, toTs,
                fromTs, toTs,
                fromTs, toTs,
                fromTs, toTs,
                fromTs, toTs
        );

        BigDecimal ticketRevenuePen = JdbcHelper.decimal(metrics.get("ticket_rev")).setScale(2, RoundingMode.HALF_UP);
        BigDecimal parcelRevenuePen = JdbcHelper.decimal(metrics.get("parcel_rev")).setScale(2, RoundingMode.HALF_UP);
        int sold = ((Number) metrics.get("valid_tickets")).intValue();
        int enabled = ((Number) metrics.get("enabled_seats")).intValue();
        double occupancyPct = enabled > 0
                ? BigDecimal.valueOf((sold * 100.0) / enabled).setScale(2, RoundingMode.HALF_UP).doubleValue()
                : 0.0;

        return Map.ofEntries(
                Map.entry("currency", "PEN"),
                Map.entry("fromUtc", from != null ? from.toString() : ""),
                Map.entry("toUtc", to != null ? to.toString() : ""),
                Map.entry("validTicketRevenuePen", ticketRevenuePen),
                Map.entry("parcelRevenuePen", parcelRevenuePen),
                Map.entry("totalRevenuePen", ticketRevenuePen.add(parcelRevenuePen).setScale(2, RoundingMode.HALF_UP)),
                Map.entry("validTicketsCount", sold),
                Map.entry("enabledSeatsCount", enabled),
                Map.entry("occupancyPct", occupancyPct),
                Map.entry("totalTrips", ((Number) metrics.get("total_trips")).intValue()),
                Map.entry("tripsWithValidWeather", ((Number) metrics.get("weather_trips")).intValue()),
                Map.entry("tripsWithActualTimes", ((Number) metrics.get("actual_trips")).intValue()),
                Map.entry("parcelsByStatus", Map.of(
                        "RECIBIDA", ((Number) metrics.get("p_recibida")).intValue(),
                        "EN_TRANSPORTE", ((Number) metrics.get("p_transporte")).intValue(),
                        "ENTREGADA", ((Number) metrics.get("p_entregada")).intValue(),
                        "CANCELADA", ((Number) metrics.get("p_cancelada")).intValue()
                ))
        );
    }

    @GetMapping("/reports/observability")
    public Map<String, Object> observabilityReport() {
        Map<String, Object> copilot = jdbc.queryForMap(
                """
                SELECT COUNT(*) AS total,
                       COALESCE(SUM(CASE WHEN status = 'CONECTADO' THEN 1 ELSE 0 END), 0) AS groq_connected,
                       COALESCE(SUM(CASE WHEN status <> 'CONECTADO' THEN 1 ELSE 0 END), 0) AS deterministic_fallback
                FROM copilot_advisories
                """
        );
        Map<String, Object> risk = jdbc.queryForMap(
                """
                SELECT COUNT(*) AS total,
                       COALESCE(SUM(CASE WHEN status = 'OK' THEN 1 ELSE 0 END), 0) AS ok_count,
                       COALESCE(SUM(CASE WHEN status <> 'OK' THEN 1 ELSE 0 END), 0) AS insufficient_count
                FROM risk_assessments
                """
        );

        return Map.of(
                "providers", telemetry.getTelemetryMetrics(),
                "copilotSummary", Map.of(
                        "total", ((Number) copilot.get("total")).intValue(),
                        "groqConnected", ((Number) copilot.get("groq_connected")).intValue(),
                        "deterministicFallback", ((Number) copilot.get("deterministic_fallback")).intValue()
                ),
                "riskSummary", Map.of(
                        "total", ((Number) risk.get("total")).intValue(),
                        "okCount", ((Number) risk.get("ok_count")).intValue(),
                        "insufficientCount", ((Number) risk.get("insufficient_count")).intValue()
                )
        );
    }

    @GetMapping("/reports/audit-logs")
    public Map<String, Object> listAuditLogs(@RequestParam(defaultValue = "50") int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        List<Map<String, Object>> items = jdbc.query(
                """
                SELECT id, correlation_id, actor_username, actor_role, module, action, resource_type, resource_id, summary, occurred_at
                FROM audit_events
                ORDER BY occurred_at DESC
                LIMIT ?
                """,
                (rs, i) -> Map.ofEntries(
                        Map.entry("id", JdbcHelper.uuid(rs.getString("id"))),
                        Map.entry("correlationId", rs.getString("correlation_id")),
                        Map.entry("actorUsername", rs.getString("actor_username")),
                        Map.entry("actorRole", rs.getString("actor_role")),
                        Map.entry("module", rs.getString("module")),
                        Map.entry("action", rs.getString("action")),
                        Map.entry("resourceType", rs.getString("resource_type")),
                        Map.entry("resourceId", rs.getString("resource_id")),
                        Map.entry("summary", rs.getString("summary")),
                        Map.entry("occurredAtUtc", JdbcHelper.instant(rs, "occurred_at").toString())
                ),
                safeLimit
        );
        return Map.of("items", items);
    }

    private static Instant parseOptionalInstant(String raw, String fieldName) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(raw.trim());
        } catch (Exception ex) {
            throw new IllegalArgumentException(fieldName + " debe ser fecha ISO-8601 UTC válida (ej. 2026-11-20T00:00:00Z).");
        }
    }
}
