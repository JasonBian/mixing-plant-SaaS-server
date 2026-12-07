-- MySQL 8. Apply after asphalt_mes.sql and asphalt_mes_station.sql.
CREATE TABLE IF NOT EXISTS asphalt_mes_recipe_delivery (
  seq BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
  tenant_id VARCHAR(20) NOT NULL, id CHAR(36) NOT NULL, facility_id BIGINT NOT NULL, recipe_id CHAR(36) NOT NULL,
  status VARCHAR(16) NOT NULL, formula JSON NOT NULL, readback JSON,
  requested_by BIGINT NOT NULL, requested_at DATETIME NOT NULL, replied_by BIGINT, replied_at DATETIME,
  cancelled_by BIGINT, cancelled_at DATETIME,
  UNIQUE KEY (tenant_id,id), KEY (tenant_id,facility_id,seq), KEY (tenant_id,recipe_id,seq),
  FOREIGN KEY (tenant_id,recipe_id) REFERENCES asphalt_mes_recipe (tenant_id,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS asphalt_mes_scale_event (
  tenant_id VARCHAR(20) NOT NULL, facility_id BIGINT NOT NULL,
  event_id VARCHAR(100) COLLATE utf8mb4_bin NOT NULL, payload_hash CHAR(64) NOT NULL,
  direction VARCHAR(3) NOT NULL, ticket_id CHAR(36) NOT NULL, task_id CHAR(36),
  received_at DATETIME NOT NULL, received_by BIGINT NOT NULL,
  PRIMARY KEY (tenant_id,facility_id,event_id), KEY (tenant_id,direction,ticket_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
