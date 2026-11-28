package pe.edu.utp.innovaciontransporte.reports;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import pe.edu.utp.innovaciontransporte.common.JdbcHelper;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1")
public class ReportsController {

    private final JdbcTemplate jdbc;

    public ReportsController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping("/reports/operations")
    public Map<String, Object> operationsReport() {
        Map<String, Object> metrics = jdbc.queryForMap(
                """
                SELECT
                    (SELECT COALESCE(SUM(amount_pen), 0) FROM sales WHERE status = 'VIGENTE') AS ticket_rev,
                    (SELECT COALESCE(SUM(amount_pen), 0) FROM parcels) AS parcel_rev,
                    (SELECT COUNT(*) FROM tickets WHERE status = 'EMITIDO') AS valid_tickets,
                    (SELECT COUNT(*) FROM trip_seats WHERE enabled = TRUE) AS enabled_seats,
                    (SELECT COUNT(*) FROM trips) AS total_trips,
                    (SELECT COUNT(*) FROM trips WHERE actual_arrival_utc IS NOT NULL) AS actual_trips,
                    (SELECT COUNT(DISTINCT trip_id) FROM weather_observations WHERE data_status IN ('VIGENTE', 'DEMO') AND expires_at_utc > CURRENT_TIMESTAMP) AS weather_trips,
                    (SELECT COUNT(*) FROM parcels WHERE status = 'RECIBIDA') AS p_recibida,
                    (SELECT COUNT(*) FROM parcels WHERE status = 'EN_TRANSPORTE') AS p_transporte,
                    (SELECT COUNT(*) FROM parcels WHERE status = 'ENTREGADA') AS p_entregada
                """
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
                        "ENTREGADA", ((Number) metrics.get("p_entregada")).intValue()
                ))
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
}
