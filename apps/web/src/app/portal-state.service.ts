import { HttpClient, HttpErrorResponse, HttpHeaders } from '@angular/common/http';
import { Injectable, inject } from '@angular/core';
import {
  AuditLogEntry,
  BusItem,
  ChartNode,
  ContingencyDecisionHistoryItem,
  ContingencyOption,
  ContingencySimulation,
  CopilotAdvisoryPayload,
  DescentStressResult,
  ModelMetricEntry,
  ObservabilityReport,
  OfficialSyncPayload,
  OperationsReport,
  ParcelItem,
  PassengerItem,
  PortalTab,
  ProviderMetric,
  RiskAssessmentItem,
  RiskModelMetadata,
  RoadAlertItem,
  RouteItem,
  RouteSegment,
  SystemInfo,
  TicketSaleResult,
  TrainingDatasetRow,
  TripItem,
  TripSeatItem,
  UserSummary,
  WeatherPayload,
  WhatIfDispatchResult,
} from './models';

@Injectable({ providedIn: 'root' })
export class PortalStateService {
  private readonly http = inject(HttpClient);

  currentUser: UserSummary | null = null;
  systemInfo: SystemInfo | null = null;
  activeTab: PortalTab = 'riesgo-telemetria';
  loginModule: PortalTab = 'riesgo-telemetria';
  loginTerminal = 'LIM-YERB';
  showPassword = false;

  busy = false;
  infoMessage: string | null = null;
  errorMessage: string | null = null;
  errorCode = 0;

  loginForm = { username: '', password: '' };
  trips: TripItem[] = [];
  selectedTrip: TripItem | null = null;
  weatherData: WeatherPayload | null = null;
  roadAlerts: RoadAlertItem[] = [];
  routesList: RouteItem[] = [];
  availableSegments: RouteSegment[] = [];
  latestRisk: RiskAssessmentItem | null = null;
  simulation: ContingencySimulation | null = null;
  contingencyHistory: ContingencyDecisionHistoryItem[] = [];
  whatIfResult: WhatIfDispatchResult | null = null;
  descentStress: DescentStressResult | null = null;
  officialSync: OfficialSyncPayload | null = null;
  copilotAdvisory: CopilotAdvisoryPayload | null = null;
  selectedSegmentId: string | null = null;

  seats: TripSeatItem[] = [];
  passengers: PassengerItem[] = [];
  lastTicket: TicketSaleResult | null = null;
  parcels: ParcelItem[] = [];
  parcelFilter = '';
  buses: BusItem[] = [];
  usersList: UserSummary[] = [];
  report: OperationsReport | null = null;
  reportFromUtc = '';
  reportToUtc = '';
  observability: ObservabilityReport | null = null;
  modelMetadata: RiskModelMetadata | null = null;
  auditLogs: AuditLogEntry[] = [];

  alertForm = {
    segmentId: '',
    sourceName: 'OPERADOR_MANUAL',
    status: 'CERRADO',
    originType: 'OFICIAL_MANUAL',
    description: '',
  };

  saleForm = {
    seatNumber: 25,
    passengerId: '',
    amountPen: 65.0,
    idempotencyKey: 'venta-web-' + Date.now(),
  };

  passengerForm = {
    documentType: 'DNI',
    documentNumber: '',
    fullName: '',
  };

  parcelForm = {
    senderName: '',
    recipientName: '',
    weightKg: 10.0,
    amountPen: 25.0,
  };

  actualTimesForm = {
    actualDepartureUtc: '2026-11-20T12:45:00Z',
    actualArrivalUtc: '2026-11-20T21:10:00Z',
    incidentNotes: '',
  };

  busForm = {
    plate: '',
    model: 'Volvo B430R',
    seatCapacity: 32,
    cargoCapacityKg: 1000,
    homeTerminalCode: 'LIM-YERB',
    turnaroundMinutes: 20,
  };

  tripForm = {
    routeCode: 'LIM-HYO-01',
    busId: '',
    scheduledDepartureUtc: '2026-11-22T12:00:00Z',
    scheduledArrivalUtc: '2026-11-22T20:00:00Z',
    turnaroundMinutes: 20,
    baseFarePen: 65.0,
  };

  userForm: { username: string; fullName: string; role: 'ADMIN' | 'OPERADOR'; password: string } = {
    username: '',
    fullName: '',
    role: 'OPERADOR',
    password: '',
  };

  get isAdmin(): boolean {
    return this.currentUser?.role === 'ADMIN';
  }

  get selectedModelMetric(): ModelMetricEntry | null {
    if (!this.modelMetadata?.metrics || !this.modelMetadata.selectedCandidate) {
      return null;
    }
    return this.modelMetadata.metrics[this.modelMetadata.selectedCandidate] || null;
  }

  get observabilityEntries(): Array<{ provider: string; stats: ProviderMetric }> {
    if (!this.observability?.providers) {
      return [];
    }
    return Object.entries(this.observability.providers).map(([provider, stats]) => ({ provider, stats }));
  }

  initSession(): void {
    this.http.get<SystemInfo>('/api/v1/system/info').subscribe({
      next: (info) => (this.systemInfo = info),
      error: () => {},
    });
    this.http.get('/api/v1/auth/csrf').subscribe({ next: () => {}, error: () => {} });
    this.http.get<UserSummary>('/api/v1/auth/me').subscribe({
      next: (u) => {
        this.currentUser = u;
        this.loadInitialOperationalData();
      },
      error: () => {},
    });
  }

  prefillUsername(username: string): void {
    this.loginForm.username = username;
  }

  login(): void {
    this.busy = true;
    this.errorMessage = null;
    this.http.post<UserSummary>('/api/v1/auth/login', this.loginForm).subscribe({
      next: (user) => {
        this.currentUser = user;
        this.activeTab = this.loginModule;
        this.busy = false;
        this.http.get('/api/v1/auth/csrf').subscribe({ next: () => this.loadInitialOperationalData() });
      },
      error: (err) => this.handleError(err, 'Credenciales inválidas.'),
    });
  }

  logout(): void {
    this.http.post('/api/v1/auth/logout', {}).subscribe({
      next: () => this.clearSession(),
      error: () => this.clearSession(),
    });
  }

  private clearSession(): void {
    this.currentUser = null;
    this.loginForm = { username: '', password: '' };
    this.showPassword = false;
    this.infoMessage = null;
    this.errorMessage = null;
    this.trips = [];
    this.selectedTrip = null;
    this.usersList = [];
    this.lastTicket = null;
    this.observability = null;
  }

  switchTab(tab: PortalTab): void {
    this.activeTab = tab;
    if (tab === 'programacion-flota' || tab === 'reportes-auditoria') {
      this.loadReportsAndCatalogs();
    }
  }

  loadInitialOperationalData(): void {
    this.loadTrips();
    this.loadRoutesAndSegments();
    this.loadPassengers();
    this.loadParcels();
    this.loadReportsAndCatalogs();
  }

  isHistoricalTrip(trip: TripItem | null = this.selectedTrip): boolean {
    return !!trip && (trip.status === 'COMPLETADO' || trip.status === 'CANCELADO');
  }

  get isTripReadOnly(): boolean {
    return this.isHistoricalTrip(this.selectedTrip);
  }

  isParcelTripReadOnly(tripId: string): boolean {
    const t = this.trips.find((item) => item.id === tripId) || null;
    return this.isHistoricalTrip(t);
  }

  private blockIfReadOnly(): boolean {
    if (!this.isTripReadOnly) return false;
    this.infoMessage = `Viaje histórico (${this.selectedTrip?.status}): modo solo lectura, sin modificaciones ni nuevos pronósticos.`;
    return true;
  }

  loadTrips(): void {
    this.http.get<{ items: TripItem[] }>('/api/v1/trips').subscribe({
      next: (res) => {
        this.trips = res.items;
        if (!this.selectedTrip && res.items.length > 0) {
          const defaultTrip = res.items.find((t) => !this.isHistoricalTrip(t)) || res.items[0];
          this.selectTrip(defaultTrip);
        } else if (this.selectedTrip) {
          const updated = res.items.find((t) => t.id === this.selectedTrip?.id);
          if (updated) {
            this.selectedTrip = updated;
          }
        }
      },
    });
  }

  onSelectTripId(tripId: string): void {
    const found = this.trips.find((t) => t.id === tripId);
    if (found) {
      this.selectTrip(found);
    }
  }

  selectTrip(trip: TripItem): void {
    this.selectedTrip = trip;
    this.simulation = null;
    this.contingencyHistory = [];
    this.whatIfResult = null;
    this.officialSync = null;
    this.copilotAdvisory = null;
    this.selectedSegmentId = null;
    this.lastTicket = null;
    const routeSegs = this.routesList.find((r) => r.id === trip.routeId)?.segments || [];
    if (routeSegs.length > 0) {
      this.alertForm.segmentId = routeSegs[0].id;
    }
    this.saleForm.amountPen = trip.baseFarePen;
    const readOnly = this.isHistoricalTrip(trip);
    this.loadWeather(trip.id);
    this.loadRoadAlerts(trip.routeId, readOnly ? trip.scheduledDepartureUtc : undefined);
    this.loadRisk(trip.id);
    this.loadCopilotHistory(trip.id);
    this.loadContingencyHistory(trip.id);
    this.loadDescentStress(trip.id);
    this.loadSeats(trip.id);
  }

  loadRoutesAndSegments(): void {
    this.http.get<{ items: RouteItem[] }>('/api/v1/routes').subscribe({
      next: (res) => {
        this.routesList = res.items;
        this.availableSegments = res.items.flatMap((r) =>
          (r.segments || []).map((s) => ({ ...s, routeCode: r.code }))
        );
        if (!this.alertForm.segmentId && this.availableSegments.length > 0) {
          this.alertForm.segmentId = this.availableSegments[0].id;
        }
      },
    });
  }

  loadWeather(tripId: string): void {
    this.http.get<WeatherPayload>(`/api/v1/trips/${tripId}/weather`).subscribe({ next: (d) => (this.weatherData = d) });
  }

  refreshWeather(): void {
    if (!this.selectedTrip || this.blockIfReadOnly()) return;
    this.busy = true;
    this.http.post<WeatherPayload>(`/api/v1/trips/${this.selectedTrip.id}/weather-refreshes?force=true`, {}).subscribe({
      next: (d) => {
        this.weatherData = d;
        this.busy = false;
        this.infoMessage = 'Pronóstico actualizado con marcas de fuente y vigencia.';
        this.loadDescentStress(this.selectedTrip!.id);
      },
      error: (err) => this.handleError(err, 'No se pudo consultar el pronóstico.'),
    });
  }

  loadRoadAlerts(routeId: string, asOfUtc?: string): void {
    const query = asOfUtc
      ? `routeId=${routeId}&asOfUtc=${encodeURIComponent(asOfUtc)}`
      : `routeId=${routeId}`;
    this.http.get<{ items: RoadAlertItem[] }>(`/api/v1/road-alerts?${query}`).subscribe({
      next: (res) => (this.roadAlerts = res.items),
    });
  }

  createRoadAlert(): void {
    if (!this.alertForm.segmentId || this.blockIfReadOnly()) return;
    this.busy = true;
    const validUntilUtc = new Date(Date.now() + 6 * 3600 * 1000).toISOString();
    this.http.post('/api/v1/road-alerts', { ...this.alertForm, validUntilUtc }).subscribe({
      next: () => {
        this.busy = false;
        this.simulation = null;
        this.alertForm.description = '';
        this.infoMessage = this.alertForm.status === 'DESPEJADO'
          ? 'Tramo marcado como DESPEJADO y alertas previas cerradas.'
          : 'Alerta vial registrada.';
        if (this.selectedTrip) this.loadRoadAlerts(this.selectedTrip.routeId);
      },
      error: (err) => this.handleError(err, 'Error al registrar alerta vial.'),
    });
  }

  clearSegmentAlert(segmentId: string): void {
    if (this.blockIfReadOnly()) return;
    this.busy = true;
    const validUntilUtc = new Date(Date.now() + 6 * 3600 * 1000).toISOString();
    this.http
      .post('/api/v1/road-alerts', {
        segmentId,
        sourceName: 'OPERADOR_MANUAL',
        status: 'DESPEJADO',
        originType: 'OFICIAL_MANUAL',
        description: 'Tramo despejado por operador',
        validUntilUtc,
      })
      .subscribe({
        next: () => {
          this.busy = false;
          this.simulation = null;
          this.infoMessage = 'Tramo marcado como DESPEJADO y cierres previos cerrados.';
          if (this.selectedTrip) this.loadRoadAlerts(this.selectedTrip.routeId);
        },
        error: (err) => this.handleError(err, 'No se pudo marcar el tramo como despejado.'),
      });
  }

  syncOfficialSources(): void {
    if (!this.selectedTrip || this.blockIfReadOnly()) return;
    this.busy = true;
    this.http.post<OfficialSyncPayload>(`/api/v1/trips/${this.selectedTrip.id}/official-sources-sync`, {}).subscribe({
      next: (res) => {
        this.officialSync = res;
        this.busy = false;
        this.infoMessage = `Sincronización oficial: SENAMHI=${res.senamhiStatus} (${res.senamhiTotalCorridorStations} est.), MTC=${res.mtcStatus}, SUTRAN=${res.sutranApiStatus}, alertas nuevas=${res.generatedAlertsCount}.`;
        this.loadRoadAlerts(this.selectedTrip!.routeId);
      },
      error: (err) => this.handleError(err, 'No se pudieron consultar las fuentes oficiales.'),
    });
  }

  loadRisk(tripId: string): void {
    this.http.get<{ assessments: RiskAssessmentItem[] }>(`/api/v1/trips/${tripId}/risk-assessments`).subscribe({
      next: (res) => (this.latestRisk = res.assessments?.[0] || null),
    });
  }

  loadCopilotHistory(tripId: string): void {
    this.http.get<{ advisories: CopilotAdvisoryPayload[] }>(`/api/v1/trips/${tripId}/copilot-advisories`).subscribe({
      next: (res) => (this.copilotAdvisory = res.advisories?.[0] || null),
    });
  }

  loadContingencyHistory(tripId: string): void {
    this.http.get<{ decisions: ContingencyDecisionHistoryItem[] }>(`/api/v1/trips/${tripId}/contingency-history`).subscribe({
      next: (res) => (this.contingencyHistory = res.decisions || []),
    });
  }

  evaluateRisk(): void {
    if (!this.selectedTrip || this.blockIfReadOnly()) return;
    this.busy = true;
    this.http.post<RiskAssessmentItem>(`/api/v1/trips/${this.selectedTrip.id}/risk-assessments`, {}).subscribe({
      next: (res) => {
        this.latestRisk = res;
        this.busy = false;
        this.infoMessage = 'Evaluación experimental de riesgo registrada.';
      },
      error: (err) => this.handleError(err, 'Error al evaluar riesgo.'),
    });
  }

  generateCopilotAdvisory(): void {
    if (!this.selectedTrip || this.blockIfReadOnly()) return;
    this.busy = true;
    this.http.post<CopilotAdvisoryPayload>(`/api/v1/trips/${this.selectedTrip.id}/copilot-advisories`, {}).subscribe({
      next: (res) => {
        this.copilotAdvisory = res;
        this.busy = false;
        this.infoMessage = `Dictamen Copiloto IA generado (${res.provider} · ${res.model}).`;
      },
      error: (err) => this.handleError(err, 'No se pudo generar el dictamen del Copiloto IA.'),
    });
  }

  printVoucher(): void {
    window.print();
  }

  loadDescentStress(tripId: string): void {
    this.http.get<DescentStressResult>(`/api/v1/trips/${tripId}/descent-stress`).subscribe({
      next: (res) => (this.descentStress = res),
    });
  }

  runWhatIfDispatch(): void {
    if (!this.selectedTrip || this.blockIfReadOnly()) return;
    this.busy = true;
    this.http.post<WhatIfDispatchResult>(`/api/v1/trips/${this.selectedTrip.id}/what-if-dispatch`, {}).subscribe({
      next: (res) => {
        this.whatIfResult = res;
        this.busy = false;
        this.infoMessage = res.recommendedScenario
          ? `Ventana recomendada: ${res.recommendedScenario.routeCode} (${res.recommendedScenario.offsetMinutes >= 0 ? '+' : ''}${res.recommendedScenario.offsetMinutes} min, reducción ${res.riskReductionPct} pp).`
          : 'Escenarios contrafactuales evaluados.';
      },
      error: (err) => this.handleError(err, 'No se pudo ejecutar el análisis contrafactual.'),
    });
  }

  simulateContingency(): void {
    if (!this.selectedTrip || this.blockIfReadOnly()) return;
    this.busy = true;
    this.http
      .post<ContingencySimulation>(`/api/v1/trips/${this.selectedTrip.id}/contingency-simulations`, {
        delayScenariosMinutes: [30, 60],
      })
      .subscribe({
        next: (res) => {
          this.simulation = res;
          this.busy = false;
        },
        error: (err) => this.handleError(err, 'No se pudo evaluar escenarios de contingencia.'),
      });
  }

  confirmContingency(option: ContingencyOption): void {
    if (!this.selectedTrip || !this.simulation || this.blockIfReadOnly()) return;
    this.busy = true;
    this.http
      .post(`/api/v1/trips/${this.selectedTrip.id}/contingency-decisions`, {
        simulationId: this.simulation.simulationId,
        expectedTripVersion: this.simulation.affectedTripVersion,
        actionType: option.actionType,
        reserveBusId: option.reserveBusId || null,
        relocatedTripId: option.relocatedTripId || null,
        newDepartureUtc: option.suggestedDepartureUtc || null,
        rationale: this.copilotAdvisory?.justificacionAuditoria || 'Confirmación operativa desde panel AndesRoute Central',
      })
      .subscribe({
        next: () => {
          this.busy = false;
          this.infoMessage = 'Decisión de contingencia aplicada y auditada en transacción única.';
          this.simulation = null;
          this.loadTrips();
          this.loadParcels();
          if (this.selectedTrip) {
            this.loadSeats(this.selectedTrip.id);
            this.loadDescentStress(this.selectedTrip.id);
          }
        },
        error: (err) => this.handleError(err, 'Conflicto al confirmar contingencia; actualiza la evaluación.'),
      });
  }

  loadSeats(tripId: string): void {
    this.http.get<{ seats: TripSeatItem[] }>(`/api/v1/trips/${tripId}/seats`).subscribe({
      next: (res) => (this.seats = res.seats),
    });
  }

  selectSeat(seat: TripSeatItem): void {
    if (seat.status === 'DISPONIBLE') {
      this.saleForm.seatNumber = seat.seatNumber;
      this.regenerateIdempotencyKey();
      return;
    }
    if (seat.activeTicketId) {
      this.http.get<TicketSaleResult & { status: string }>(`/api/v1/tickets/${seat.activeTicketId}`).subscribe({
        next: (t) => {
          this.lastTicket = {
            saleId: t.saleId,
            ticketId: t.ticketId,
            ticketCode: t.ticketCode,
            seatNumber: t.seatNumber,
            amountPen: t.amountPen,
            ticketStatus: t.status,
            saleStatus: t.status === 'EMITIDO' ? 'VIGENTE' : 'ANULADA',
            passengerName: t.passengerName,
            idempotentReplay: false,
          };
          this.infoMessage = `Boleto ${t.ticketCode} consultado para el asiento #${t.seatNumber}.`;
        },
        error: (err) => this.handleError(err, 'No se pudo consultar el boleto del asiento.'),
      });
    }
  }

  regenerateIdempotencyKey(): void {
    this.saleForm.idempotencyKey = 'venta-web-' + Date.now();
  }

  loadPassengers(): void {
    this.http.get<{ items: PassengerItem[] }>('/api/v1/passengers?size=50').subscribe({
      next: (res) => {
        this.passengers = res.items;
        if (!this.saleForm.passengerId && res.items.length > 0) {
          this.saleForm.passengerId = res.items[0].id;
        }
      },
    });
  }

  createPassenger(): void {
    if (this.blockIfReadOnly()) return;
    this.busy = true;
    this.http.post<PassengerItem>('/api/v1/passengers', this.passengerForm).subscribe({
      next: (created) => {
        this.busy = false;
        this.passengerForm = { documentType: 'DNI', documentNumber: '', fullName: '' };
        this.saleForm.passengerId = created.id;
        this.infoMessage = `Pasajero ${created.fullName} registrado.`;
        this.loadPassengers();
      },
      error: (err) => this.handleError(err, 'No se pudo registrar al pasajero (verifica documento único).'),
    });
  }

  sellTicket(): void {
    if (!this.selectedTrip || this.blockIfReadOnly()) return;
    this.busy = true;
    const headers = new HttpHeaders({ 'Idempotency-Key': this.saleForm.idempotencyKey });
    this.http
      .post<TicketSaleResult>(
        '/api/v1/sales',
        {
          tripId: this.selectedTrip.id,
          seatNumber: this.saleForm.seatNumber,
          passengerId: this.saleForm.passengerId,
          amountPen: this.saleForm.amountPen,
        },
        { headers }
      )
      .subscribe({
        next: (res) => {
          this.lastTicket = res;
          this.busy = false;
          this.infoMessage = 'Venta procesada y boleto interno emitido.';
          this.loadSeats(this.selectedTrip!.id);
          this.loadTrips();
        },
        error: (err) => this.handleError(err, 'No se pudo completar la venta.'),
      });
  }

  cancelSale(saleId: string): void {
    if (this.blockIfReadOnly()) return;
    this.busy = true;
    this.http.post(`/api/v1/sales/${saleId}/cancel`, { reason: 'Anulación solicitada en ventanilla' }).subscribe({
      next: () => {
        this.busy = false;
        this.infoMessage = 'Venta anulada y asiento liberado.';
        this.lastTicket = null;
        if (this.selectedTrip) this.loadSeats(this.selectedTrip.id);
        this.loadTrips();
      },
      error: (err) => this.handleError(err, 'No se pudo anular la venta.'),
    });
  }

  loadParcels(): void {
    const q = this.parcelFilter ? `?trackingCode=${encodeURIComponent(this.parcelFilter)}` : '?size=50';
    this.http.get<{ items: ParcelItem[] }>(`/api/v1/parcels${q}`).subscribe({
      next: (res) => (this.parcels = res.items),
    });
  }

  createParcel(): void {
    if (!this.selectedTrip || this.blockIfReadOnly()) return;
    this.busy = true;
    this.http.post('/api/v1/parcels', { ...this.parcelForm, tripId: this.selectedTrip.id }).subscribe({
      next: () => {
        this.busy = false;
        this.parcelForm.senderName = '';
        this.parcelForm.recipientName = '';
        this.infoMessage = 'Encomienda registrada en estado RECIBIDA.';
        this.loadParcels();
        this.loadTrips();
      },
      error: (err) => this.handleError(err, 'Error al registrar encomienda.'),
    });
  }

  advanceParcel(id: string, targetStatus: string): void {
    const parcel = this.parcels.find((x) => x.id === id);
    if (parcel && this.isParcelTripReadOnly(parcel.tripId)) {
      this.infoMessage = 'Encomienda de viaje histórico en solo lectura.';
      return;
    }
    this.busy = true;
    this.http.post(`/api/v1/parcels/${id}/status-transitions`, { targetStatus, notes: 'Actualizado en panel AndesRoute' }).subscribe({
      next: () => {
        this.busy = false;
        this.infoMessage = 'Estado de encomienda actualizado a ' + targetStatus;
        this.loadParcels();
        this.loadTrips();
        if (this.selectedTrip) {
          this.loadDescentStress(this.selectedTrip.id);
        }
      },
      error: (err) => this.handleError(err, 'Transición de encomienda rechazada.'),
    });
  }

  saveActualTimes(): void {
    if (!this.selectedTrip || this.blockIfReadOnly()) return;
    this.busy = true;
    this.http.put(`/api/v1/trips/${this.selectedTrip.id}/actual-times`, this.actualTimesForm).subscribe({
      next: () => {
        this.busy = false;
        this.infoMessage = 'Horarios reales registrados para historial y reportes.';
        this.loadTrips();
      },
      error: (err) => this.handleError(err, 'No se pudieron guardar los horarios reales.'),
    });
  }

  createBus(): void {
    this.busy = true;
    this.http.post<BusItem>('/api/v1/buses', this.busForm).subscribe({
      next: (created) => {
        this.busy = false;
        this.busForm.plate = '';
        this.infoMessage = `Bus ${created.plate} incorporado a flota (solo ADMIN).`;
        this.loadReportsAndCatalogs();
      },
      error: (err) => this.handleError(err, 'Error al registrar bus (requiere rol ADMIN).'),
    });
  }

  createTrip(): void {
    this.busy = true;
    this.http.post<{ routeCode: string; enabledSeats: number }>('/api/v1/trips', this.tripForm).subscribe({
      next: (created) => {
        this.busy = false;
        this.infoMessage = `Viaje programado en ruta ${created.routeCode} con ${created.enabledSeats} asientos.`;
        this.loadTrips();
      },
      error: (err) => this.handleError(err, 'Error al programar viaje (requiere rol ADMIN).'),
    });
  }

  createUser(): void {
    this.busy = true;
    this.http.post<UserSummary>('/api/v1/users', this.userForm).subscribe({
      next: (created) => {
        this.busy = false;
        this.userForm = { username: '', fullName: '', role: 'OPERADOR', password: '' };
        this.infoMessage = `Usuario ${created.username} (${created.role}) creado por ADMIN.`;
        this.loadReportsAndCatalogs();
      },
      error: (err) => this.handleError(err, 'No se pudo crear el usuario (mínimo 8 caracteres de clave).'),
    });
  }

  testOperatorForbidden(): void {
    this.http
      .post('/api/v1/buses', {
        plate: 'TST-403',
        model: 'Prueba RBAC',
        seatCapacity: 30,
        cargoCapacityKg: 500,
        homeTerminalCode: 'LIM-YERB',
        turnaroundMinutes: 20,
      })
      .subscribe({
        next: () => {
          this.infoMessage = 'Bus creado.';
        },
        error: (err) => this.handleError(err, 'Bloqueado por rol en backend (403).'),
      });
  }

  loadReportsAndCatalogs(): void {
    const params = new URLSearchParams();
    if (this.reportFromUtc.trim()) params.set('fromUtc', this.reportFromUtc.trim());
    if (this.reportToUtc.trim()) params.set('toUtc', this.reportToUtc.trim());
    const qs = params.toString() ? `?${params.toString()}` : '';

    this.http.get<OperationsReport>(`/api/v1/reports/operations${qs}`).subscribe({
      next: (r) => (this.report = r),
      error: (err) => this.handleError(err, 'Rango de fechas inválido (usa formato ISO-8601 UTC).'),
    });
    this.http.get<ObservabilityReport>('/api/v1/reports/observability').subscribe({
      next: (obs) => (this.observability = obs),
      error: () => {},
    });
    this.http.get<RiskModelMetadata>('/api/v1/risk-model/metadata').subscribe({
      next: (m) => (this.modelMetadata = m),
      error: () => {},
    });
    this.http.get<{ items: AuditLogEntry[] }>('/api/v1/reports/audit-logs?limit=40').subscribe({
      next: (res) => (this.auditLogs = res.items || []),
      error: () => {},
    });
    this.http.get<{ items: BusItem[] }>('/api/v1/buses?size=50').subscribe({
      next: (b) => {
        this.buses = b.items;
        if (!this.tripForm.busId && b.items.length > 0) {
          this.tripForm.busId = b.items[0].id;
        }
      },
    });
    if (this.isAdmin) {
      this.http.get<{ items: UserSummary[] }>('/api/v1/users?size=50').subscribe({
        next: (u) => (this.usersList = u.items),
        error: () => {},
      });
    }
  }

  exportAuditCsv(): void {
    const headers = ['Seccion', 'FechaHora_PE', 'Usuario', 'Rol', 'Modulo', 'Accion_o_Indicador', 'Detalle'];
    const rows: unknown[][] = [
      ...(this.report
        ? [
            ['REPORTE_PEN', new Date().toISOString(), this.currentUser?.username || '', this.currentUser?.role || '', 'reportes', 'INGRESO_PASAJES_PEN', this.report.validTicketRevenuePen],
            ['REPORTE_PEN', new Date().toISOString(), this.currentUser?.username || '', this.currentUser?.role || '', 'reportes', 'INGRESO_ENCOMIENDAS_PEN', this.report.parcelRevenuePen],
            ['REPORTE_PEN', new Date().toISOString(), this.currentUser?.username || '', this.currentUser?.role || '', 'reportes', 'OCUPACION_PCT', this.report.occupancyPct],
          ]
        : []),
      ...this.auditLogs.map((a) => [
        'AUDITORIA',
        this.formatPeruTime(a.occurredAtUtc),
        a.actorUsername,
        a.actorRole,
        a.module,
        a.action,
        a.summary,
      ]),
    ];
    this.downloadCsv(`andesroute-auditoria-${new Date().toISOString().slice(0, 10)}.csv`, headers, rows);
  }

  exportTrainingDatasetCsv(): void {
    this.busy = true;
    this.http.get<{ count: number; minRecommendedRows: number; items: TrainingDatasetRow[] }>('/api/v1/risk-model/training-dataset').subscribe({
      next: (res) => {
        this.busy = false;
        const headers = [
          'routeCode',
          'scheduledDepartureUtc',
          'plannedDurationMinutes',
          'actualDelayMinutes',
          'delayed30',
          'delayed60',
          'maxPrecipitationMm',
          'maxPrecipitationProbabilityPct',
          'minTemperatureC',
          'maxWindKmh',
          'minVisibilityMeters',
        ];
        const rows = (res.items || []).map((item) => headers.map((h) => item[h as keyof TrainingDatasetRow]));
        this.downloadCsv(`andesroute-ml-dataset-${new Date().toISOString().slice(0, 10)}.csv`, headers, rows);
        this.infoMessage = `Dataset ML exportado: ${res.count} viajes reales completos sin PII (mínimo recomendado: ${res.minRecommendedRows}).`;
      },
      error: (err) => this.handleError(err, 'Solo ADMIN puede exportar el dataset de entrenamiento ML.'),
    });
  }

  private downloadCsv(filename: string, headers: string[], rows: unknown[][]): void {
    const esc = (v: unknown) => `"${String(v ?? '').replace(/"/g, '""')}"`;
    const csv = '\uFEFF' + [headers, ...rows].map((r) => r.map(esc).join(',')).join('\r\n');
    const blob = new Blob([csv], { type: 'text/csv;charset=utf-8;' });
    const url = URL.createObjectURL(blob);
    const link = document.createElement('a');
    link.href = url;
    link.download = filename;
    link.click();
    URL.revokeObjectURL(url);
  }

  get activeRouteSegments(): RouteSegment[] {
    if (!this.selectedTrip) return [];
    const route = this.routesList.find((r) => r.id === this.selectedTrip!.routeId);
    if (route?.segments?.length) {
      return route.segments;
    }
    return (this.weatherData?.observations || []).map((o) => ({
      id: o.segmentId,
      sequenceOrder: o.sequenceOrder,
      name: o.segmentName,
      checkpointName: o.checkpointName,
      latitude: o.latitude || 0,
      longitude: o.longitude || 0,
      elevationMasl: 1500,
    }));
  }

  get chartNodes(): ChartNode[] {
    const segs = this.activeRouteSegments;
    if (segs.length === 0) return [];
    const obsList = this.weatherData?.observations || [];
    const senList = this.officialSync?.senamhiMatchedStations || [];
    const maxElev = Math.max(...segs.map((s) => Number(s.elevationMasl || 0)));
    const nowMs = Date.now();

    return segs.map((seg, i) => {
      const elev = Number(seg.elevationMasl || 500);
      const x = Math.round(75 + (i * 770) / Math.max(1, segs.length - 1));
      const y = Math.max(26, Math.min(196, Math.round(200 - (elev / 5000) * 180)));
      const obs = obsList.find((o) => o.segmentId === seg.id || o.checkpointName === seg.checkpointName) || null;
      const alerts = this.roadAlerts.filter(
        (a) =>
          (this.isTripReadOnly || (a.active && (!a.validUntilUtc || new Date(a.validUntilUtc).getTime() > nowMs))) &&
          (a.segmentId === seg.id || a.checkpointName === seg.checkpointName)
      );
      const senamhi = senList.find((s) => s.segmentId === seg.id || s.checkpointName === seg.checkpointName) || null;

      let status: 'DESPEJADO' | 'PRECAUCION_CLIMA' | 'TRANSITO_RESTRINGIDO' | 'CERRADO' = 'DESPEJADO';
      if (alerts.some((a) => a.status === 'CERRADO')) {
        status = 'CERRADO';
      } else if (alerts.some((a) => a.status === 'TRANSITO_RESTRINGIDO')) {
        status = 'TRANSITO_RESTRINGIDO';
      } else if (
        obs &&
        (Number(obs.precipitationProbPct || 0) >= 60 ||
          (obs.temperatureC !== null && obs.temperatureC !== undefined && Number(obs.temperatureC) <= 3))
      ) {
        status = 'PRECAUCION_CLIMA';
      }

      const color =
        status === 'CERRADO'
          ? '#dc2626'
          : status === 'TRANSITO_RESTRINGIDO'
            ? '#ea580c'
            : status === 'PRECAUCION_CLIMA'
              ? '#0284c7'
              : '#059669';
      return {
        id: seg.id,
        sequenceOrder: seg.sequenceOrder || i + 1,
        checkpointName: seg.checkpointName,
        segmentName: seg.name,
        elevationMasl: elev,
        latitude: seg.latitude,
        longitude: seg.longitude,
        x,
        y,
        isPeak: elev === maxElev,
        obs,
        alerts,
        senamhi,
        status,
        color,
      };
    });
  }

  get chartLinePath(): string {
    const nodes = this.chartNodes;
    if (nodes.length === 0) return '';
    return nodes.map((n, i) => `${i === 0 ? 'M' : 'L'} ${n.x} ${n.y}`).join(' ');
  }

  get chartAreaPath(): string {
    const line = this.chartLinePath;
    if (!line) return '';
    const nodes = this.chartNodes;
    return `${line} L ${nodes[nodes.length - 1].x} 200 L ${nodes[0].x} 200 Z`;
  }

  get peakChartNode(): ChartNode | null {
    const nodes = this.chartNodes;
    return nodes.find((n) => n.isPeak) || nodes[0] || null;
  }

  get selectedChartNode(): ChartNode | null {
    const nodes = this.chartNodes;
    if (nodes.length === 0) return null;
    if (this.selectedSegmentId) {
      const found = nodes.find((n) => n.id === this.selectedSegmentId);
      if (found) return found;
    }
    return this.peakChartNode;
  }

  selectChartNode(node: ChartNode): void {
    this.selectedSegmentId = node.id;
    this.alertForm.segmentId = node.id;
  }

  badgeClass(status: string): string {
    if (status === 'VIGENTE' || status === 'OK' || status === 'REAL' || status === 'CONECTADO' || status === 'SEGURO' || status === 'ASCENSO') {
      return 'bg-emerald-100 text-emerald-900';
    }
    if (status === 'POR_VERIFICAR' || status === 'PROTEGIDO_WAF_202' || status === 'PRECAUCION') {
      return 'bg-amber-100 text-amber-900';
    }
    return 'bg-rose-100 text-rose-900';
  }

  formatPeruTime(isoUtc: string): string {
    if (!isoUtc) return '-';
    return new Intl.DateTimeFormat('es-PE', {
      timeZone: 'America/Lima',
      dateStyle: 'short',
      timeStyle: 'short',
    }).format(new Date(isoUtc));
  }

  private handleError(err: HttpErrorResponse, fallback: string): void {
    this.busy = false;
    this.errorCode = err.status;
    this.errorMessage = err.error?.detail || fallback;
  }
}
