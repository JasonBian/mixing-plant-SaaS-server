-- MySQL 8. Apply after asphalt_mes.sql. Adds station operations to existing databases.
CREATE TABLE IF NOT EXISTS asphalt_mes_directory (
  tenant_id VARCHAR(20) NOT NULL, kind VARCHAR(16) NOT NULL, code VARCHAR(48) NOT NULL,
  name VARCHAR(160) NOT NULL, contact VARCHAR(80), phone VARCHAR(32), fleet_code VARCHAR(48),
  rate_per_tonne DECIMAL(12,4), note VARCHAR(500), active BOOLEAN NOT NULL,
  created_by BIGINT NOT NULL, created_at DATETIME NOT NULL, updated_by BIGINT NOT NULL, updated_at DATETIME NOT NULL,
  PRIMARY KEY (tenant_id,kind,code), KEY (tenant_id,kind,active,name)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS asphalt_mes_inbound (
  tenant_id VARCHAR(20) NOT NULL, id CHAR(36) NOT NULL, ticket_no VARCHAR(80) NOT NULL,
  facility_id BIGINT NOT NULL, material_id BIGINT NOT NULL, material_name VARCHAR(160) NOT NULL,
  supplier_code VARCHAR(48) NOT NULL, supplier VARCHAR(160) NOT NULL, vehicle VARCHAR(32) NOT NULL, driver VARCHAR(80),
  lot_no VARCHAR(100) NOT NULL, status VARCHAR(16) NOT NULL,
  gross_kg DECIMAL(15,3), tare_kg DECIMAL(15,3), net_kg DECIMAL(15,3),
  gross_by BIGINT, gross_at DATETIME, gross_event_id VARCHAR(100) COLLATE utf8mb4_bin,
  tare_by BIGINT, tare_at DATETIME, tare_event_id VARCHAR(100) COLLATE utf8mb4_bin,
  created_by BIGINT NOT NULL, created_at DATETIME NOT NULL, ended_by BIGINT, ended_at DATETIME, end_note VARCHAR(500),
  active_vehicle VARCHAR(32) GENERATED ALWAYS AS (CASE WHEN status IN ('QUEUED','GROSSED','WEIGHED') THEN vehicle END) STORED,
  PRIMARY KEY (tenant_id,id), UNIQUE KEY (tenant_id,ticket_no), UNIQUE KEY (tenant_id,active_vehicle),
  UNIQUE KEY (tenant_id,gross_event_id), UNIQUE KEY (tenant_id,tare_event_id),
  KEY (tenant_id,facility_id,status), KEY (tenant_id,created_at), KEY (tenant_id,status,ended_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS asphalt_mes_plate_correction (
  tenant_id VARCHAR(20) NOT NULL, id CHAR(36) NOT NULL, direction VARCHAR(8) NOT NULL,
  ticket_id CHAR(36) NOT NULL, original_vehicle VARCHAR(32) NOT NULL, corrected_vehicle VARCHAR(32) NOT NULL,
  reason VARCHAR(500) NOT NULL, changed_by BIGINT NOT NULL, changed_at DATETIME NOT NULL,
  PRIMARY KEY (tenant_id,id), KEY (tenant_id,direction,ticket_id,changed_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS asphalt_mes_print_issue (
  tenant_id VARCHAR(20) NOT NULL, direction VARCHAR(8) NOT NULL, ticket_id CHAR(36) NOT NULL,
  issue_no INT NOT NULL, reason VARCHAR(500), issued_by BIGINT NOT NULL, issued_at DATETIME NOT NULL,
  PRIMARY KEY (tenant_id,direction,ticket_id,issue_no), KEY (tenant_id,issued_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS asphalt_mes_order (
  tenant_id VARCHAR(20) NOT NULL, id CHAR(36) NOT NULL, order_no VARCHAR(64) NOT NULL,
  contract_no VARCHAR(100), customer VARCHAR(160) NOT NULL, project VARCHAR(160) NOT NULL, destination VARCHAR(160) NOT NULL,
  mix_id BIGINT NOT NULL, mix_name VARCHAR(160) NOT NULL, ordered_kg DECIMAL(15,3) NOT NULL, requested_at DATETIME NOT NULL,
  status VARCHAR(16) NOT NULL, created_by BIGINT NOT NULL, created_at DATETIME NOT NULL,
  changed_by BIGINT NOT NULL, changed_at DATETIME NOT NULL, decision_note VARCHAR(500),
  PRIMARY KEY (tenant_id,id), UNIQUE KEY (tenant_id,order_no), KEY (tenant_id,status,requested_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS asphalt_mes_order_task (
  tenant_id VARCHAR(20) NOT NULL, order_id CHAR(36) NOT NULL, task_id CHAR(36) NOT NULL,
  PRIMARY KEY (tenant_id,task_id), KEY (tenant_id,order_id),
  FOREIGN KEY (tenant_id,order_id) REFERENCES asphalt_mes_order (tenant_id,id),
  FOREIGN KEY (tenant_id,task_id) REFERENCES asphalt_mes_task (tenant_id,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS asphalt_mes_transfer (
  tenant_id VARCHAR(20) NOT NULL, id CHAR(36) NOT NULL, task_id CHAR(36) NOT NULL,
  replacement_recipe_id CHAR(36) NOT NULL, replacement_task_id CHAR(36),
  reason VARCHAR(500) NOT NULL, status VARCHAR(16) NOT NULL, review_note VARCHAR(500),
  created_by BIGINT NOT NULL, created_at DATETIME NOT NULL, reviewed_by BIGINT, reviewed_at DATETIME,
  PRIMARY KEY (tenant_id,id), KEY (tenant_id,task_id,status),
  FOREIGN KEY (tenant_id,task_id) REFERENCES asphalt_mes_task (tenant_id,id),
  FOREIGN KEY (tenant_id,replacement_task_id) REFERENCES asphalt_mes_task (tenant_id,id),
  FOREIGN KEY (tenant_id,replacement_recipe_id) REFERENCES asphalt_mes_recipe (tenant_id,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS asphalt_mes_return (
  tenant_id VARCHAR(20) NOT NULL, id CHAR(36) NOT NULL, ticket_id CHAR(36) NOT NULL,
  reference_no VARCHAR(80) NOT NULL, returned_kg DECIMAL(15,3) NOT NULL, reason VARCHAR(500) NOT NULL,
  evidence_no VARCHAR(160) NOT NULL, status VARCHAR(16) NOT NULL, review_note VARCHAR(500),
  created_by BIGINT NOT NULL, created_at DATETIME NOT NULL, reviewed_by BIGINT, reviewed_at DATETIME,
  PRIMARY KEY (tenant_id,id), UNIQUE KEY (tenant_id,reference_no), KEY (tenant_id,ticket_id,status),
  KEY (tenant_id,status,reviewed_at), FOREIGN KEY (tenant_id,ticket_id) REFERENCES asphalt_mes_ticket (tenant_id,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS asphalt_mes_stocktake (
  tenant_id VARCHAR(20) NOT NULL, id CHAR(36) NOT NULL, reference_no VARCHAR(100) NOT NULL,
  material_id BIGINT NOT NULL, material_name VARCHAR(160) NOT NULL,
  ledger_kg DECIMAL(15,3) NOT NULL, counted_kg DECIMAL(15,3) NOT NULL,
  delta_kg DECIMAL(15,3) NOT NULL, note VARCHAR(500) NOT NULL, created_by BIGINT NOT NULL, created_at DATETIME NOT NULL,
  PRIMARY KEY (tenant_id,id), UNIQUE KEY (tenant_id,reference_no,material_id), KEY (tenant_id,created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS asphalt_mes_transport_terms (
  tenant_id VARCHAR(20) NOT NULL, ticket_id CHAR(36) NOT NULL,
  fleet_code VARCHAR(48), fleet_name VARCHAR(160), rate_code VARCHAR(48),
  rate_name VARCHAR(160), rate_per_tonne DECIMAL(12,4),
  created_by BIGINT NOT NULL, created_at DATETIME NOT NULL,
  PRIMARY KEY (tenant_id,ticket_id), FOREIGN KEY (tenant_id,ticket_id) REFERENCES asphalt_mes_ticket (tenant_id,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

INSERT INTO sys_menu (menu_id,menu_name,parent_id,order_num,path,component,menu_type,perms,icon,create_time)
VALUES
 (62100,'地磅管理',62000,5,'weighbridge','stirstation/asphaltmes/WeighbridgeDesk','C','asphaltmes:weigh:view','list',NOW()),
 (62101,'进厂称重和入库',62100,1,'#',NULL,'F','asphaltmes:weigh:inbound','#',NOW()),
 (62102,'磅单打印及补打',62100,2,'#',NULL,'F','asphaltmes:weigh:print','#',NOW()),
 (62110,'订单、退货与转线',62000,6,'orders','stirstation/asphaltmes/OrderDesk','C','asphaltmes:order:view','shopping',NOW()),
 (62111,'登记与排产',62110,1,'#',NULL,'F','asphaltmes:order:write','#',NOW()),
 (62112,'审核与结案',62110,2,'#',NULL,'F','asphaltmes:order:review','#',NOW()),
 (62120,'站场档案',62000,7,'directory','stirstation/asphaltmes/DirectoryDesk','C','asphaltmes:directory:view','peoples',NOW()),
 (62121,'更新站场档案',62120,1,'#',NULL,'F','asphaltmes:directory:write','#',NOW()),
 (62130,'盘库与经营报表',62000,8,'reports','stirstation/asphaltmes/StationReports','C','asphaltmes:report:view','chart',NOW()),
 (62131,'确认实盘库存',62130,1,'#',NULL,'F','asphaltmes:report:stocktake','#',NOW())
ON DUPLICATE KEY UPDATE menu_id=sys_menu.menu_id;
