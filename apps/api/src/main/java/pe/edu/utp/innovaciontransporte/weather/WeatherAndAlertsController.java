package pe.edu.utp.innovaciontransporte.weather;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import pe.edu.utp.innovaciontransporte.common.AuditService;
import pe.edu.utp.innovaciontransporte.common.ExternalTelemetryService;
import pe.edu.utp.innovaciontransporte.common.JdbcHelper;
import pe.edu.utp.innovaciontransporte.common.TripOperationsSupport;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1")
public class WeatherAndAlertsController {

    private static final String SENAMHI_REF_URL = ExternalTelemetryService.SENAMHI_REF_URL;

    private final JdbcTemplate jdbc;
    private final AuditService audit;
    private final ObjectMapper objectMapper;
    private final ExternalTelemetryService telemetry;
    private final TransactionTemplate txTemplate;
    private final TripOperationsSupport ops;
    private final int cacheTtlMinutes;

    public WeatherAndAlertsController(
            JdbcTemplate jdbc,
            AuditService audit,
            ObjectMapper objectMapper,
            ExternalTelemetryService telemetry,
            TransactionTemplate txTemplate,
            TripOperationsSupport ops,
            @Value("${app.open-meteo-cache-ttl-minutes:30}") int cacheTtlMinutes
    ) {
        this.jdbc = jdbc;
        this.audit = audit;
        this.objectMapper = objectMapper;
        this.telemetry = telemetry;
        this.txTemplate = txTemplate;
        this.ops = ops;
        this.cacheTtlMinutes = cacheTtlMinutes;
    }

    @GetMapping("/trips/{id}/weather")
    public Map<String, Object> getTripWeather(@PathVariable UUID id) {
        Map<String, Object> trip = ops.requireTrip(id);
        List<Map<String, Object>> segments = ops.loadLatestWeather(id);
        return Map.of(
                "tripId", id,
                "routeId", JdbcHelper.uuid(trip.get("route_id")),
                "overallStatus", ops.resolveWeatherOverallStatus(segments),
                "senamhiPreventiveUrl", SENAMHI_REF_URL,
                "fromCache", true,
                "observations", segments
        );
    }

    @PostMapping("/trips/{id}/weather-refreshes")
    public Map<String, Object> refreshTripWeather(
            @PathVariable UUID id,
            @RequestParam(defaultValue = "false") boolean force,
            Authentication auth
    ) {
        Map<String, Object> trip = ops.requireTripMutable(id);
        Instant depUtc = JdbcHelper.instant(trip.get("scheduled_departure_utc"));
        Instant now = Instant.now();
        if (depUtc.isBefore(now.minus(6, ChronoUnit.HOURS))) {
            throw new IllegalStateException(
                    "No es viable recalcular pronóstico sobre una salida ya transcurrida (anterior a -6h)."
            );
        }
        if (!force) {
            List<Map<String, Object>> cached = ops.loadFreshWeather(id);
            if (!cached.isEmpty()) {
                return Map.of(
                        "tripId", id,
                        "overallStatus", ops.resolveWeatherOverallStatus(cached),
                        "senamhiPreventiveUrl", SENAMHI_REF_URL,
                        "fromCache", true,
                        "observations", cached
                );
            }
        }

        UUID routeId = JdbcHelper.uuid(trip.get("route_id"));
        List<Map<String, Object>> segments = jdbc.queryForList(
                "SELECT id, sequence_order, name, checkpoint_name, latitude, longitude, estimated_offset_minutes FROM route_segments WHERE route_id = ? ORDER BY sequence_order",
                routeId
        );

        Instant expires = now.plus(cacheTtlMinutes, ChronoUnit.MINUTES);
        boolean outOfHorizon = depUtc.isAfter(now.plus(16, ChronoUnit.DAYS));
        boolean anyMissing = outOfHorizon;
        List<PendingWeatherWrite> writes = new ArrayList<>();

        for (Map<String, Object> seg : segments) {
            UUID segmentId = JdbcHelper.uuid(seg.get("id"));
            BigDecimal lat = JdbcHelper.decimal(seg.get("latitude"));
            BigDecimal lon = JdbcHelper.decimal(seg.get("longitude"));
            int offsetMin = ((Number) seg.get("estimated_offset_minutes")).intValue();
            Instant validAt = depUtc.plus(offsetMin, ChronoUnit.MINUTES);

            if (outOfHorizon) {
                writes.add(PendingWeatherWrite.missing(segmentId, lat, lon, validAt));
                continue;
            }

            try {
                JsonNode hourly = telemetry.fetchOpenMeteo(lat, lon).path("hourly");
                int idx = findNearestHourIndex(hourly.path("time"), validAt);
                if (idx < 0) {
                    anyMissing = true;
                    writes.add(PendingWeatherWrite.missing(segmentId, lat, lon, validAt));
                } else {
                    writes.add(new PendingWeatherWrite(
                            segmentId, lat, lon, validAt, true,
                            hourly.path("precipitation").path(idx).asDouble(0.0),
                            hourly.path("precipitation_probability").path(idx).asInt(0),
                            hourly.path("temperature_2m").path(idx).asDouble(10.0),
                            hourly.path("wind_speed_10m").path(idx).asDouble(10.0),
                            hourly.path("visibility").path(idx).asInt(10000),
                            hourly.path("weather_code").path(idx).asInt(0)
                    ));
                }
            } catch (Exception ex) {
                anyMissing = true;
                writes.add(PendingWeatherWrite.missing(segmentId, lat, lon, validAt));
            }
        }

        final boolean missingFlag = anyMissing;
        txTemplate.executeWithoutResult(status -> {
            for (PendingWeatherWrite w : writes) {
                if (!w.valid()) {
                    insertMissingWeather(id, w.segmentId(), w.lat(), w.lon(), w.validAt(), now, expires);
                } else {
                    jdbc.update(
                            """
                            INSERT INTO weather_observations
                            (id, trip_id, segment_id, source, latitude, longitude, valid_at_utc, fetched_at_utc, expires_at_utc,
                             precipitation_mm, precipitation_prob_pct, temperature_c, wind_kmh, visibility_m, weather_code, units, data_status)
                            VALUES (?, ?, ?, 'OPEN_METEO', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'mm, %, C, km/h, m', 'VIGENTE')
                            """,
                            UUID.randomUUID(), id, w.segmentId(), w.lat(), w.lon(),
                            JdbcHelper.ts(w.validAt()), JdbcHelper.ts(now), JdbcHelper.ts(expires),
                            w.precipitationMm(), w.precipitationProbPct(), w.temperatureC(),
                            w.windKmh(), w.visibilityMeters(), w.weatherCode()
                    );
                }
            }
            audit.record(auth, "weather", "REFRESH_WEATHER", "TRIP", id.toString(),
                    missingFlag ? "Refresco climático parcial o no disponible (INFORMACION_INSUFICIENTE)" : "Pronóstico Open-Meteo actualizado");
        });

        List<Map<String, Object>> latest = ops.loadLatestWeather(id);
        return Map.of(
                "tripId", id,
                "overallStatus", ops.resolveWeatherOverallStatus(latest),
                "senamhiPreventiveUrl", SENAMHI_REF_URL,
                "fromCache", false,
                "observations", latest
        );
    }

    @GetMapping("/road-alerts")
    public Map<String, Object> listRoadAlerts(
            @RequestParam(required = false) UUID routeId,
            @RequestParam(required = false) String asOfUtc
    ) {
        String routeFilter = routeId != null ? routeId.toString() : "";
        org.springframework.jdbc.core.RowMapper<Map<String, Object>> mapper = (rs, i) -> Map.ofEntries(
                Map.entry("id", JdbcHelper.uuid(rs.getString("id"))),
                Map.entry("segmentId", JdbcHelper.uuid(rs.getString("segment_id"))),
                Map.entry("routeId", JdbcHelper.uuid(rs.getString("route_id"))),
                Map.entry("routeCode", rs.getString("route_code")),
                Map.entry("segmentName", rs.getString("segment_name")),
                Map.entry("checkpointName", rs.getString("checkpoint_name")),
                Map.entry("sourceName", rs.getString("source_name")),
                Map.entry("referenceUrl", rs.getString("reference_url") != null ? rs.getString("reference_url") : ""),
                Map.entry("status", rs.getString("status")),
                Map.entry("originType", rs.getString("origin_type")),
                Map.entry("description", rs.getString("description") != null ? rs.getString("description") : ""),
                Map.entry("checkedAtUtc", JdbcHelper.instant(rs, "checked_at_utc").toString()),
                Map.entry("validUntilUtc", JdbcHelper.instant(rs, "valid_until_utc").toString()),
                Map.entry("active", rs.getBoolean("active")),
                Map.entry("createdBy", rs.getString("created_by"))
        );

        List<Map<String, Object>> items;
        if (asOfUtc != null && !asOfUtc.isBlank()) {
            Instant asOf = Instant.parse(asOfUtc.trim());
            items = jdbc.query(
                    """
                    SELECT ra.id, ra.segment_id, rs.route_id, r.code AS route_code, rs.name AS segment_name, rs.checkpoint_name,
                           ra.source_name, ra.reference_url, ra.status, ra.origin_type, ra.description,
                           ra.checked_at_utc, ra.valid_until_utc, ra.active, ra.created_by
                    FROM road_alerts ra
                    JOIN route_segments rs ON rs.id = ra.segment_id
                    JOIN routes r ON r.id = rs.route_id
                    WHERE ra.checked_at_utc <= ? AND ra.valid_until_utc >= ?
                      AND (? = '' OR CAST(rs.route_id AS VARCHAR) = ?)
                    ORDER BY ra.checked_at_utc DESC
                    """,
                    mapper,
                    JdbcHelper.ts(asOf), JdbcHelper.ts(asOf), routeFilter, routeFilter
            );
        } else {
            items = jdbc.query(
                    """
                    SELECT ra.id, ra.segment_id, rs.route_id, r.code AS route_code, rs.name AS segment_name, rs.checkpoint_name,
                           ra.source_name, ra.reference_url, ra.status, ra.origin_type, ra.description,
                           ra.checked_at_utc, ra.valid_until_utc, ra.active, ra.created_by
                    FROM road_alerts ra
                    JOIN route_segments rs ON rs.id = ra.segment_id
                    JOIN routes r ON r.id = rs.route_id
                    WHERE ra.active = TRUE AND ra.valid_until_utc > CURRENT_TIMESTAMP
                      AND (? = '' OR CAST(rs.route_id AS VARCHAR) = ?)
                    ORDER BY ra.checked_at_utc DESC
                    """,
                    mapper,
                    routeFilter, routeFilter
            );
        }
        return Map.of("items", items);
    }

    @PostMapping("/road-alerts")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    public Map<String, Object> createRoadAlert(@Valid @RequestBody CreateRoadAlertRequest body, Authentication auth) {
        Integer segCount = jdbc.queryForObject("SELECT COUNT(*) FROM route_segments WHERE id = ?", Integer.class, body.segmentId());
        if (segCount == null || segCount == 0) {
            throw new NoSuchElementException("Tramo no encontrado: " + body.segmentId());
        }
        UUID id = UUID.randomUUID();
        Instant validUntil = Instant.parse(body.validUntilUtc());
        String actor = auth != null ? auth.getName() : "sistema";
        int clearedPreviousAlerts = 0;
        if ("DESPEJADO".equals(body.status())) {
            clearedPreviousAlerts = jdbc.update(
                    "UPDATE road_alerts SET active = FALSE WHERE segment_id = ? AND active = TRUE",
                    body.segmentId()
            );
        }
        String normalizedDesc = (body.description() == null || body.description().isBlank())
                ? ("DESPEJADO".equals(body.status()) ? "Tramo reportado despejado por operador" : "Registro manual de alerta vial")
                : body.description().trim();

        jdbc.update(
                """
                INSERT INTO road_alerts (id, segment_id, source_name, reference_url, status, origin_type, description, valid_until_utc, active, created_by)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, TRUE, ?)
                """,
                id, body.segmentId(), body.sourceName().trim(), body.referenceUrl(),
                body.status(), body.originType(), normalizedDesc, JdbcHelper.ts(validUntil), actor
        );
        audit.record(auth, "weather", "CREATE_ROAD_ALERT", "ROAD_ALERT", id.toString(),
                "Alerta vial " + body.status() + " (" + body.originType() + ") fuente " + body.sourceName()
                        + (clearedPreviousAlerts > 0 ? " · cerradas_previas=" + clearedPreviousAlerts : ""));
        return Map.of(
                "id", id,
                "segmentId", body.segmentId(),
                "sourceName", body.sourceName().trim(),
                "status", body.status(),
                "originType", body.originType(),
                "clearedPreviousAlerts", clearedPreviousAlerts,
                "validUntilUtc", validUntil.toString()
        );
    }

    @PostMapping("/trips/{id}/official-sources-sync")
    public Map<String, Object> syncOfficialSources(@PathVariable UUID id, Authentication auth) {
        Map<String, Object> trip = ops.requireTripMutable(id);
        UUID routeId = JdbcHelper.uuid(trip.get("route_id"));
        List<Map<String, Object>> segments = jdbc.queryForList(
                "SELECT id, checkpoint_name, latitude, longitude FROM route_segments WHERE route_id = ? ORDER BY sequence_order",
                routeId
        );

        String actor = auth != null ? auth.getName() : "sistema";
        Instant now = Instant.now();
        Instant validUntil = now.plus(12, ChronoUnit.HOURS);
        List<PendingAlertWrite> pendingAlerts = new ArrayList<>();

        String senamhiStatus = "INFORMACION_INSUFICIENTE";
        int senamhiTotalStations = 0;
        List<Map<String, Object>> senamhiMatched = new ArrayList<>();
        try {
            JsonNode features = telemetry.fetchSenamhiWfs().path("features");
            if (features.isArray() && !features.isEmpty()) {
                senamhiTotalStations = features.size();
                senamhiStatus = "CONECTADO";
                collectSenamhiMatches(segments, features, senamhiMatched, pendingAlerts);
            }
        } catch (Exception ex) {
            senamhiStatus = "NO_DISPONIBLE";
        }

        String mtcStatus = "INFORMACION_INSUFICIENTE";
        String mtcActiveConcession = "";
        int mtcVerifiedAltSegmentsCount = 0;
        try {
            for (JsonNode feat : telemetry.fetchMtcConcessions().path("features")) {
                String fid = feat.path("properties").path("id").asText("");
                if (fid.contains("iirsa-centro") || fid.contains("la-oroya-huancayo")) {
                    mtcActiveConcession = fid;
                    break;
                }
            }
            for (JsonNode feat : telemetry.fetchMtcAltRoutes().path("features")) {
                String aid = feat.path("properties").path("id").asText("");
                if (aid.startsWith("carretera-central-") || aid.contains("pe-24")) {
                    mtcVerifiedAltSegmentsCount++;
                }
            }
            if (!mtcActiveConcession.isBlank() || mtcVerifiedAltSegmentsCount > 0) {
                mtcStatus = "CONECTADO";
            }
        } catch (Exception ex) {
            mtcStatus = "NO_DISPONIBLE";
        }

        String sutranApiStatus = syncSutranAlerts(segments, pendingAlerts);

        final String finalSenStatus = senamhiStatus;
        final int finalStations = senamhiTotalStations;
        final String finalMtcStatus = mtcStatus;
        final String finalSutranStatus = sutranApiStatus;
        final int[] insertedCount = {0};

        txTemplate.executeWithoutResult(status -> {
            for (PendingAlertWrite p : pendingAlerts) {
                insertedCount[0] += insertOfficialAlertIfAbsent(
                        p.segmentId(), p.sourceName(), p.referenceUrl(), p.status(), p.description(), validUntil, actor
                );
            }
            audit.record(auth, "weather", "SYNC_OFFICIAL_SOURCES", "TRIP", id.toString(),
                    "SENAMHI=" + finalSenStatus + " (" + finalStations + "), MTC=" + finalMtcStatus
                            + ", SUTRAN=" + finalSutranStatus + ", alertas=" + insertedCount[0]);
        });

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("tripId", id);
        response.put("syncedAtUtc", now.toString());
        response.put("senamhiStatus", senamhiStatus);
        response.put("senamhiTotalCorridorStations", senamhiTotalStations);
        response.put("senamhiMatchedStations", senamhiMatched);
        response.put("mtcStatus", mtcStatus);
        response.put("mtcActiveConcession", mtcActiveConcession);
        response.put("mtcVerifiedAltSegmentsCount", mtcVerifiedAltSegmentsCount);
        response.put("sutranApiStatus", sutranApiStatus);
        response.put("generatedAlertsCount", insertedCount[0]);
        return response;
    }

    private void collectSenamhiMatches(
            List<Map<String, Object>> segments,
            JsonNode features,
            List<Map<String, Object>> senamhiMatched,
            List<PendingAlertWrite> pendingAlerts
    ) {
        for (Map<String, Object> seg : segments) {
            UUID segId = JdbcHelper.uuid(seg.get("id"));
            double segLat = JdbcHelper.decimal(seg.get("latitude")).doubleValue();
            double segLon = JdbcHelper.decimal(seg.get("longitude")).doubleValue();
            JsonNode bestFeature = null;
            double bestDistKm = Double.MAX_VALUE;
            for (JsonNode feat : features) {
                JsonNode props = feat.path("properties");
                JsonNode coords = feat.path("geometry").path("coordinates");
                double stLat = props.hasNonNull("latitud") ? props.path("latitud").asDouble() : coords.path(1).asDouble(0.0);
                double stLon = props.hasNonNull("longitud") ? props.path("longitud").asDouble() : coords.path(0).asDouble(0.0);
                if (stLat == 0.0 && stLon == 0.0) {
                    continue;
                }
                double d = haversineKm(segLat, segLon, stLat, stLon);
                if (d < bestDistKm) {
                    bestDistKm = d;
                    bestFeature = feat;
                }
            }
            if (bestFeature == null) {
                continue;
            }
            JsonNode p = bestFeature.path("properties");
            String stCode = p.path("codigo").asText("");
            String stName = p.path("estacion").asText("");
            int alt = p.path("altitud").asInt(0);
            double precip = p.path("precipitacion").asDouble(0.0);
            double normal = p.path("normal").asDouble(0.0);
            double anomaly = p.path("anomalia").asDouble(0.0);

            Map<String, Object> match = new LinkedHashMap<>();
            match.put("segmentId", segId);
            match.put("checkpointName", String.valueOf(seg.get("checkpoint_name")));
            match.put("stationCode", stCode);
            match.put("stationName", stName);
            match.put("department", p.path("departamento").asText(""));
            match.put("province", p.path("provincia").asText(""));
            match.put("altitudeMeters", alt);
            match.put("distanceKm", BigDecimal.valueOf(bestDistKm).setScale(1, RoundingMode.HALF_UP).doubleValue());
            match.put("precipitationMm", precip);
            match.put("normalMm", normal);
            match.put("anomalyPct", anomaly);
            senamhiMatched.add(match);

            // Exige estación cercana (<=10 km), umbral absoluto (>=15 mm decadal) Y anomalía relativa (+50%)
            if (bestDistKm <= 10.0 && anomaly >= 50.0 && precip >= 15.0) {
                String desc = String.format(Locale.US,
                        "Contexto climatológico decadal SENAMHI %s (%s, %d msnm, %.1f km): %.1f mm vs normal %.1f mm (%+.1f%%)",
                        stName, stCode, alt, bestDistKm, precip, normal, anomaly);
                pendingAlerts.add(new PendingAlertWrite(segId, "SENAMHI_WFS", SENAMHI_REF_URL, "TRANSITO_RESTRINGIDO", desc));
            }
        }
    }

    private String syncSutranAlerts(List<Map<String, Object>> segments, List<PendingAlertWrite> pendingAlerts) {
        try {
            ResponseEntity<String> sutranRes = telemetry.fetchSutranAlertsRaw();
            int code = sutranRes.getStatusCode().value();
            String sBody = sutranRes.getBody();
            if (code == 202) {
                return "PROTEGIDO_WAF_202";
            }
            if (code != 200 || sBody == null || sBody.isBlank()) {
                return "NO_DISPONIBLE";
            }
            JsonNode root = objectMapper.readTree(sBody);
            JsonNode alerts = root.isArray() ? root : root.path("data");
            if (!alerts.isArray()) {
                return "NO_DISPONIBLE";
            }
            for (JsonNode alert : alerts) {
                if (alert.path("vencida").asBoolean(false) || alert.path("aunNoVigente").asBoolean(false)) {
                    continue;
                }
                double aLat = alert.path("lat").asDouble(0.0);
                double aLng = alert.path("lng").asDouble(0.0);
                if (aLat == 0.0 && aLng == 0.0) {
                    continue;
                }
                for (Map<String, Object> seg : segments) {
                    double segLat = JdbcHelper.decimal(seg.get("latitude")).doubleValue();
                    double segLon = JdbcHelper.decimal(seg.get("longitude")).doubleValue();
                    if (haversineKm(segLat, segLon, aLat, aLng) <= 15.0) {
                        String estadoVia = alert.path("estadoVia").asText("").toUpperCase(Locale.ROOT);
                        String mappedStatus = estadoVia.contains("INTERRUMP") ? "CERRADO"
                                : (estadoVia.contains("RESTRING") ? "TRANSITO_RESTRINGIDO" : null);
                        if (mappedStatus != null) {
                            UUID segId = JdbcHelper.uuid(seg.get("id"));
                            String codigo = ExternalTelemetryService.sanitizeExternalText(alert.path("codigo").asText(""), 32);
                            String titulo = ExternalTelemetryService.sanitizeExternalText(
                                    alert.path("titulo").asText(alert.path("motivo").asText("Evento vial SUTRAN")), 240);
                            String via = ExternalTelemetryService.sanitizeExternalText(alert.path("viaCodigo").asText("PE-22"), 20);
                            if (via.isBlank()) {
                                via = "PE-22";
                            }
                            String msg = (codigo.isBlank() ? "" : "[" + codigo + "] ") + via + " — " + titulo;
                            pendingAlerts.add(new PendingAlertWrite(segId, "SUTRAN_API", "https://alertasviales.dev.sutran.gob.pe/", mappedStatus, msg));
                        }
                        break;
                    }
                }
            }
            return "CONECTADO";
        } catch (Exception ex) {
            return "NO_DISPONIBLE";
        }
    }

    private void insertMissingWeather(UUID tripId, UUID segmentId, BigDecimal lat, BigDecimal lon, Instant validAt, Instant now, Instant expires) {
        jdbc.update(
                """
                INSERT INTO weather_observations
                (id, trip_id, segment_id, source, latitude, longitude, valid_at_utc, fetched_at_utc, expires_at_utc, units, data_status)
                VALUES (?, ?, ?, 'OPEN_METEO_FALLBACK', ?, ?, ?, ?, ?, 'mm, %, C, km/h, m', 'INFORMACION_INSUFICIENTE')
                """,
                UUID.randomUUID(), tripId, segmentId, lat, lon,
                JdbcHelper.ts(validAt), JdbcHelper.ts(now), JdbcHelper.ts(expires)
        );
    }

    private int insertOfficialAlertIfAbsent(
            UUID segmentId,
            String sourceName,
            String referenceUrl,
            String status,
            String description,
            Instant validUntil,
            String actor
    ) {
        Integer existing = jdbc.queryForObject(
                "SELECT COUNT(*) FROM road_alerts WHERE segment_id = ? AND source_name = ? AND active = TRUE AND valid_until_utc > CURRENT_TIMESTAMP",
                Integer.class,
                segmentId, sourceName
        );
        if (existing != null && existing > 0) {
            return 0;
        }
        String safeDesc = TripOperationsSupport.truncateText(description, 395);
        jdbc.update(
                """
                INSERT INTO road_alerts (id, segment_id, source_name, reference_url, status, origin_type, description, valid_until_utc, active, created_by)
                VALUES (?, ?, ?, ?, ?, 'OFICIAL_MANUAL', ?, ?, TRUE, ?)
                """,
                UUID.randomUUID(), segmentId, sourceName, referenceUrl, status, safeDesc, JdbcHelper.ts(validUntil), actor
        );
        return 1;
    }

    private static int findNearestHourIndex(JsonNode timesNode, Instant target) {
        if (!timesNode.isArray() || timesNode.isEmpty()) {
            return -1;
        }
        int bestIdx = 0;
        long bestDiff = Long.MAX_VALUE;
        for (int i = 0; i < timesNode.size(); i++) {
            String raw = timesNode.get(i).asText();
            Instant t = raw.endsWith("Z") ? Instant.parse(raw) : Instant.parse(raw + ":00Z");
            long diff = Math.abs(Duration.between(t, target).toMinutes());
            if (diff < bestDiff) {
                bestDiff = diff;
                bestIdx = i;
            }
        }
        return bestDiff <= 90 ? bestIdx : -1;
    }

    private static double haversineKm(double lat1, double lon1, double lat2, double lon2) {
        double r = 6371.0;
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        return r * 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
    }

    private record PendingWeatherWrite(
            UUID segmentId,
            BigDecimal lat,
            BigDecimal lon,
            Instant validAt,
            boolean valid,
            double precipitationMm,
            int precipitationProbPct,
            double temperatureC,
            double windKmh,
            int visibilityMeters,
            int weatherCode
    ) {
        static PendingWeatherWrite missing(UUID segmentId, BigDecimal lat, BigDecimal lon, Instant validAt) {
            return new PendingWeatherWrite(segmentId, lat, lon, validAt, false, 0, 0, 0, 0, 0, 0);
        }
    }

    private record PendingAlertWrite(
            UUID segmentId,
            String sourceName,
            String referenceUrl,
            String status,
            String description
    ) {
    }

    public record CreateRoadAlertRequest(
            @NotNull UUID segmentId,
            @NotBlank String sourceName,
            String referenceUrl,
            @Pattern(regexp = "DESPEJADO|TRANSITO_RESTRINGIDO|CERRADO") String status,
            @Pattern(regexp = "OFICIAL_MANUAL|SIMULADA") String originType,
            String description,
            @NotBlank String validUntilUtc
    ) {
    }
}
