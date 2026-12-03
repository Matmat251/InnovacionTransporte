package pe.edu.utp.innovaciontransporte.parcels;

import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import pe.edu.utp.innovaciontransporte.common.AuditService;
import pe.edu.utp.innovaciontransporte.common.JdbcHelper;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1")
public class ParcelsController {

    private static final Map<String, Set<String>> VALID_TRANSITIONS = Map.of(
            "RECIBIDA", Set.of("EN_TRANSPORTE", "CANCELADA"),
            "EN_TRANSPORTE", Set.of("ENTREGADA")
    );

    private final JdbcTemplate jdbc;
    private final AuditService audit;

    public ParcelsController(JdbcTemplate jdbc, AuditService audit) {
        this.jdbc = jdbc;
        this.audit = audit;
    }

    @PostMapping("/parcels")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    public Map<String, Object> createParcel(@Valid @RequestBody CreateParcelRequest body, Authentication auth) {
        List<Map<String, Object>> tripRows = jdbc.queryForList(
                "SELECT id, route_id, origin_terminal_code, destination_terminal_code FROM trips WHERE id = ?",
                body.tripId()
        );
        if (tripRows.isEmpty()) {
            throw new NoSuchElementException("Viaje no encontrado: " + body.tripId());
        }
        Map<String, Object> trip = tripRows.get(0);
        UUID parcelId = UUID.randomUUID();
        String trackingCode = "ENC-" + parcelId.toString().substring(0, 8).toUpperCase();
        String actor = auth != null ? auth.getName() : "sistema";

        jdbc.update(
                """
                INSERT INTO parcels (id, tracking_code, route_id, trip_id, sender_name, recipient_name, origin_terminal_code, destination_terminal_code, weight_kg, amount_pen, status)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'RECIBIDA')
                """,
                parcelId, trackingCode, JdbcHelper.uuid(trip.get("route_id")), body.tripId(),
                body.senderName().trim(), body.recipientName().trim(),
                trip.get("origin_terminal_code"), trip.get("destination_terminal_code"),
                body.weightKg(), body.amountPen().setScale(2, RoundingMode.HALF_UP)
        );
        jdbc.update(
                """
                INSERT INTO parcel_status_history (id, parcel_id, from_status, to_status, actor_username, notes)
                VALUES (?, ?, NULL, 'RECIBIDA', ?, 'Recepción en terminal de origen')
                """,
                UUID.randomUUID(), parcelId, actor
        );
        audit.record(auth, "parcels", "CREATE_PARCEL", "PARCEL", parcelId.toString(),
                "Encomienda registrada tracking=" + trackingCode + " pesoKg=" + body.weightKg());
        return Map.of(
                "id", parcelId,
                "trackingCode", trackingCode,
                "tripId", body.tripId(),
                "weightKg", body.weightKg(),
                "amountPen", body.amountPen().setScale(2, RoundingMode.HALF_UP),
                "status", "RECIBIDA"
        );
    }

    @GetMapping("/parcels")
    public Map<String, Object> listParcels(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(required = false) String trackingCode,
            @RequestParam(required = false) UUID tripId
    ) {
        int safeSize = Math.max(1, Math.min(size, 100));
        int offset = Math.max(0, page) * safeSize;
        String codeLike = trackingCode == null || trackingCode.isBlank() ? "%" : "%" + trackingCode.trim().toUpperCase() + "%";
        String tripStr = tripId != null ? tripId.toString() : "";

        Long total = jdbc.queryForObject(
                "SELECT COUNT(*) FROM parcels WHERE UPPER(tracking_code) LIKE ? AND (? = '' OR CAST(trip_id AS VARCHAR) = ?)",
                Long.class,
                codeLike, tripStr, tripStr
        );

        List<Map<String, Object>> baseRows = jdbc.queryForList(
                """
                SELECT id, tracking_code, route_id, trip_id, sender_name, recipient_name,
                       origin_terminal_code, destination_terminal_code, weight_kg, amount_pen, status, created_at, updated_at
                FROM parcels
                WHERE UPPER(tracking_code) LIKE ? AND (? = '' OR CAST(trip_id AS VARCHAR) = ?)
                ORDER BY created_at DESC, tracking_code ASC
                LIMIT ? OFFSET ?
                """,
                codeLike, tripStr, tripStr, safeSize, offset
        );

        Map<UUID, List<Map<String, Object>>> historyByParcel = new LinkedHashMap<>();
        if (!baseRows.isEmpty()) {
            List<UUID> parcelIds = baseRows.stream().map(r -> JdbcHelper.uuid(r.get("id"))).toList();
            String placeholders = String.join(",", Collections.nCopies(parcelIds.size(), "?"));
            jdbc.query(
                    "SELECT parcel_id, from_status, to_status, actor_username, notes, changed_at FROM parcel_status_history WHERE parcel_id IN ("
                            + placeholders + ") ORDER BY changed_at ASC",
                    rs -> {
                        UUID pid = JdbcHelper.uuid(rs.getString("parcel_id"));
                        historyByParcel.computeIfAbsent(pid, k -> new ArrayList<>()).add(Map.of(
                                "fromStatus", rs.getString("from_status") != null ? rs.getString("from_status") : "",
                                "toStatus", rs.getString("to_status"),
                                "actorUsername", rs.getString("actor_username"),
                                "notes", rs.getString("notes") != null ? rs.getString("notes") : "",
                                "changedAtUtc", JdbcHelper.instant(rs, "changed_at").toString()
                        ));
                    },
                    parcelIds.toArray()
            );
        }

        List<Map<String, Object>> items = baseRows.stream().map(row -> {
            UUID parcelId = JdbcHelper.uuid(row.get("id"));
            return Map.<String, Object>ofEntries(
                    Map.entry("id", parcelId),
                    Map.entry("trackingCode", String.valueOf(row.get("tracking_code"))),
                    Map.entry("tripId", JdbcHelper.uuid(row.get("trip_id"))),
                    Map.entry("senderName", String.valueOf(row.get("sender_name"))),
                    Map.entry("recipientName", String.valueOf(row.get("recipient_name"))),
                    Map.entry("originTerminalCode", String.valueOf(row.get("origin_terminal_code"))),
                    Map.entry("destinationTerminalCode", String.valueOf(row.get("destination_terminal_code"))),
                    Map.entry("weightKg", JdbcHelper.decimal(row.get("weight_kg"))),
                    Map.entry("amountPen", JdbcHelper.decimal(row.get("amount_pen"))),
                    Map.entry("status", String.valueOf(row.get("status"))),
                    Map.entry("updatedAtUtc", JdbcHelper.instant(row.get("updated_at")).toString()),
                    Map.entry("history", historyByParcel.getOrDefault(parcelId, List.of()))
            );
        }).toList();

        return JdbcHelper.pageResponse(items, page, safeSize, total != null ? total : 0L);
    }

    @PostMapping("/parcels/{id}/status-transitions")
    @Transactional
    public Map<String, Object> transitionParcelStatus(
            @PathVariable UUID id,
            @Valid @RequestBody TransitionParcelRequest body,
            Authentication auth
    ) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, tracking_code, status FROM parcels WHERE id = ? FOR UPDATE",
                id
        );
        if (rows.isEmpty()) {
            throw new NoSuchElementException("Encomienda no encontrada: " + id);
        }
        Map<String, Object> parcel = rows.get(0);
        String currentStatus = String.valueOf(parcel.get("status"));
        Set<String> allowed = VALID_TRANSITIONS.get(currentStatus);

        if (allowed == null || !allowed.contains(body.targetStatus())) {
            throw new IllegalStateException(
                    "Transición inválida de encomienda: " + currentStatus + " -> " + body.targetStatus()
                            + ". Solo se permite RECIBIDA -> EN_TRANSPORTE | CANCELADA y EN_TRANSPORTE -> ENTREGADA."
            );
        }

        String actor = auth != null ? auth.getName() : "sistema";
        jdbc.update(
                "UPDATE parcels SET status = ?, updated_at = CURRENT_TIMESTAMP WHERE id = ?",
                body.targetStatus(), id
        );
        jdbc.update(
                """
                INSERT INTO parcel_status_history (id, parcel_id, from_status, to_status, actor_username, notes)
                VALUES (?, ?, ?, ?, ?, ?)
                """,
                UUID.randomUUID(), id, currentStatus, body.targetStatus(), actor, body.notes()
        );
        audit.record(auth, "parcels", "TRANSITION_PARCEL", "PARCEL", id.toString(),
                "Estado encomienda " + currentStatus + " -> " + body.targetStatus());
        return Map.of(
                "id", id,
                "trackingCode", String.valueOf(parcel.get("tracking_code")),
                "previousStatus", currentStatus,
                "status", body.targetStatus()
        );
    }

    public record CreateParcelRequest(
            @NotNull UUID tripId,
            @NotBlank String senderName,
            @NotBlank String recipientName,
            @NotNull @DecimalMin("0.1") BigDecimal weightKg,
            @NotNull @DecimalMin("1.00") BigDecimal amountPen
    ) {
    }

    public record TransitionParcelRequest(
            @Pattern(regexp = "RECIBIDA|EN_TRANSPORTE|ENTREGADA|CANCELADA") String targetStatus,
            String notes
    ) {
    }
}
