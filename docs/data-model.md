# Modelo de Datos (Propietario único: Spring Boot + Flyway `V1`–`V5`)

El esquema relacional consta de **20 tablas** versionadas exclusivamente por Flyway (`apps/api/src/main/resources/db/migration/V1..V5__*.sql`), sin DDL automático de JPA.

| Dominio | Tabla | Responsabilidad principal |
| --- | --- | --- |
| **Núcleo e Identidad (`V1`)** | `companies` | Empresa operadora (`Expreso Corredor Central S.A.C.`), moneda `PEN`, zona `America/Lima`. |
| | `app_users` | Usuarios internos (`ADMIN`, `OPERADOR`) con hash BCrypt y estado activo. |
| | `audit_events` | Bitácora transversal con `correlation_id`, actor, rol, módulo, acción y marca UTC (`occurred_at`). |
| **Terminales, Rutas y Flota (`V1`, `V2`, `V4`)** | `terminals` | Terminales operativos (`LIM-YERB`, `HYO-TERM`, `LMC-TERM`) con coordenadas y altitud. |
| | `routes` | 4 rutas del corredor central (`LIM-HYO-01`, `HYO-LIM-01`, `HYO-LIM-ALT-01`, `LIM-TRM-01`). |
| | `route_segments` | 24 tramos secuenciales con puntos de control, altitud y offset estimado en minutos. |
| | `buses` | Flota con `seat_capacity`, `enabled_seats`, `cargo_capacity_kg`, terminal base y estado. |
| **Viajes y Pasajes (`V2`)** | `trips` | Programación con bloqueo optimista (`version`), viaje encadenado (`previous_trip_id`) y horarios reales post-viaje. |
| | `trip_seats` | Inventario numerado de asientos (`DISPONIBLE`, `VENDIDO`, `BLOQUEADO`) bloqueado con `FOR UPDATE`. |
| | `passengers` | Registro de pasajeros (`DNI`, `CE`, `PASAPORTE`) con documento único. |
| | `sales` | Ventas idempotentes (`idempotency_key` + `payload_hash` SHA-256) y trazabilidad de anulación. |
| | `tickets` | Boletos internos no fiscales con candado único `active_seat_lock` por `(trip_id, seat_number)`. |
| **Encomiendas (`V2`)** | `parcels` | Envíos vinculados al viaje con `weight_kg`, tarifa en `PEN` y `tracking_code` (`ENC-...`). |
| | `parcel_status_history` | Auditoría estricta de transiciones `RECIBIDA -> EN_TRANSPORTE -> ENTREGADA`. |
| **Clima y Alertas (`V2`, `V3`)** | `weather_observations` | Pronósticos horarios Open-Meteo por tramo con `fetched_at_utc`, `expires_at_utc` y `data_status`. |
| | `road_alerts` | Alertas viales (`DESPEJADO`, `TRANSITO_RESTRINGIDO`, `CERRADO`) manuales o sincronizadas (SENAMHI WFS / SUTRAN). |
| **IA Predictiva y Copiloto (`V2`, `V5`)** | `risk_assessments` | Historial de inferencias (`corredor-central-rf-v2.0.0`), umbral, probabilidad calibrada y `top_factors` (`V5`). |
| | `copilot_advisories` | Dictámenes del Copiloto Groq o respaldo determinista auditados por viaje (`V5`). |
| **Contingencias (`V2`)** | `contingency_simulations` | Escenarios `+30` y `+60 min`, margen en terminal y opciones evaluadas en JSON. |
| | `contingency_decisions` | Decisión confirmada (`MANTENER_PLAN`, `ASIGNAR_BUS_RESERVA`, `REPROGRAMAR`), carga reasignada y sustento. |
