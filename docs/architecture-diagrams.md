# Diagramas de Arquitectura, Flujos, IA y Despliegue — AndesRoute Central (PE-22)

Este documento reúne los 9 diagramas técnicos reales derivados directamente del código integrado en `main`.

---

## 1. Arquitectura General del Monolito Modular y Topología de Red

```mermaid
flowchart LR
    User["Operador / Admin (Navegador Web)"] -->|"HTTP :8080 (Compose) o :4200 (Dev)"| Web["apps/web: Angular 19 + Nginx/Proxy"]
    Web -->|"Mismo origen /api/v1 + Cookie HttpOnly + X-XSRF-TOKEN"| ApiSecurity["Spring Security + CorrelationIdFilter"]

    subgraph ApiApp["apps/api: Spring Boot 3.4 Modular (Java 21 + JDBC + Flyway V1-V5)"]
        direction TB
        ModId["identity: AuthAndUsersController (429 Lockout)"]
        ModTrips["trips: CatalogAndTripsController"]
        ModSales["sales: SalesAndTicketsController"]
        ModParcels["parcels: ParcelsController"]
        ModWeather["weather: WeatherAndAlertsController"]
        ModRisk["risk: RiskAndCopilotController"]
        ModCont["contingencies: ContingenciesController"]
        ModRep["reports: ReportsController"]
        ModCommon["common: ExternalTelemetryService + TripOperationsSupport + AuditService + JdbcHelper"]
        ModId --> ModCommon
        ModTrips --> ModCommon
        ModSales --> ModCommon
        ModParcels --> ModCommon
        ModWeather --> ModCommon
        ModRisk --> ModCommon
        ModCont --> ModCommon
    end

    ApiSecurity --> ApiApp
    ModCommon -->|"JDBC + Flyway V1..V5"| PG["PostgreSQL 16 (20 tablas, red internal_net)"]
    ModCommon -->|"HTTP interno + X-Correlation-Id"| RiskAPI["services/risk: FastAPI :8000 (red internal_net)"]

    ModCommon -->|"HTTPS (3.5s timeout)"| OpenMeteo["Open-Meteo API"]
    ModCommon -->|"HTTPS WFS (7.5s timeout)"| Senamhi["SENAMHI IDESEP WFS"]
    ModCommon -->|"HTTPS GeoJSON (7.5s timeout)"| Mtc["MTC Concesiones & Rutas Alt."]
    ModCommon -->|"HTTPS REST"| Sutran["SUTRAN Alertas Viales API"]
    ModCommon -->|"HTTPS Chat JSON (opt-in key)"| Groq["Groq Cloud LLM (openai/gpt-oss-20b)"]
```

---

## 2. Flujo Operativo Integral de la Aplicación Web (`apps/web`)

```mermaid
flowchart TD
    Start["Abrir Portal (:4200 / :8080)"] --> AuthCheck{"GET /api/v1/auth/me"}
    AuthCheck -->|"401 No autenticado"| LoginView["Vista Login: Selector Terminal + Usuario + Clave"]
    LoginView --> QuickPrefill["Botón Acceso Rápido: solo prellena usuario (sin clave)"]
    QuickPrefill --> LoginSubmit["POST /api/v1/auth/login + X-XSRF-TOKEN"]
    LoginSubmit -->|"5 fallos seguidos"| Locked["HTTP 429 Bloqueo 5 min"]
    LoginSubmit -->|"200 OK"| Shell["Shell AndesRoute Central"]
    AuthCheck -->|"200 OK"| Shell

    Shell --> TopBar["Selector de Viaje Multi-Ruta (LIM-HYO-01 / HYO-LIM-01 / LIM-TRM-01) + Perfil Orográfico SVG"]
    TopBar --> TabRisk["Tab 1: Riesgo & Contingencias"]
    TopBar --> TabSales["Tab 2: Venta & Pasajes"]
    TopBar --> TabParcels["Tab 3: Encomiendas & Carga"]
    TopBar --> TabFleet["Tab 4: Programación Flota"]
    TopBar --> TabReports["Tab 5: Reportes & Auditoría"]

    TabRisk --> ActionWeather["Refrescar Clima Open-Meteo -> Alertas SENAMHI/SUTRAN -> Evaluar Riesgo IA -> Copiloto Groq -> Simular/Confirmar Contingencia"]
    TabSales --> ActionSale["Mapa Asientos -> Alta Pasajero -> Venta Idempotente PEN / Anulación"]
    TabParcels --> ActionParcel["Registro ENC-xxx -> Transición RECIBIDA -> EN_TRANSPORTE -> ENTREGADA"]
    TabFleet --> RoleCheck1{"Rol ADMIN?"}
    RoleCheck1 -->|"Sí"| AdminFleet["Alta de Bus + Programar Viaje + Asientos"]
    RoleCheck1 -->|"No (OPERADOR)"| OpFleet["Solo lectura flota + Registro Horarios Reales"]
    TabReports --> ReportsContent["Indicadores PEN + Panel MLOps + Bitácora Sin PII + Exportar CSV"]
    ReportsContent --> RoleCheck2{"Rol ADMIN?"}
    RoleCheck2 -->|"Sí"| AdminUsers["Listar y Crear Usuarios (/api/v1/users)"]
```

---

## 3. Secuencia de Venta Concurrente con Idempotencia y Bloqueo Pesimista

```mermaid
sequenceDiagram
    autonumber
    actor OpA as "Operador A (Ventanilla 1)"
    actor OpB as "Operador B (Ventanilla 2)"
    participant API as "SalesAndTicketsController"
    participant DB as "PostgreSQL (sales / trip_seats / tickets)"

    OpA->>API: POST /api/v1/sales (Idempotency-Key: K1, Asiento #25)
    OpB->>API: POST /api/v1/sales (Idempotency-Key: K2, Asiento #25)

    API->>DB: Verifica idempotency_key K1 en sales + SHA-256 payload
    DB-->>API: No existe (K1 nuevo)
    API->>DB: SELECT ... FROM trip_seats WHERE trip_id=? AND seat_number=25 FOR UPDATE
    Note over DB: PostgreSQL otorga lock de fila al Operador A; Operador B espera

    API->>DB: INSERT sales (VIGENTE) + tickets (EMITIDO, active_seat_lock)
    API->>DB: UPDATE trip_seats SET status='VENDIDO', active_ticket_id=?
    API->>DB: INSERT audit_events (CREATE_SALE)
    DB-->>API: COMMIT Transacción A
    API-->>OpA: 201 Created (ticketCode TKT-..., idempotentReplay=false)

    DB-->>API: Desbloquea fila seat=25 para Operador B (status='VENDIDO')
    API-->>OpB: 409 Conflict (El asiento 25 no está disponible)

    OpA->>API: Reintento de red con igual Idempotency-Key K1 y mismo payload
    API->>DB: Consulta sales WHERE idempotency_key=K1 (payload_hash coincide)
    API-->>OpA: 201 Created (mismo ticketCode, idempotentReplay=true)
```

---

## 4. Máquinas de Estado del Dominio Operativo

```mermaid
stateDiagram-v2
    direction LR
    state "Ciclo de Viaje (trips.status)" as TripStates {
        [*] --> PROGRAMADO: Alta de viaje (ADMIN)
        PROGRAMADO --> REPROGRAMADO: Contingencia REPROGRAMAR
        PROGRAMADO --> EN_CURSO: Salida en ruta
        REPROGRAMADO --> EN_CURSO: Salida ajustada
        EN_CURSO --> COMPLETADO: Registro de horas reales
        PROGRAMADO --> COMPLETADO: Registro de horas reales
        PROGRAMADO --> CANCELADO: Cancelación operativa
    }

    state "Ciclo de Asiento (trip_seats.status)" as SeatStates {
        [*] --> DISPONIBLE: Seat <= enabled_seats
        [*] --> BLOQUEADO: Seat > enabled_seats o reasignación a bus menor
        DISPONIBLE --> VENDIDO: CREATE_SALE (FOR UPDATE)
        VENDIDO --> DISPONIBLE: CANCEL_SALE (anulación)
        DISPONIBLE --> BLOQUEADO: Reasignación a bus de menor capacidad
        BLOQUEADO --> DISPONIBLE: Reasignación a bus de mayor capacidad
    }

    state "Ciclo de Encomienda (parcels.status)" as ParcelStates {
        [*] --> RECIBIDA: POST /parcels
        RECIBIDA --> EN_TRANSPORTE: POST /status-transitions
        EN_TRANSPORTE --> ENTREGADA: POST /status-transitions
        ENTREGADA --> [*]
    }
```

---

## 5. Arquitectura y Pipeline MLOps de la IA Predictiva (`corredor-central-rf-v2.0.0`)

```mermaid
flowchart TD
    subgraph Train["Entrenamiento Off-line (services/risk/app/train_demo.py)"]
        Gen["720 escenarios sintéticos multi-ruta (seed=42, retrasos latentes en min)"] --> Features12["12 features pre-salida: 8 numéricas (duración, hora PE, día, lluvia mm/%, temp mín, viento, visibilidad) + 4 rutas one-hot"]
        Features12 --> TemporalSplit["Split Temporal Estricto: 540 Train (Ene-May) / 180 Test Holdout (May-Jun)"]
        TemporalSplit --> ThresholdLoop["Para cada umbral nativo: 30 min y 60 min"]
        ThresholdLoop --> Cand1["DummyClassifier (most_frequent)"]
        ThresholdLoop --> Cand2["StandardScaler + LogisticRegression (class_weight balanced) + Calibración Sigmoide CV=3"]
        ThresholdLoop --> Cand3["RandomForest (140 árboles, depth 6, leaf 4, class_weight balanced) + Calibración Sigmoide CV=3"]
        Cand3 --> F2Tune["Ajuste umbral operativo F2 (min_recall >= 0.88 en Train): 0.22 (30m) y 0.20 (60m)"]
        F2Tune --> EvalTest["Evaluación Holdout 30m: Recall 0.8214 | Prec 0.6571 | ROC AUC 0.9061 | PR AUC 0.8498 | Brier 0.1138"]
        EvalTest --> Persist["Exporta artifacts/demo_model.joblib + model_metadata.json"]
    end

    subgraph Infer["Inferencia en Línea (/internal/v1/predictions)"]
        Req["POST PredictionRequest (extra='forbid')"] --> Guard422{"Contiene campos post-viaje?"}
        Guard422 -->|"Sí"| Err422["HTTP 422 Unprocessable Entity (Anti data leakage)"]
        Guard422 -->|"No"| GuardDomain{"Ruta en 4 entrenadas, umbral en (30,60), clima >= 50%?"}
        GuardDomain -->|"No"| Degrade["200 OK: status=INFORMACION_INSUFICIENTE"]
        GuardDomain -->|"Sí"| Predict["Predict proba calibrada + clasificación BAJO / MEDIO / ALTO vs decisionThreshold"]
        Predict --> Explain["Explicador: top-3 z-score ponderado por feature_importances promedio -> topFactors (ES)"]
    end
```

---

## 6. Secuencia del Copiloto IA Generativo con Guardrails y Respaldo Determinista

```mermaid
sequenceDiagram
    autonumber
    actor Op as "Operador / Admin"
    participant RiskCtrl as "RiskAndCopilotController"
    participant DB as "PostgreSQL (JDBC + TransactionTemplate)"
    participant Guard as "ExternalTelemetryService (Guardrails)"
    participant Groq as "Groq Cloud (openai/gpt-oss-20b)"

    Op->>RiskCtrl: POST /api/v1/trips/{id}/copilot-advisories
    Note over RiskCtrl: Sin @Transactional global (no bloquea pool DB durante HTTP externo)
    RiskCtrl->>DB: Lee viaje, ruta, tickets, encomiendas, último riesgo, clima, alertas activas y buses DISPONIBLE
    RiskCtrl->>Guard: Sanitiza alertas SUTRAN/SENAMHI (sanitizeExternalText) y construye lista allowedPlates

    alt GROQ_API_KEY configurada
        RiskCtrl->>Guard: Envía prompt delimitando alertas en <datos_externos_no_confiables>
        Guard->>Groq: POST Chat Completions (temperature 0.2, JSON estricto)
        Groq-->>Guard: Respuesta texto/JSON del modelo
        Guard->>Guard: parseJsonObjectLoose + containsUnknownPlate (dictamen, acción y comunicado)
        alt JSON válido y sin placas inventadas
            Guard-->>RiskCtrl: Estado CONECTADO (GROQ_CLOUD)
        else JSON inválido o placa desconocida detectada
            Guard-->>RiskCtrl: Activa MOTOR_DETERMINISTA (reglas-corredor-pe22)
        end
    else Sin API Key o error HTTP/timeout
        RiskCtrl->>RiskCtrl: Usa plantilla verificada MOTOR_DETERMINISTA (RESPALDO_LOCAL)
    end

    RiskCtrl->>DB: TransactionTemplate: INSERT copilot_advisories + INSERT audit_events
    RiskCtrl-->>Op: 200 OK (dictamenEjecutivo, accionRecomendada, justificacionAuditoria, comunicadoOperativo)
```

---

## 7. Flujo de Simulación (+30 / +60 min) y Decisión Transaccional de Contingencias

```mermaid
flowchart TD
    SimReq["POST /trips/{id}/contingency-simulations"] --> FindNext["Busca viaje encadenado (previous_trip_id o mismo bus) + calcula margen base y pérdida +30/+60m"]
    FindNext --> CheckClosure{"Existe alerta CERRADO vigente en ruta origen o destino?"}

    CheckClosure -->|"Sí"| BlockKeep["MANTENER_PLAN y REPROGRAMAR marcados Descartado (confirmable=false)"]
    CheckClosure -->|"No"| AllowKeep["MANTENER_PLAN y REPROGRAMAR viables (confirmable=true)"]

    FindNext --> EvalFleet["Evalúa cada bus alternativo en tabla buses"]
    EvalFleet --> FilterBus{"Sin cierre AND DISPONIBLE AND terminal == origen AND sin traslape AND enabled_seats >= vendidos AND enabled_seats >= maxSeat AND carga >= kg?"}
    FilterBus -->|"Cumple todo"| BusOk["ASIGNAR_BUS_RESERVA: Viable (confirmable=true)"]
    FilterBus -->|"Falla criterio"| BusNo["ASIGNAR_BUS_RESERVA: Rechazado + motivo exacto"]

    AllowKeep --> SaveSim["Persiste contingency_simulations + auditoría"]
    BlockKeep --> SaveSim
    BusOk --> SaveSim
    BusNo --> SaveSim

    ConfirmReq["POST /trips/{id}/contingency-decisions"] --> LockTrip["SELECT ... FROM trips FOR UPDATE"]
    LockTrip --> VersionCheck{"version == expectedTripVersion?"}
    VersionCheck -->|"No"| Conflict409["409 Conflict: solicitar nueva simulación"]
    VersionCheck -->|"Sí"| ClosureRecheck{"Sin cierre CERRADO vigente?"}
    ClosureRecheck -->|"No"| Conflict409
    ClosureRecheck -->|"Sí"| ApplyAction{"actionType?"}
    ApplyAction -->|"ASIGNAR_BUS_RESERVA"| BusLock["Bloquea bus FOR UPDATE, revalida capacidad/asientos/maxSeat, actualiza trip.bus_id, libera bus previo, sincroniza trip_seats"]
    ApplyAction -->|"REPROGRAMAR"| UpdateTimes["Actualiza salida/llegada, status=REPROGRAMADO, version+1"]
    ApplyAction -->|"MANTENER_PLAN"| BumpVer["Incrementa version+1"]
    BusLock --> CommitDec["INSERT contingency_decisions + audit_events -> COMMIT"]
    UpdateTimes --> CommitDec
    BumpVer --> CommitDec
```

---

## 8. Modelo Entidad-Relación de las 20 Tablas PostgreSQL (`V1`–`V5`)

```mermaid
erDiagram
    companies ||--o{ app_users : emplea
    companies ||--o{ routes : opera
    companies ||--o{ buses : posee
    terminals ||--o{ routes : origen_destino
    routes ||--o{ route_segments : contiene
    routes ||--o{ trips : programa
    buses ||--o{ trips : asignado_a
    trips ||--o{ trip_seats : inventaria
    trips ||--o{ sales : registra
    passengers ||--o{ sales : compra
    sales ||--|| tickets : genera
    trips ||--o{ parcels : transporta
    parcels ||--o{ parcel_status_history : audita
    trips ||--o{ weather_observations : pronostica
    route_segments ||--o{ weather_observations : geolocaliza
    route_segments ||--o{ road_alerts : alerta
    trips ||--o{ risk_assessments : evalua
    trips ||--o{ copilot_advisories : asesora
    trips ||--o{ contingency_simulations : simula
    contingency_simulations ||--o{ contingency_decisions : decide
```

---

## 9. Arquitectura de Despliegue, CI/CD en GitHub Actions y Estrategia de Rollback

```mermaid
flowchart TB
    PR["Pull Request o Push a main"] --> CI["ci.yml (5 jobs)"]

    subgraph CIJobs["Pipeline Integrado de Verificación (ci.yml)"]
        J1["1. contracts-and-compose: PyYAML OpenAPI + compose config"]
        J2["2. risk-test: pytest + app.train_demo"]
        J3["3. api-test: mvnw verify vs PostgreSQL 16 + Flyway V1-V5"]
        J4["4. web-test: npm ci + lint + ng build + portal-smoke"]
        J5["5. compose-smoke: docker compose up --wait + /healthz + /actuator/health + /system/info"]
        J1 --> J5
        J2 --> J5
        J3 --> J5
        J4 --> J5
    end

    CI --> CIJobs
    CIJobs -->|"Merge en main o Tag v*"| Release["release.yml: Build Multi-Imagen -> GHCR + release-manifest.json (SHA256 digests + Flyway + ML version)"]
    Release --> Deploy["deploy.yml: workflow_dispatch (local-compose / staging / production)"]

    subgraph RuntimeNet["Topología de Redes en Producción / Compose"]
        Edge["edge_net (Pública): Nginx web :8080 -> api :8080"]
        Internal["internal_net (Aislada internal:true, sin puertos al host): api <-> postgres:5432 y api <-> risk:8000"]
    end

    Deploy -->|"Pre-requisito remoto: pg_dump -Fc + APP_COOKIE_SECURE=true"| RuntimeNet
    RuntimeNet -.->|"Rollback Caso A (solo expansión)"| RBA["Restaurar digests previos de release-manifest.json + compose up --no-build"]
    RuntimeNet -.->|"Rollback Caso B (esquema incompatible)"| RBB["Stop api + pg_restore backup.dump + levantar digests previos"]
```
