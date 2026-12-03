package pe.edu.utp.innovaciontransporte.common;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.UUID;

/**
 * Consultas y utilidades compartidas entre clima, riesgo y contingencias de viaje.
 */
@Component
public class TripOperationsSupport {

    private final JdbcTemplate jdbc;

    public TripOperationsSupport(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Map<String, Object> requireTrip(UUID tripId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM trips WHERE id = ?", tripId);
        if (rows.isEmpty()) {
            throw new NoSuchElementException("Viaje no encontrado: " + tripId);
        }
        return rows.get(0);
    }

    public static boolean isTripReadOnly(Map<String, Object> trip) {
        if (trip == null) {
            return false;
        }
        String status = String.valueOf(trip.get("status"));
        return "COMPLETADO".equals(status) || "CANCELADO".equals(status);
    }

    public Map<String, Object> requireTripMutable(UUID tripId) {
        Map<String, Object> trip = requireTrip(tripId);
        if (isTripReadOnly(trip)) {
            throw new IllegalStateException(
                    "El viaje histórico está en estado " + trip.get("status")
                            + " (solo lectura auditada) y no admite modificaciones ni nuevos pronósticos."
            );
        }
        return trip;
    }

    public List<Map<String, Object>> loadLatestWeather(UUID tripId) {
        return jdbc.query(
                """
                SELECT rs.id AS segment_id, rs.sequence_order, rs.name AS segment_name, rs.checkpoint_name,
                       wo.source, wo.latitude, wo.longitude, wo.valid_at_utc, wo.fetched_at_utc, wo.expires_at_utc,
                       wo.precipitation_mm, wo.precipitation_prob_pct, wo.temperature_c, wo.wind_kmh, wo.visibility_m, wo.weather_code, wo.units, wo.data_status
                FROM route_segments rs
                LEFT JOIN weather_observations wo ON wo.segment_id = rs.id
                   AND wo.trip_id = ?
                   AND wo.fetched_at_utc = (
                       SELECT MAX(w2.fetched_at_utc) FROM weather_observations w2 WHERE w2.trip_id = ? AND w2.segment_id = rs.id
                   )
                WHERE rs.route_id = (SELECT route_id FROM trips WHERE id = ?)
                ORDER BY rs.sequence_order
                """,
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("segmentId", JdbcHelper.uuid(rs.getString("segment_id")));
                    m.put("sequenceOrder", rs.getInt("sequence_order"));
                    m.put("segmentName", rs.getString("segment_name"));
                    m.put("checkpointName", rs.getString("checkpoint_name"));
                    String dataStatus = rs.getString("data_status");
                    if (dataStatus == null) {
                        m.put("dataStatus", "INFORMACION_INSUFICIENTE");
                        m.put("source", "SIN_CONSULTA");
                        m.put("units", "mm, %, C, km/h, m");
                    } else {
                        String source = rs.getString("source");
                        Instant expires = JdbcHelper.instant(rs, "expires_at_utc");
                        boolean expired = !"OPEN_METEO_ARCHIVE".equals(source) && expires != null && expires.isBefore(Instant.now());
                        m.put("dataStatus", expired ? "VENCIDO" : dataStatus);
                        m.put("source", source);
                        m.put("latitude", rs.getBigDecimal("latitude"));
                        m.put("longitude", rs.getBigDecimal("longitude"));
                        m.put("validAtUtc", JdbcHelper.instant(rs, "valid_at_utc").toString());
                        m.put("fetchedAtUtc", JdbcHelper.instant(rs, "fetched_at_utc").toString());
                        m.put("expiresAtUtc", expires != null ? expires.toString() : "");
                        m.put("precipitationMm", rs.getObject("precipitation_mm"));
                        m.put("precipitationProbPct", rs.getObject("precipitation_prob_pct"));
                        m.put("temperatureC", rs.getObject("temperature_c"));
                        m.put("windKmh", rs.getObject("wind_kmh"));
                        m.put("visibilityMeters", rs.getObject("visibility_m"));
                        m.put("weatherCode", rs.getObject("weather_code"));
                        m.put("units", rs.getString("units"));
                    }
                    return m;
                },
                tripId, tripId, tripId
        );
    }

    public List<Map<String, Object>> loadFreshWeather(UUID tripId) {
        List<Map<String, Object>> latest = loadLatestWeather(tripId);
        boolean allFresh = !latest.isEmpty() && latest.stream()
                .allMatch(row -> "VIGENTE".equals(row.get("dataStatus")) || "DEMO".equals(row.get("dataStatus")));
        return allFresh ? latest : List.of();
    }

    public String resolveWeatherOverallStatus(List<Map<String, Object>> segments) {
        if (segments.isEmpty()) {
            return "INFORMACION_INSUFICIENTE";
        }
        boolean hasDemo = false;
        for (Map<String, Object> seg : segments) {
            String st = String.valueOf(seg.get("dataStatus"));
            if ("INFORMACION_INSUFICIENTE".equals(st) || "VENCIDO".equals(st)) {
                return st;
            }
            if ("DEMO".equals(st)) {
                hasDemo = true;
            }
        }
        return hasDemo ? "DEMO" : "VIGENTE";
    }

    public Map<String, Object> summarizeWeather(List<Map<String, Object>> segments) {
        List<Map<String, Object>> valid = segments.stream()
                .filter(s -> "VIGENTE".equals(s.get("dataStatus")) || "DEMO".equals(s.get("dataStatus")))
                .filter(s -> s.get("precipitationMm") != null)
                .toList();
        if (valid.isEmpty() || segments.isEmpty()) {
            return null;
        }
        double maxPrecip = valid.stream().mapToDouble(s -> ((Number) s.get("precipitationMm")).doubleValue()).max().orElse(0.0);
        double maxProb = valid.stream().mapToDouble(s -> ((Number) s.get("precipitationProbPct")).doubleValue()).max().orElse(0.0);
        double minTemp = valid.stream().mapToDouble(s -> ((Number) s.get("temperatureC")).doubleValue()).min().orElse(10.0);
        double maxWind = valid.stream().mapToDouble(s -> ((Number) s.get("windKmh")).doubleValue()).max().orElse(10.0);
        double minVis = valid.stream().mapToDouble(s -> ((Number) s.get("visibilityMeters")).doubleValue()).min().orElse(10000.0);
        int worstCode = valid.stream().mapToInt(s -> ((Number) s.get("weatherCode")).intValue()).max().orElse(0);
        double coverage = BigDecimal.valueOf(valid.size() / (double) segments.size()).setScale(2, RoundingMode.HALF_UP).doubleValue();

        return Map.of(
                "maxPrecipitationMm", maxPrecip,
                "maxPrecipitationProbabilityPct", maxProb,
                "minTemperatureC", minTemp,
                "maxWindKmh", maxWind,
                "minVisibilityMeters", minVis,
                "worstWeatherCode", worstCode,
                "coverageRatio", coverage
        );
    }

    public int countActiveTickets(UUID tripId) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM tickets WHERE trip_id = ? AND status = 'EMITIDO'", Integer.class, tripId);
        return n != null ? n : 0;
    }

    public int maxActiveSeatNumber(UUID tripId) {
        Integer n = jdbc.queryForObject("SELECT COALESCE(MAX(seat_number), 0) FROM tickets WHERE trip_id = ? AND status = 'EMITIDO'", Integer.class, tripId);
        return n != null ? n : 0;
    }

    public int countTripParcels(UUID tripId) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM parcels WHERE trip_id = ? AND status <> 'CANCELADA'", Integer.class, tripId);
        return n != null ? n : 0;
    }

    public BigDecimal sumTripParcelWeight(UUID tripId) {
        return JdbcHelper.decimal(jdbc.queryForObject("SELECT COALESCE(SUM(weight_kg), 0) FROM parcels WHERE trip_id = ? AND status <> 'CANCELADA'", BigDecimal.class, tripId));
    }

    public List<String> findActiveClosureDescriptions(UUID routeA, UUID routeB) {
        return jdbc.queryForList(
                """
                SELECT rs.checkpoint_name || ' (' || ra.source_name || ')'
                FROM road_alerts ra
                JOIN route_segments rs ON rs.id = ra.segment_id
                WHERE ra.active = TRUE
                  AND ra.status = 'CERRADO'
                  AND ra.valid_until_utc > CURRENT_TIMESTAMP
                  AND (rs.route_id = ? OR rs.route_id = ?)
                """,
                String.class,
                routeA, routeB
        );
    }

    public String findLatestRiskLevel(UUID tripId) {
        List<String> list = jdbc.queryForList(
                "SELECT risk_level FROM risk_assessments WHERE trip_id = ? ORDER BY evaluated_at_utc DESC LIMIT 1",
                String.class,
                tripId
        );
        return list.isEmpty() ? "INFORMACION_INSUFICIENTE" : list.get(0);
    }

    public boolean hasBusScheduleOverlap(UUID busId, UUID excludingTripId, Instant depUtc, Instant arrUtc) {
        Instant winStart = depUtc.minus(60, ChronoUnit.MINUTES);
        Instant winEnd = arrUtc.plus(60, ChronoUnit.MINUTES);
        Integer conflicts = jdbc.queryForObject(
                """
                SELECT COUNT(*) FROM trips
                WHERE bus_id = ? AND id <> ? AND status IN ('PROGRAMADO', 'EN_CURSO', 'REPROGRAMADO')
                  AND scheduled_departure_utc < ? AND scheduled_arrival_utc > ?
                """,
                Integer.class,
                busId, excludingTripId, JdbcHelper.ts(winEnd), JdbcHelper.ts(winStart)
        );
        return conflicts != null && conflicts > 0;
    }

    public static String truncateText(String raw, int maxLen) {
        if (raw == null) {
            return "";
        }
        return raw.length() > maxLen ? raw.substring(0, maxLen) : raw;
    }
}
