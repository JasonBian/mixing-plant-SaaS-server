package org.dromara.asphaltmes;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

/**
 * 现场硬件采集与外设联动扩展预留 SPI。
 * <p>
 * 当前平台默认通过 HTTP 网关接口（/asphalt-mes/devices/* 与 /asphalt-mes/station/devices/*）接收边缘采集器推送。
 * 后期针对具体拌和楼（如玛连尼、安迈、三一、日工等工控机数据库/PLC/OPC-UA）及地磅串口、车牌识别相机、道闸、LED 屏
 * 进行现场定制开发时，可实现以下接口并注册为 Spring Bean 接入统一业务服务。
 */
public final class HardwareAdapterSpi {

    private HardwareAdapterSpi() {}

    /** 设备心跳与在线状态快照 */
    public record DeviceHeartbeat(String tenantId, long facilityId, String vendor, String channel,
                                  boolean online, OffsetDateTime reportedAt, String message) {}

    /** 地磅实时称重稳定读数 */
    public record ScaleReading(String eventId, long facilityId, StationInput.Direction direction,
                               MesInput.Stage stage, String vehiclePlate, BigDecimal weightKg,
                               boolean stable, OffsetDateTime measuredAt, String capturePhotoUrl) {}

    /** 拌和楼中控/工控机采集适配器预留接口 */
    public interface MixerCollectorAdapter {
        String vendorCode();

        /** 将已发布配合比下发至现场工控机/PLC，并返回设备回读快照 */
        Optional<RecipeDelivery.Formula> pushAndReadback(String tenantId, long facilityId, RecipeDelivery.Formula formula);

        /** 拉取指定时间戳之后的新增生产盘次（适用于轮询工控机 SQL Server / Access / MySQL） */
        List<MesInput.Batch> pollBatches(String tenantId, long facilityId, OffsetDateTime since);

        DeviceHeartbeat heartbeat(String tenantId, long facilityId);
    }

    /** 地磅串口/仪表采集适配器预留接口 */
    public interface WeighbridgeScaleAdapter {
        String protocolCode();

        Optional<ScaleReading> readStableWeight(String tenantId, long facilityId);

        DeviceHeartbeat heartbeat(String tenantId, long facilityId);
    }

    /** 车牌识别、道闸、LED 大屏及语音播报外设联动预留接口 */
    public interface PeripheralGatewayAdapter {
        void displayLed(String tenantId, long facilityId, String line1, String line2);

        void openBarrier(String tenantId, long facilityId, String ticketNo, String vehiclePlate);

        Optional<String> capturePhotoUrl(String tenantId, long facilityId, String ticketNo);
    }
}
