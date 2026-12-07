package org.dromara.asphaltmes;

import jakarta.validation.constraints.*;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;

final class StationInput {
    private StationInput() {}

    enum Kind { SUPPLIER, DRIVER, VEHICLE, FLEET, RATE }

    record Directory(@NotBlank @Size(max = 160) String name, @Size(max = 80) String contact,
                     @Size(max = 32) String phone, @Size(max = 48) String fleetCode,
                     @DecimalMin("0") @Digits(integer = 8, fraction = 4) BigDecimal ratePerTonne,
                     @Size(max = 500) String note, @NotNull Boolean active) {}

    record Inbound(@NotBlank @Size(max = 80) String ticketNo, @NotNull @Positive Long facilityId,
                   @NotNull @Positive Long materialId, @NotBlank @Size(max = 48) String supplierCode,
                   @NotBlank @Size(max = 32) String vehicle, @Size(max = 80) String driver,
                   @NotBlank @Size(max = 100) String lotNo) {}

    record Outbound(@NotNull UUID taskId, @NotBlank @Size(max = 80) String ticketNo,
                    @NotBlank @Size(max = 48) String vehicleCode, @NotBlank @Size(max = 48) String driverCode,
                    @Size(max = 48) String fleetCode, @Size(max = 48) String rateCode) {}

    record PlateCorrection(@NotBlank @Size(max = 32) String vehicle, @NotBlank @Size(max = 500) String reason) {}

    enum Decision { APPROVE, REJECT }
    record Review(@NotNull Decision result, @NotBlank @Size(max = 500) String note) {}

    record Order(@NotBlank @Size(max = 64) String orderNo, @Size(max = 100) String contractNo,
                 @NotBlank @Size(max = 160) String customer, @NotBlank @Size(max = 160) String project,
                 @NotBlank @Size(max = 160) String destination, @NotNull @Positive Long mixId,
                 @NotNull @DecimalMin("0.001") @Digits(integer = 12, fraction = 3) BigDecimal orderedKg,
                 @NotNull LocalDateTime requestedAt) {}

    record Schedule(@NotBlank @Size(max = 64) String taskNo, @NotNull UUID recipeId, @NotNull LocalDateTime plannedAt,
                    @NotNull @DecimalMin("0.001") @Digits(integer = 12, fraction = 3) BigDecimal plannedKg) {}

    record Transfer(@NotNull UUID taskId, @NotNull UUID replacementRecipeId, @NotBlank @Size(max = 500) String reason) {}

    record Returned(@NotNull UUID ticketId, @NotBlank @Size(max = 80) String referenceNo,
                    @NotNull @DecimalMin("0.001") @Digits(integer = 12, fraction = 3) BigDecimal returnedKg,
                    @NotBlank @Size(max = 500) String reason, @NotBlank @Size(max = 160) String evidenceNo) {}

    record Stocktake(@NotNull @Positive Long materialId, @NotBlank @Size(max = 100) String referenceNo,
                     @NotNull @DecimalMin("0") @Digits(integer = 12, fraction = 3) BigDecimal countedKg,
                     @NotBlank @Size(max = 500) String note) {}

    enum Direction { IN, OUT }
}
