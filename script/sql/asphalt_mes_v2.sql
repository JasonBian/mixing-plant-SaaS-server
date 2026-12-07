-- MySQL 8. Apply after asphalt_mes.sql, asphalt_mes_station.sql and asphalt_mes_device.sql.
-- Adds alert center, configurable station shifts/stock policy, silo/low-stock thresholds,
-- and optional inspection attachment URL. Safe to re-run.

CREATE TABLE IF NOT EXISTS asphalt_mes_alert (
  tenant_id VARCHAR(20) NOT NULL,
  id CHAR(36) NOT NULL,
  category VARCHAR(32) NOT NULL,
  severity VARCHAR(16) NOT NULL,
  facility_id BIGINT,
  ref_type VARCHAR(24) NOT NULL,
  ref_id VARCHAR(64) NOT NULL,
  title VARCHAR(160) NOT NULL,
  detail VARCHAR(500) NOT NULL,
  status VARCHAR(16) NOT NULL,
  created_at DATETIME NOT NULL,
  ack_by BIGINT,
  ack_at DATETIME,
  ack_note VARCHAR(500),
  PRIMARY KEY (tenant_id, id),
  KEY (tenant_id, status, created_at),
  KEY (tenant_id, category, created_at),
  KEY (tenant_id, ref_type, ref_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS asphalt_mes_station_config (
  tenant_id VARCHAR(20) NOT NULL PRIMARY KEY,
  shift_mode VARCHAR(24) NOT NULL DEFAULT 'THREE_SHIFT',
  allow_negative_stock BOOLEAN NOT NULL DEFAULT TRUE,
  updated_by BIGINT NOT NULL,
  updated_at DATETIME NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS asphalt_mes_material_threshold (
  tenant_id VARCHAR(20) NOT NULL,
  material_id BIGINT NOT NULL,
  silo_name VARCHAR(80),
  min_kg DECIMAL(15,3) NOT NULL DEFAULT 0.000,
  updated_by BIGINT NOT NULL,
  updated_at DATETIME NOT NULL,
  PRIMARY KEY (tenant_id, material_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- Optional inspection report attachment URL (idempotent column addition for MySQL 8).
SET @col_exists := (
  SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE()
    AND TABLE_NAME = 'asphalt_mes_inspection'
    AND COLUMN_NAME = 'attachment_url'
);
SET @ddl := IF(@col_exists = 0,
  'ALTER TABLE asphalt_mes_inspection ADD COLUMN attachment_url VARCHAR(500) NULL AFTER note',
  'SELECT 1');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;
