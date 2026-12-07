package org.dromara.asphaltmes;

import org.dromara.common.core.exception.ServiceException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;

final class MesRules {
    private static final BigDecimal ONE_HUNDRED = BigDecimal.valueOf(100);

    private MesRules() {}

    record Target(long materialId, String materialName, String bin, BigDecimal targetPct, BigDecimal tolerancePct) {}
    record Actual(long materialId, String materialName, String bin, BigDecimal actualKg, BigDecimal actualPct,
                  BigDecimal targetPct, BigDecimal tolerancePct, BigDecimal deviationPct, boolean pass) {}
    record Check(boolean processPass, List<Actual> readings) {}
    record Available(String batchId, BigDecimal kg) {}
    record Allocation(String batchId, BigDecimal kg) {}

    static void validateRecipe(List<Target> targets, BigDecimal min, BigDecimal max) {
        require(min.compareTo(max) <= 0, "出料温度下限不能高于上限");
        var bins = new HashSet<String>();
        BigDecimal total = BigDecimal.ZERO;
        for (Target target : targets) {
            require(bins.add(target.bin()), "配合比的仓号不能重复");
            total = total.add(target.targetPct());
        }
        require(total.compareTo(ONE_HUNDRED) == 0, "各仓目标质量占比之和必须为 100%");
    }

    static String bin(String value) {
        return value.strip().toUpperCase(Locale.ROOT);
    }

    static SortedMap<String, BigDecimal> readings(List<MesInput.Reading> inputs) {
        var readings = new TreeMap<String, BigDecimal>();
        for (var input : inputs) {
            require(readings.putIfAbsent(bin(input.bin()), input.actualKg().stripTrailingZeros()) == null,
                "实称仓号不能重复");
        }
        return readings;
    }

    static Check check(List<Target> targets, SortedMap<String, BigDecimal> weights,
                       BigDecimal temperature, BigDecimal min, BigDecimal max) {
        require(targets.size() == weights.size(), "实称仓位必须与发布配合比一致");
        BigDecimal total = weights.values().stream().reduce(BigDecimal.ZERO, BigDecimal::add);
        require(total.signum() > 0, "盘次投料总重量必须大于零");
        boolean pass = temperature.compareTo(min) >= 0 && temperature.compareTo(max) <= 0;
        var actuals = new ArrayList<Actual>();
        for (Target target : targets) {
            BigDecimal kg = weights.get(target.bin());
            require(kg != null, "缺少仓位实称数据：" + target.bin());
            BigDecimal weighted = kg.multiply(ONE_HUNDRED);
            BigDecimal difference = weighted.subtract(total.multiply(target.targetPct()));
            boolean within = difference.abs().compareTo(total.multiply(target.tolerancePct())) <= 0;
            pass &= within;
            actuals.add(new Actual(target.materialId(), target.materialName(), target.bin(), kg,
                weighted.divide(total, 6, RoundingMode.HALF_UP), target.targetPct(), target.tolerancePct(),
                difference.divide(total, 6, RoundingMode.HALF_UP), within));
        }
        return new Check(pass, actuals);
    }

    static List<Allocation> allocate(BigDecimal net, List<Available> eligible) {
        List<Allocation> allocations = new ArrayList<>();
        BigDecimal remaining = net;
        for (Available batch : eligible) {
            BigDecimal kg = remaining.min(batch.kg());
            if (kg.signum() > 0) {
                allocations.add(new Allocation(batch.batchId(), kg));
                remaining = remaining.subtract(kg);
            }
        }
        require(remaining.signum() == 0, "所选合格盘次可用重量小于本车净重");
        return allocations;
    }

    static void require(boolean condition, String message) {
        if (!condition) {
            throw new ServiceException(message);
        }
    }
}
