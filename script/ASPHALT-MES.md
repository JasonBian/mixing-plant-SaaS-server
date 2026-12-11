# 沥青搅拌站 MES

## 业务流程

1. 在「生产设备、原料档案、混合料档案」维护本租户的设备和材料。一个 RuoYi 租户代表一个站点，站内可有多条生产线。
2. 在「沥青站 MES → 生产工作台 → 配合比版本」编制仓位、目标质量占比、允许偏差和出料温度限值。目标质量占比之和为 100%。审核员核对并发布。编制人和最后修改人不能发布同一版本。发布后修改必须创建新版本。
3. 调度员填写生产单号、客户、工程、交货地点、计划时间和重量，绑定设备、混合料和配合比版本。开工时校验版本仍可用，同设备同一时间只允许一个生产中任务。已经开工的任务保留原版本。
4. 设备网关或操作员录入出料盘次、温度、出料重量和各仓实称重量。系统按实称总重量计算各仓质量占比，保存每仓的目标、实测、偏差和结果。实际消耗扣减原料库存，来料凭磅单入库，盘点差额另记流水。
5. 质检员填写样品号、报告编号、结论和记录。温度或配料比例超限的盘次仅允许登记不合格，未检盘次不能发货。样品、报告及待处置成品需与站内实物和原始报告对应。
6. 调度员登记车辆和司机，生成磅单。称重员先录皮重，再录毛重。放行员核对实际装载盘次，选择本任务已质检合格的批次。系统按所选盘次的出料时间由早到晚分配净重量，生成可打印出厂单。余量不足时整单拦截。磅单详情可追到样品和质检报告。
7. 所有盘次须录入质检，所有磅单须放行或作废，任务方可完工。计划和实产存在差额、合格料未发完或有不合格料时，须记录处置说明。库存按站点、原料核算，负余额保留实际生产事实并显示在台账中。

重量统一用 kg，精度 0.001 kg。温度用 ℃，占比偏差用百分点。站点作业时间统一为北京时间。配合比比例以各仓实称总量为分母。出料重量是设备或操作员另行记录的计量值，用于成品分配。

流程参考「路桥」目录中的生产计划和任务、产品配方审核、调度列表、地磅历史及材料出入库。基础档案继续使用现有 RuoYi 搅拌站模块，固定仓位的旧配合比和旧任务保留原表。新作业从审核发布后的沥青配合比开始。

工作台「生产日报」以北京时间按天汇总各任务的计划量、实产量、出厂放行量、生产盘数及放行车辆数。计划按预计开工日计算，实产按出料日计算，发货按出厂放行日计算。可从日报直接打开原任务核对盘次和磅单。

参见 [路桥功能逐项对照与站场操作说明](ASPHALT-MES-LUQIAO.md)。

## 安装与授权

1. 使用项目现有 JDK 17、RuoYi、MySQL 8 和 Redis。新环境按原项目初始化应用数据库和所启用的工作流、任务调度模块。已有环境部署前核对数据库备份、账号权限和版本。
2. 在目标应用库依次执行 [asphalt_mes.sql](sql/asphalt_mes.sql)、[站场增量迁移](sql/asphalt_mes_station.sql)、[设备接口增量迁移](sql/asphalt_mes_device.sql) 和 [v2 告警与站点配置迁移](sql/asphalt_mes_v2.sql)。基础脚本创建 MES 表、补齐全新安装所需的三张搅拌站档案表并登记菜单，已有档案表须具备脚本中使用的同名字段及 tenant_id。部署前核对菜单编号 62000–62043 和 62100–62131 是否与既有菜单兼容。上述脚本均可幂等重跑，保留已有数据和授权。
3. 生产部署前运行 `bash script/bin/gen-prod-secrets.sh` 生成强随机密码、JWT 密钥和前后端配套的 RSA-2048 密钥，并按 [docker/.env.example](docker/.env.example) 写入 `script/docker/.env` 及前端 `.env.production.local`。后端从 server 仓库执行 `mvn -Pprod -pl ruoyi-admin -am -DskipTests package`（务必显式指定 `-Pprod`）。前端从 UI 仓库执行 `npm run build:prod`。按 [docker/docker-compose.yml](docker/docker-compose.yml) 与 [docker/nginx/conf/nginx.conf](docker/nginx/conf/nginx.conf) 配置 HTTPS 证书、反向代理与内网隔离，并用 [bin/backup-mysql.sh](bin/backup-mysql.sh) 配置每日定时备份。
4. 为对应租户套餐添加「沥青站 MES」及所需菜单和按钮，再向真实用户分配角色。设备账号仅授予 asphaltmes:device:ingest，且不需要工作台权限。普通岗位需要 asphaltmes:workbench:view 才能打开工作台。现有数据范围以租户为界，工作台操作通过按钮/API 权限分岗。

| 岗位 | 作业权限 |
| --- | --- |
| 试验室编制 | asphaltmes:recipe:write |
| 配合比审核 | asphaltmes:recipe:publish |
| 调度班长 | asphaltmes:task:write |
| 人工盘次员 | asphaltmes:batch:write |
| 质检 | asphaltmes:quality:write |
| 调度与称重 | asphaltmes:ticket:write |
| 出厂放行 | asphaltmes:ticket:release |
| 收料与盘点 | asphaltmes:stock:write |
| 采集账号 | asphaltmes:device:ingest，同时绑定本租户设备 |

设备账号需先在本租户建立，并通过 RuoYi 客户端和认证取得 token。管理员可在前端「沥青站 MES → 档案与站务 → 设备采集账号绑定」中直接完成生产线与设备账号的绑定/解绑（也可通过参数化 SQL 维护 `asphalt_mes_device_access`）。停用采集时及时解绑对应设备并停用账号。设备绑定以生产线为范围，共享地磅网关按其服务的生产线分别授权。

## 网关接口

网关将现有工控机数据库、设备厂家 API 或地磅仪表的只读数据转换为以下请求。网关从授权生产线的作业上下文取得生产任务和磅单 UUID，按实际设备批次及车辆关系绑定。断网重试必须复用原载荷和原任务编号。请求头包括 Content-Type: application/json、Authorization: Bearer <token> 及与登录客户端一致的 clientid。

### 配合比下发与回读

执行 [设备接口增量 SQL](sql/asphalt_mes_device.sql) 后，持有 `asphaltmes:recipe:publish` 权限的人员可在「生产工作台 → 配合比版本 → 详情」把已审核发布的版本下发到配合比绑定的设备。设备正在生产时不能切换配合比。设备一旦发起过下发，开工须匹配该设备最近一次回读确认的版本。

- `GET /asphalt-mes/devices/facilities/{facilityId}/recipe-delivery` 返回本线待领取指令，无任务时返回空对象。`formula` 是下发时的配方快照。
- `POST /asphalt-mes/devices/facilities/{facilityId}/recipe-deliveries/{id}/readback` 回传设备实际读到的 `code`、`revision`、`tempMin`、`tempMax` 和 `components`。仓号、原料、比例、公差及温度限值均须一致。同一指令原样补传返回已记录的结果，回读不一致或撤销均不能作为开工凭据。

现场适配器必须从工控机读取实际生效版本及参数。模拟器用本地 SQLite 保存和读取模拟设备的配方寄存器，可用于验证接口和断网回执补传。

### 获取作业上下文

GET /asphalt-mes/devices/facilities/{facilityId}/context

返回 active 当前是否有生产中任务。存在活动任务时，task 包含任务 UUID、生产单号、开工时间、配合比版本、出料温度限值和仓位目标。tickets 返回这张任务的待处理磅单及阶段。网关取得任务或磅单后须保存原始绑定，设备晚到数据按原任务补录，避免将上一生产任务的记录写入新任务。

### 盘次采集

POST /asphalt-mes/devices/tasks/{taskId}/batches

~~~json
{
  "eventId": "plant-l1:batch:504362",
  "batchNo": "504362",
  "producedAt": "2026-12-07T08:15:30+08:00",
  "outputKg": 3050.000,
  "temperature": 156.20,
  "readings": [
    {"bin": "AGG-A", "actualKg": 2900.000},
    {"bin": "BINDER", "actualKg": 150.000}
  ]
}
~~~

eventId 在同站点和同设备唯一。按同一事件重复提交相同盘号、出料时间、重量、温度和各仓实称，只返回原盘次及 duplicate=true。内容变化会被拒绝。网关应保留来源主键以及未送达队列，并为补采数据保留原设备时间。时间必须精确到秒，带时区偏移。仅生产中的任务可首次接收盘次。完工前应确认设备队列已处理。

### 地磅采集

新网关优先使用 `POST /asphalt-mes/devices/facilities/{facilityId}/scale-events`。在采集稳定读数时，按生产线、进出厂方向及车牌，从进厂上下文或本线生产上下文匹配唯一待称单，将原 `ticketId` 写入持久队列。出厂事件同时保存 `taskId`。报文沿用下方的重量、时间及事件编号字段，并要求 `vehicle`、`direction`（`IN` 或 `OUT`）、`stable: true` 和原始单据 ID。应使用仪表事件的稳定编号，重复发送时沿用同一报文。相同生产线的事件编号跨方向和阶段去重，未匹配的读数留在本地待核对。

原出厂接口仍可供既有网关使用。

POST /asphalt-mes/devices/tasks/{taskId}/tickets/{ticketId}/weights

~~~json
{
  "eventId": "weighbridge-1:read:11785",
  "stage": "TARE",
  "measuredAt": "2026-12-07T08:21:09+08:00",
  "kg": 14680.000
}
~~~

stage 为 TARE（皮重）或 GROSS（毛重）。相同阶段和 eventId 在同租户唯一，原样重发返回 duplicate=true。皮重、毛重必须是稳定示值并能对应同一车辆磅单。读数接口只登记称重数据，出厂需要单独完成质检、盘次分配及放行。

网关只有收到 HTTP 200 且响应 JSON 的 code=200 时才确认入账。业务校验失败可能返回 HTTP 422。按返回的 msg 留在异常队列，避免无限重试。遇到网络超时或 5xx 可按原事件重试，遇到会话失效按 RuoYi 认证重新获取 token。没有权限或设备绑定的账号不得采集。

### 本机模拟器

使用 [asphalt_device_gateway.py](asphalt_device_gateway.py)。联网命令通过环境变量 `MES_GATEWAY_CLIENT_ID`、`MES_GATEWAY_TENANT`、`MES_GATEWAY_USER`、`MES_GATEWAY_PASSWORD` 登录本机测试服务。队列文件按站点、生产线和设备账号隔离。

```shell
python3 script/asphalt_device_gateway.py --state /tmp/station-sim.sqlite --facility "$MES_GATEWAY_FACILITY" sync
python3 script/asphalt_device_gateway.py --state /tmp/station-sim.sqlite --facility "$MES_GATEWAY_FACILITY" capture IN GROSS "$VEHICLE_PLATE" 11500.125 "$SCALE_EVENT_ID" --stable
python3 script/asphalt_device_gateway.py --state /tmp/station-sim.sqlite --facility "$MES_GATEWAY_FACILITY" watch
```

`sync` 拉取配方和磅单上下文并补传队列。`capture` 使用已缓存的磅单关联，可在断网时登记稳定读数。`watch` 每三秒同步。`status` 查看待传、已传、被拒绝和未匹配事件。实际采集时由现场适配器提供稳定标记、方向和阶段。称重只更新磅单，入库及质检放行仍由对应业务操作确认。

## 现场验收

| 验收对象 | 证据 |
| --- | --- |
| 生产设备 | 线号、出料盘号、来源主键和设备时间对照，原始逐仓称量和出料重量对照 |
| 配合比与质检 | 试验室批准的生产版本、允许偏差、出料温度、留样和报告对应关系 |
| 称重与发货 | 砝码或检定凭证、车辆皮毛重、装载盘次对应关系、实际出厂单、余料回扣记录 |
| 数据可靠性 | 网关停网积压、恢复重传、重复事件、同设备切任务、未处理队列盘点 |
| 运行管理 | 站点账号分工、租户隔离、备份恢复和停机后复核 |

本项目提供站内执行链和设备 HTTP 接口。设备厂商的字段映射、身份签发策略、报告原件库和地磅检定资料由接入站点落实。库存按原料汇总，盘点差额有据可查。当前数据模型没有原料来料批号到每盘成品的物理耗用分摊，也没有成品跨任务调拨。完工处置说明保留在相应生产任务。

回归脚本 [asphalt_mes_smoke.py](test/asphalt_mes_smoke.py) 只允许对本机回环地址上的隔离实例写入。准备两套测试租户、QA-L1 设备、QA AC-13 混合料、QA 粗骨料和 QA 沥青，分别建立 mes_qa_ops、mes_qa_review、mes_qa_device、mes_qa_unbound、mes_qa_reader。前四个属于验证站 A，reader 属于验证站 B。只绑定 device 到 QA-L1。ops 具备工作台、编制、审核、生产、质检、称重、放行和库存权限。运行时提供 MES_SMOKE_BASE、MES_SMOKE_CLIENT_ID、MES_SMOKE_PASSWORD，并按需设置 MES_SMOKE_TENANT 和 MES_SMOKE_OTHER_TENANT。
