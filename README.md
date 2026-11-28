# InnovacionTransporte — Portal Operativo Corredor Central (PE-22)

Sistema web interno para la gestión multi-ruta de viajes (`LIM-HYO-01`, `HYO-LIM-01`, `HYO-LIM-ALT-01`, `LIM-TRM-01`), venta idempotente de pasajes, encomiendas, pronóstico meteorológico Open-Meteo por tramo, sincronización con fuentes oficiales (SENAMHI WFS, MTC, SUTRAN), estimación calibrada de riesgo de retraso (`corredor-central-rf-v2.0.0`), Copiloto Groq IA con respaldo determinista y simulador transaccional de contingencias de flota.

## Estructura Modular

| Ruta / Paquete | Propósito |
| --- | --- |
| `apps/web/` | Angular 19 + TypeScript + Tailwind (Stitch). Proxy `/api/v1` mismo origen y Nginx en contenedor. |
| `apps/api/` (`pe.edu.utp.innovaciontransporte`) | Monolito modular Spring Boot 3.4 (Java 21, `spring-boot-starter-jdbc`, Security + CSRF, Flyway `V1`–`V5`) organizado por dominio: `common`, `identity`, `trips`, `sales`, `parcels`, `weather`, `risk`, `contingencies` y `reports`. |
| `services/risk/` | Microservicio interno FastAPI + scikit-learn (Python 3.12): inferencia calibrada multi-ruta (`30` y `60 min`), explicabilidad `topFactors` y metadatos MLOps. |
| `contracts/` | Contratos OpenAPI 3.1 (`public-api-openapi.yaml` y `risk-internal-openapi.yaml`). |
| `docs/` | ADRs ([architecture-decisions.md](docs/architecture-decisions.md)), modelo de datos ([data-model.md](docs/data-model.md)), despliegue/rollback ([deployment-and-rollback.md](docs/deployment-and-rollback.md)) y [diagramas completos](docs/architecture-diagrams.md). |
| `.github/workflows/` | `ci.yml` (PostgreSQL 16 + Compose), `release.yml` (GHCR + digests), `deploy.yml` y `train-model.yml`. |

## Diagramas de Arquitectura, Flujo, IA y Despliegue

Consulta todos los diagramas Mermaid (arquitectura modular, flujo operativo, venta concurrente, estados, pipeline ML, Copiloto IA, contingencias, ERD de 20 tablas y despliegue CI/CD) en [`docs/architecture-diagrams.md`](docs/architecture-diagrams.md).

## Comandos Rápidos de Desarrollo y Verificación

```bash
# 1. Validar y levantar stack Docker Compose (puerto 8080)
cp .env.example .env
docker compose -f compose.yaml --env-file .env.example config -q
docker compose up -d --build --wait

# 2. Probar servicio de riesgo FastAPI (local)
cd services/risk
python -m app.train_demo
python -m pytest -v

# 3. Probar API Spring Boot + Flyway (H2 en modo PostgreSQL)
cd apps/api
./mvnw -B test

# 4. Compilar y probar portal web Angular
cd apps/web
npm ci
npm run lint && npm run build && npm test
```

## Usuarios de Prueba (`V2`)

- **Operador**: `operador.hyo` / `Demo2026!` (rol `OPERADOR`)
- **Administrador**: `admin` / `Demo2026!` (rol `ADMIN`)
