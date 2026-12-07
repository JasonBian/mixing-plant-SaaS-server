package org.dromara.asphaltmes;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

final class MesInput {
    private MesInput() {}

    record Actor(String tenant, long userId) {}

    record Component(@NotNull @Positive Long materialId, @NotBlank @Size(max = 32) String bin,
                     @NotNull @DecimalMin("0.001") @DecimalMax("100") @Digits(integer = 3, fraction = 3) BigDecimal targetPct,
                     @NotNull @DecimalMin("0") @DecimalMax("100") @Digits(integer = 3, fraction = 3) BigDecimal tolerancePct) {}

    record Recipe(@NotBlank @Size(max = 48) String code, @NotNull @Positive Integer revision,
                  @NotNull @Positive Long facilityId, @NotNull @Positive Long mixId,
                  @NotNull @DecimalMin("0") @DecimalMax("300") @Digits(integer = 3, fraction = 2) BigDecimal tempMin,
                  @NotNull @DecimalMin("0") @DecimalMax("300") @Digits(integer = 3, fraction = 2) BigDecimal tempMax,
                  @NotNull @Size(min = 2, max = 32) List<@NotNull @Valid Component> components) {}

    record Plan(@NotBlank @Size(max = 64) String orderNo, @NotBlank @Size(max = 160) String customer,
                @NotBlank @Size(max = 160) String project, @NotBlank @Size(max = 160) String destination,
                @NotNull UUID recipeId, @NotNull LocalDateTime plannedAt,
                @NotNull @DecimalMin("0.001") @Digits(integer = 12, fraction = 3) BigDecimal plannedKg) {}

    record Reading(@NotBlank @Size(max = 32) String bin,
                   @NotNull @DecimalMin("0") @Digits(integer = 12, fraction = 3) BigDecimal actualKg) {}

    record Batch(@NotBlank @Pattern(regexp = "[A-Za-z0-9_.:-]{1,100}") String eventId,
                 @NotBlank @Size(max = 80) String batchNo, @NotNull OffsetDateTime producedAt,
                 @NotNull @DecimalMin("0.001") @Digits(integer = 12, fraction = 3) BigDecimal outputKg,
                 @NotNull @DecimalMin("-50") @DecimalMax("500") @Digits(integer = 3, fraction = 2) BigDecimal temperature,
                 @NotNull @Size(min = 2, max = 32) List<@NotNull @Valid Reading> readings) {}

    enum Result { PASS, FAIL }

    record Inspection(@NotNull Result result, @NotBlank @Size(max = 80) String sampleNo,
                      @NotBlank @Size(max = 120) String reportNo, @NotBlank @Size(max = 500) String note,
                      @Size(max = 500) String attachmentUrl) {}

    record BatchInspection(@NotNull @Size(min = 1, max = 100) List<@NotNull UUID> batchIds,
                           @NotNull Result result, @NotBlank @Size(max = 80) String sampleNo,
                           @NotBlank @Size(max = 120) String reportNo, @NotBlank @Size(max = 500) String note,
                           @Size(max = 500) String attachmentUrl) {}

    enum ShiftMode { THREE_SHIFT, TWO_SHIFT_08_20 }

    record StationConfig(@NotNull ShiftMode shiftMode, @NotNull Boolean allowNegativeStock) {}

    record MaterialThreshold(@Size(max = 80) String siloName,
                             @NotNull @DecimalMin("0") @Digits(integer = 12, fraction = 3) BigDecimal minKg) {}

    record Ticket(@NotBlank @Size(max = 80) String ticketNo, @NotBlank @Size(max = 32) String vehicle,
                  @NotBlank @Size(max = 80) String driver) {}

    record Weight(@NotNull @DecimalMin("0.001") @Digits(integer = 12, fraction = 3) BigDecimal kg) {}

    enum Stage { TARE, GROSS }

    record DeviceWeight(@NotBlank @Pattern(regexp = "[A-Za-z0-9_.:-]{1,100}") String eventId,
                        @NotNull Stage stage, @NotNull OffsetDateTime measuredAt, @Size(max = 32) String vehicle,
                        @NotNull @DecimalMin("0.001") @Digits(integer = 12, fraction = 3) BigDecimal kg) {}

    record Release(@NotNull @Size(min = 1, max = 100) List<@NotNull UUID> batchIds) {}

    record Note(@Size(max = 500) String note) {}

    enum StockSource { RECEIPT, ADJUSTMENT }

    record Movement(@NotNull @Positive Long materialId, @NotNull StockSource source,
                    @NotNull @Digits(integer = 12, fraction = 3) BigDecimal deltaKg,
                    @NotBlank @Size(max = 100) String referenceNo, @Size(max = 160) String supplier,
                    @Size(max = 500) String note) {}
}
