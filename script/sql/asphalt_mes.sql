-- MySQL 8. Apply after ry_vue_5.X.sql. Existing stirstation tables are retained.
CREATE TABLE IF NOT EXISTS stirstation_facility (
  id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY, tenant_id VARCHAR(20) NOT NULL,
  facility_number VARCHAR(100), facility_name VARCHAR(160), facility_specification VARCHAR(100),
  facility_identifier VARCHAR(100), create_dept BIGINT, create_by BIGINT, create_time DATETIME,
  update_by BIGINT, update_time DATETIME, KEY (tenant_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE IF NOT EXISTS stirstation_materials (
  id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY, tenant_id VARCHAR(20) NOT NULL,
  materials_type VARCHAR(100), materials_name VARCHAR(160), specification_type VARCHAR(100),
  purpose VARCHAR(255), create_dept BIGINT, create_by BIGINT, create_time DATETIME,
  update_by BIGINT, update_time DATETIME, KEY (tenant_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE IF NOT EXISTS stirstation_hybridmateria (
  id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY, tenant_id VARCHAR(20) NOT NULL,
  hybridmateria_name VARCHAR(160), create_dept BIGINT, create_by BIGINT, create_time DATETIME,
  update_by BIGINT, update_time DATETIME, KEY (tenant_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS asphalt_mes_recipe (
  tenant_id VARCHAR(20) NOT NULL, id CHAR(36) NOT NULL,
  code VARCHAR(48) NOT NULL, revision INT NOT NULL, facility_id BIGINT NOT NULL,
  facility_name VARCHAR(160) NOT NULL, mix_id BIGINT NOT NULL, mix_name VARCHAR(160) NOT NULL,
  temp_min DECIMAL(6,2) NOT NULL, temp_max DECIMAL(6,2) NOT NULL,
  components JSON NOT NULL, status VARCHAR(16) NOT NULL,
  created_by BIGINT NOT NULL, created_at DATETIME NOT NULL, updated_by BIGINT, updated_at DATETIME, published_by BIGINT, published_at DATETIME,
  retired_by BIGINT, retired_at DATETIME,
  PRIMARY KEY (tenant_id,id), UNIQUE KEY (tenant_id,facility_id,code,revision),
  KEY (tenant_id,status,created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS asphalt_mes_task (
  tenant_id VARCHAR(20) NOT NULL, id CHAR(36) NOT NULL, order_no VARCHAR(64) NOT NULL,
  customer VARCHAR(160) NOT NULL, project VARCHAR(160) NOT NULL, destination VARCHAR(160) NOT NULL,
  recipe_id CHAR(36) NOT NULL, facility_id BIGINT NOT NULL, planned_at DATETIME NOT NULL,
  planned_kg DECIMAL(15,3) NOT NULL, status VARCHAR(16) NOT NULL,
  created_by BIGINT NOT NULL, created_at DATETIME NOT NULL, started_by BIGINT, started_at DATETIME,
  ended_by BIGINT, ended_at DATETIME, end_note VARCHAR(500),
  running_facility_id BIGINT GENERATED ALWAYS AS (CASE WHEN status='RUNNING' THEN facility_id END) STORED,
  PRIMARY KEY (tenant_id,id), UNIQUE KEY (tenant_id,order_no), UNIQUE KEY (tenant_id,running_facility_id),
  KEY (tenant_id,facility_id,status), KEY (tenant_id,planned_at),
  FOREIGN KEY (tenant_id,recipe_id) REFERENCES asphalt_mes_recipe (tenant_id,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS asphalt_mes_batch (
  tenant_id VARCHAR(20) NOT NULL, id CHAR(36) NOT NULL, task_id CHAR(36) NOT NULL, facility_id BIGINT NOT NULL,
  event_id VARCHAR(100) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL,
  batch_no VARCHAR(80) NOT NULL, payload_hash CHAR(64) NOT NULL,
  source VARCHAR(16) NOT NULL, produced_at DATETIME NOT NULL, output_kg DECIMAL(15,3) NOT NULL,
  temperature DECIMAL(6,2) NOT NULL, readings JSON NOT NULL, process_pass BOOLEAN NOT NULL,
  created_by BIGINT NOT NULL, created_at DATETIME NOT NULL,
  PRIMARY KEY (tenant_id,id), UNIQUE KEY (tenant_id,facility_id,event_id),
  UNIQUE KEY (tenant_id,task_id,batch_no), KEY (tenant_id,task_id,produced_at), KEY (tenant_id,produced_at),
  FOREIGN KEY (tenant_id,task_id) REFERENCES asphalt_mes_task (tenant_id,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS asphalt_mes_inspection (
  tenant_id VARCHAR(20) NOT NULL, batch_id CHAR(36) NOT NULL, result VARCHAR(10) NOT NULL,
  sample_no VARCHAR(80) NOT NULL, report_no VARCHAR(120) NOT NULL, note VARCHAR(500) NOT NULL,
  created_by BIGINT NOT NULL, created_at DATETIME NOT NULL,
  PRIMARY KEY (tenant_id,batch_id),
  FOREIGN KEY (tenant_id,batch_id) REFERENCES asphalt_mes_batch (tenant_id,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS asphalt_mes_ticket (
  tenant_id VARCHAR(20) NOT NULL, id CHAR(36) NOT NULL, task_id CHAR(36) NOT NULL,
  ticket_no VARCHAR(80) NOT NULL, vehicle VARCHAR(32) NOT NULL, driver VARCHAR(80) NOT NULL,
  status VARCHAR(16) NOT NULL, tare_kg DECIMAL(15,3), gross_kg DECIMAL(15,3), net_kg DECIMAL(15,3),
  created_by BIGINT NOT NULL, created_at DATETIME NOT NULL,
  tare_by BIGINT, tare_at DATETIME, tare_event_id VARCHAR(100) COLLATE utf8mb4_bin,
  gross_by BIGINT, gross_at DATETIME, gross_event_id VARCHAR(100) COLLATE utf8mb4_bin,
  ended_by BIGINT, ended_at DATETIME, cancel_note VARCHAR(500),
  active_vehicle VARCHAR(32) GENERATED ALWAYS AS (CASE WHEN status IN ('QUEUED','TARED','WEIGHED') THEN vehicle END) STORED,
  PRIMARY KEY (tenant_id,id), UNIQUE KEY (tenant_id,ticket_no), UNIQUE KEY (tenant_id,active_vehicle),
  UNIQUE KEY (tenant_id,tare_event_id), UNIQUE KEY (tenant_id,gross_event_id),
  KEY (tenant_id,task_id,created_at), KEY (tenant_id,task_id,status), KEY (tenant_id,created_at), KEY (tenant_id,status,ended_at),
  FOREIGN KEY (tenant_id,task_id) REFERENCES asphalt_mes_task (tenant_id,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS asphalt_mes_allocation (
  tenant_id VARCHAR(20) NOT NULL, ticket_id CHAR(36) NOT NULL, batch_id CHAR(36) NOT NULL,
  allocated_kg DECIMAL(15,3) NOT NULL,
  PRIMARY KEY (tenant_id,ticket_id,batch_id), KEY (tenant_id,batch_id),
  FOREIGN KEY (tenant_id,ticket_id) REFERENCES asphalt_mes_ticket (tenant_id,id),
  FOREIGN KEY (tenant_id,batch_id) REFERENCES asphalt_mes_batch (tenant_id,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS asphalt_mes_stock (
  tenant_id VARCHAR(20) NOT NULL, id CHAR(36) NOT NULL, material_id BIGINT NOT NULL, material_name VARCHAR(160) NOT NULL,
  delta_kg DECIMAL(15,3) NOT NULL, reference_no VARCHAR(100) NOT NULL,
  source VARCHAR(16) NOT NULL, batch_id CHAR(36), supplier VARCHAR(160), note VARCHAR(500),
  created_by BIGINT NOT NULL, created_at DATETIME NOT NULL,
  PRIMARY KEY (tenant_id,id), UNIQUE KEY (tenant_id,source,reference_no,material_id),
  KEY (tenant_id,material_id,created_at), KEY (tenant_id,source,created_at), KEY (tenant_id,created_at),
  FOREIGN KEY (tenant_id,batch_id) REFERENCES asphalt_mes_batch (tenant_id,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS asphalt_mes_device_access (
  tenant_id VARCHAR(20) NOT NULL, facility_id BIGINT NOT NULL, user_id BIGINT NOT NULL,
  PRIMARY KEY (tenant_id,facility_id,user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- Menus are shared with RuoYi. Grant only the required actions when configuring roles.
-- This script does not modify existing menu or role assignments.
INSERT INTO sys_menu (menu_id,menu_name,parent_id,order_num,path,component,menu_type,perms,icon,create_time)
VALUES
 (62000,'沥青站 MES',0,8,'asphalt-station',NULL,'M','','dashboard',NOW()),
 (62001,'生产工作台',62000,1,'execution','stirstation/asphaltmes/index','C','asphaltmes:workbench:view','dashboard',NOW()),
 (62002,'编制配合比',62001,1,'#',NULL,'F','asphaltmes:recipe:write','#',NOW()),
 (62003,'发布与停用配合比',62001,2,'#',NULL,'F','asphaltmes:recipe:publish','#',NOW()),
 (62004,'计划及生产调度',62001,3,'#',NULL,'F','asphaltmes:task:write','#',NOW()),
 (62005,'人工盘次录入',62001,4,'#',NULL,'F','asphaltmes:batch:write','#',NOW()),
 (62006,'质检结论',62001,5,'#',NULL,'F','asphaltmes:quality:write','#',NOW()),
 (62007,'车辆调度及过磅',62001,6,'#',NULL,'F','asphaltmes:ticket:write','#',NOW()),
 (62008,'出厂放行',62001,7,'#',NULL,'F','asphaltmes:ticket:release','#',NOW()),
 (62009,'设备接口采集',62001,8,'#',NULL,'F','asphaltmes:device:ingest','#',NOW()),
 (62010,'材料入库与盘点',62001,9,'#',NULL,'F','asphaltmes:stock:write','#',NOW()),
 (62020,'生产设备',62000,2,'equipment','stirstation/facility/index','C','facility:facility:list','build',NOW()),
 (62021,'设备查询',62020,1,'#',NULL,'F','facility:facility:query','#',NOW()),
 (62022,'设备新增',62020,2,'#',NULL,'F','facility:facility:add','#',NOW()),
 (62023,'设备修改',62020,3,'#',NULL,'F','facility:facility:edit','#',NOW()),
 (62030,'原料档案',62000,3,'materials','stirstation/materials/index','C','materials:materials:list','list',NOW()),
 (62031,'原料查询',62030,1,'#',NULL,'F','materials:materials:query','#',NOW()),
 (62032,'原料新增',62030,2,'#',NULL,'F','materials:materials:add','#',NOW()),
 (62033,'原料修改',62030,3,'#',NULL,'F','materials:materials:edit','#',NOW()),
 (62040,'混合料档案',62000,4,'mixtures','stirstation/hybridmateria/index','C','hybridmateria:hybridmateria:list','list',NOW()),
 (62041,'混合料查询',62040,1,'#',NULL,'F','hybridmateria:hybridmateria:query','#',NOW()),
 (62042,'混合料新增',62040,2,'#',NULL,'F','hybridmateria:hybridmateria:add','#',NOW()),
 (62043,'混合料修改',62040,3,'#',NULL,'F','hybridmateria:hybridmateria:edit','#',NOW())
ON DUPLICATE KEY UPDATE menu_id=sys_menu.menu_id;
