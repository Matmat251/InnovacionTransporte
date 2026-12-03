export type PortalTab =
  | 'riesgo-telemetria'
  | 'venta-pasajes'
  | 'encomiendas-carga'
  | 'programacion-flota'
  | 'reportes-auditoria';

export interface UserSummary {
  id: string;
  username: string;
  fullName: string;
  role: 'ADMIN' | 'OPERADOR';
}

export interface SystemInfo {
  corridor: string;
  company: string;
  timezone: string;
  currency: string;
  delayThresholdMinutes: number;
  seededRouteSegments: number;
}

export interface TripItem {
  id: string;
  routeId: string;
  routeCode: string;
  routeName: string;
  roadStatusVerified: boolean;
  busId: string;
  busPlate: string;
  seatCapacity: number;
  enabledSeats: number;
  cargoCapacityKg: number;
  originTerminalCode: string;
  destinationTerminalCode: string;
  scheduledDepartureUtc: string;
  scheduledArrivalUtc: string;
  actualDepartureUtc?: string;
  actualArrivalUtc?: string;
  turnaroundMinutes: number;
  baseFarePen: number;
  status: string;
  incidentNotes?: string;
  version: number;
  soldTicketsCount: number;
  parcelCount: number;
  totalParcelWeightKg: number;
}

export interface RouteSegment {
  id: string;
  routeCode?: string;
  sequenceOrder: number;
  name: string;
  checkpointName: string;
  latitude: number;
  longitude: number;
  elevationMasl: number;
  estimatedOffsetMinutes?: number;
}

export interface RouteItem {
  id: string;
  code: string;
  name: string;
  originTerminalCode: string;
  destinationTerminalCode: string;
  distanceKm: number;
  standardDurationMinutes: number;
  active: boolean;
  roadStatusVerified: boolean;
  segments: RouteSegment[];
}

export interface WeatherObservation {
  segmentId: string;
  sequenceOrder: number;
  segmentName: string;
  checkpointName: string;
  dataStatus: string;
  source: string;
  latitude?: number;
  longitude?: number;
  validAtUtc?: string;
  fetchedAtUtc?: string;
  expiresAtUtc?: string;
  precipitationMm?: number | null;
  precipitationProbPct?: number | null;
  temperatureC?: number | null;
  windKmh?: number | null;
  visibilityMeters?: number | null;
  weatherCode?: number | null;
  units?: string;
}

export interface WeatherPayload {
  tripId: string;
  routeId?: string;
  overallStatus: string;
  senamhiPreventiveUrl: string;
  fromCache: boolean;
  observations: WeatherObservation[];
}

export interface RoadAlertItem {
  id: string;
  segmentId: string;
  routeId: string;
  routeCode: string;
  segmentName: string;
  checkpointName: string;
  sourceName: string;
  referenceUrl: string;
  status: string;
  originType: string;
  description: string;
  checkedAtUtc: string;
  validUntilUtc: string;
  active: boolean;
  createdBy: string;
}

export interface SenamhiStationMatch {
  segmentId: string;
  checkpointName: string;
  stationCode: string;
  stationName: string;
  department: string;
  province: string;
  altitudeMeters: number;
  distanceKm: number;
  precipitationMm: number;
  normalMm: number;
  anomalyPct: number;
}

export interface OfficialSyncPayload {
  tripId: string;
  syncedAtUtc: string;
  senamhiStatus: string;
  senamhiTotalCorridorStations: number;
  senamhiMatchedStations: SenamhiStationMatch[];
  mtcStatus: string;
  mtcActiveConcession: string;
  mtcVerifiedAltSegmentsCount: number;
  sutranApiStatus: string;
  generatedAlertsCount: number;
}

export interface RiskAssessmentItem {
  id: string;
  tripId?: string;
  thresholdMinutes: number;
  mode: string;
  modelVersion: string;
  status: string;
  delayProbability: number | null;
  calibrated: boolean;
  riskLevel: string;
  topFactors: string[];
  missingFeatures: string;
  latencyMs: number;
  evaluatedAtUtc: string;
}

export interface CopilotAdvisoryPayload {
  id: string;
  tripId: string;
  status: string;
  provider: string;
  model: string;
  dictamenEjecutivo: string;
  accionRecomendada: string;
  justificacionAuditoria: string;
  comunicadoOperativo: string;
  latencyMs: number;
  generatedAtUtc: string;
}

export interface ContingencyOption {
  optionCode: string;
  actionType: string;
  reserveBusId?: string;
  relocatedTripId?: string;
  busPlate?: string;
  suggestedDepartureUtc?: string;
  label: string;
  viable: boolean;
  confirmable: boolean;
  statusLabel: string;
  reason: string;
}

export interface WhatIfScenario {
  routeCode: string;
  routeName: string;
  isAlternativeRoute: boolean;
  offsetMinutes: number;
  departureUtc: string;
  plannedDurationMinutes: number;
  status: string;
  riskLevel: string;
  delayProbability: number | null;
  hasRoadClosure: boolean;
  topFactors: string[];
  recommended: boolean;
}

export interface WhatIfDispatchResult {
  tripId: string;
  baselineRouteCode: string;
  baselineDepartureUtc: string;
  baselineProbability: number | null;
  recommendedScenario: WhatIfScenario | null;
  riskReductionPct: number;
  scenarios: WhatIfScenario[];
}

export interface DescentSegmentStress {
  fromCheckpoint: string;
  toCheckpoint: string;
  distanceKm: number;
  deltaElevationM: number;
  gradePct: number;
  potentialEnergyMj: number;
  precipitationMm: number;
  temperatureC: number;
  stressIndex: number;
  stressLevel: 'ASCENSO' | 'SEGURO' | 'PRECAUCION' | 'CRITICO';
  maxRecommendedSpeedKmh: number;
  retarderLevel: string;
}

export interface DescentStressResult {
  tripId: string;
  routeCode: string;
  busPlate: string;
  soldTickets: number;
  busTareKg: number;
  passengersMassKg: number;
  cargoMassKg: number;
  totalGrossMassKg: number;
  busCargoCapacityKg: number;
  remainingSafeCargoKg: number;
  maxStressIndex: number;
  overallLevel: 'SEGURO' | 'PRECAUCION' | 'CRITICO';
  criticalSegmentName: string;
  driverAdvisory: string;
  segments: DescentSegmentStress[];
}

export interface ContingencySimulation {
  simulationId: string;
  initialTripId: string;
  affectedTripId: string;
  affectedTripVersion: number;
  riskLevel: string;
  turnaroundMinutes: number;
  readyBaselineUtc: string;
  affectedScheduledDepartureUtc: string;
  marginMinutes: number;
  delay30ReadyUtc: string;
  delay30LostMinutes: number;
  delay60ReadyUtc: string;
  delay60LostMinutes: number;
  soldTicketsCount: number;
  parcelCount: number;
  totalParcelWeightKg: number;
  hasActiveRoadClosure: boolean;
  closedSegmentAlerts: string[];
  options: ContingencyOption[];
}

export interface ContingencyDecisionHistoryItem {
  id: string;
  simulationId: string;
  initialTripId: string;
  affectedTripId: string | null;
  actionType: string;
  previousBusPlate: string;
  assignedBusPlate: string;
  relocatedTripId: string | null;
  relocatedRouteCode: string;
  newDepartureUtc: string | null;
  reassignedTickets: number;
  reassignedParcels: number;
  rationale: string;
  decidedBy: string;
  decidedAtUtc: string;
  riskLevel: string;
  marginMinutes: number | null;
  optionsJson: string;
}

export interface ChartNode {
  id: string;
  sequenceOrder: number;
  checkpointName: string;
  segmentName: string;
  elevationMasl: number;
  latitude: number;
  longitude: number;
  x: number;
  y: number;
  isPeak: boolean;
  obs: WeatherObservation | null;
  alerts: RoadAlertItem[];
  senamhi: SenamhiStationMatch | null;
  status: 'DESPEJADO' | 'PRECAUCION_CLIMA' | 'TRANSITO_RESTRINGIDO' | 'CERRADO';
  color: string;
}

export interface TripSeatItem {
  seatNumber: number;
  enabled: boolean;
  status: string;
  activeTicketId: string;
}

export interface PassengerItem {
  id: string;
  documentType: string;
  documentNumber: string;
  fullName: string;
}

export interface TicketSaleResult {
  saleId: string;
  ticketId: string;
  ticketCode: string;
  seatNumber: number;
  amountPen: number;
  ticketStatus: string;
  saleStatus: string;
  passengerName?: string;
  idempotentReplay: boolean;
}

export interface ParcelItem {
  id: string;
  trackingCode: string;
  tripId: string;
  senderName: string;
  recipientName: string;
  originTerminalCode: string;
  destinationTerminalCode: string;
  weightKg: number;
  amountPen: number;
  status: string;
  updatedAtUtc: string;
}

export interface BusItem {
  id: string;
  plate: string;
  model: string;
  seatCapacity: number;
  enabledSeats: number;
  cargoCapacityKg: number;
  currentTerminalCode: string;
  status: string;
  turnaroundMinutes: number;
}

export interface OperationsReport {
  currency: string;
  fromUtc: string;
  toUtc: string;
  validTicketRevenuePen: number;
  parcelRevenuePen: number;
  totalRevenuePen: number;
  validTicketsCount: number;
  enabledSeatsCount: number;
  occupancyPct: number;
  totalTrips: number;
  tripsWithValidWeather: number;
  tripsWithActualTimes: number;
  parcelsByStatus: Record<string, number>;
}

export interface ProviderMetric {
  calls: number;
  errors: number;
  fallbacks: number;
  avgLatencyMs: number;
  maxLatencyMs: number;
  successRatePct: number;
}

export interface ObservabilityReport {
  providers: Record<string, ProviderMetric>;
  copilotSummary: { total: number; groqConnected: number; deterministicFallback: number };
  riskSummary: { total: number; okCount: number; insufficientCount: number };
}

export interface ModelMetricEntry {
  precision: number;
  recall: number;
  f1: number;
  rocAuc: number;
  prAuc: number;
  brierScore: number;
  decisionThreshold: number;
  confusionMatrix: number[][];
}

export interface RiskModelMetadata {
  mode: string;
  datasetSource?: string;
  modelVersion: string;
  selectedCandidate: string;
  decisionThreshold: number;
  routeScope?: string[];
  metrics?: Record<string, ModelMetricEntry>;
}

export interface AuditLogEntry {
  id: string;
  correlationId: string;
  actorUsername: string;
  actorRole: string;
  module: string;
  action: string;
  resourceType: string;
  resourceId: string;
  summary: string;
  occurredAtUtc: string;
}

export interface TrainingDatasetRow {
  tripId: string;
  routeCode: string;
  scheduledDepartureUtc: string;
  plannedDurationMinutes: number;
  actualDelayMinutes: number;
  delayed30: number;
  delayed60: number;
  maxPrecipitationMm: number;
  maxPrecipitationProbabilityPct: number;
  minTemperatureC: number;
  maxWindKmh: number;
  minVisibilityMeters: number;
}
