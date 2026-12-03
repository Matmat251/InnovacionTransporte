-- Migración V6: Cancelación de encomiendas (CANCELADA) y cancelación/reubicación de viajes en contingencias.
DROP INDEX IF EXISTS idx_parcels_trip_status;
ALTER TABLE parcels ADD COLUMN status_v6 VARCHAR(24);
UPDATE parcels SET status_v6 = status;
ALTER TABLE parcels DROP COLUMN status;
ALTER TABLE parcels RENAME COLUMN status_v6 TO status;
ALTER TABLE parcels ALTER COLUMN status SET NOT NULL;
ALTER TABLE parcels ADD CONSTRAINT chk_parcels_status CHECK (status IN ('RECIBIDA', 'EN_TRANSPORTE', 'ENTREGADA', 'CANCELADA'));
CREATE INDEX idx_parcels_trip_status ON parcels(trip_id, status);

ALTER TABLE parcel_status_history ADD COLUMN to_status_v6 VARCHAR(24);
UPDATE parcel_status_history SET to_status_v6 = to_status;
ALTER TABLE parcel_status_history DROP COLUMN to_status;
ALTER TABLE parcel_status_history RENAME COLUMN to_status_v6 TO to_status;
ALTER TABLE parcel_status_history ALTER COLUMN to_status SET NOT NULL;
ALTER TABLE parcel_status_history ADD CONSTRAINT chk_parcel_history_to_status CHECK (to_status IN ('RECIBIDA', 'EN_TRANSPORTE', 'ENTREGADA', 'CANCELADA'));

ALTER TABLE contingency_decisions ADD COLUMN action_type_v6 VARCHAR(32);
UPDATE contingency_decisions SET action_type_v6 = action_type;
ALTER TABLE contingency_decisions DROP COLUMN action_type;
ALTER TABLE contingency_decisions RENAME COLUMN action_type_v6 TO action_type;
ALTER TABLE contingency_decisions ALTER COLUMN action_type SET NOT NULL;
ALTER TABLE contingency_decisions ADD CONSTRAINT chk_contingency_action_type CHECK (action_type IN ('MANTENER_PLAN', 'ASIGNAR_BUS_RESERVA', 'REPROGRAMAR', 'CANCELAR_VIAJE', 'CANCELAR_Y_REUBICAR'));
ALTER TABLE contingency_decisions ADD COLUMN relocated_trip_id UUID REFERENCES trips(id);
