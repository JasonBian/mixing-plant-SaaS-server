package org.dromara.asphaltmes;

import org.dromara.common.core.exception.ServiceException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Tags;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.SortedMap;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.*;

@Tags({@Tag("dev"), @Tag("prod"), @Tag("local")})
class MesRulesTest {

    private static List<MesRules.Target> sampleTargets() {
        return List.of(
            new MesRules.Target(1L, "粗骨料", "AGG", new BigDecimal("95"), new BigDecimal("2")),
            new MesRules.Target(2L, "沥青", "BINDER", new BigDecimal("5"), new BigDecimal("0.5"))
        );
    }

    @Test
    void validateRecipeAcceptsValidSumAndTemperatureRange() {
        assertDoesNotThrow(() -> MesRules.validateRecipe(
            sampleTargets(), new BigDecimal("145"), new BigDecimal("165")));
    }

    @Test
    void validateRecipeRejectsInvalidTemperatureRange() {
        ServiceException ex = assertThrows(ServiceException.class, () ->
            MesRules.validateRecipe(sampleTargets(), new BigDecimal("170"), new BigDecimal("160")));
        assertTrue(ex.getMessage().contains("温度"));
    }

    @Test
    void validateRecipeRejectsDuplicateBin() {
        var targets = List.of(
            new MesRules.Target(1L, "粗骨料", "AGG", new BigDecimal("50"), new BigDecimal("1")),
            new MesRules.Target(2L, "细骨料", "AGG", new BigDecimal("50"), new BigDecimal("1"))
        );
        ServiceException ex = assertThrows(ServiceException.class, () ->
            MesRules.validateRecipe(targets, new BigDecimal("145"), new BigDecimal("165")));
        assertTrue(ex.getMessage().contains("重复"));
    }

    @Test
    void validateRecipeRejectsSumNotEqualToHundred() {
        var targets = List.of(
            new MesRules.Target(1L, "粗骨料", "AGG", new BigDecimal("90"), new BigDecimal("2")),
            new MesRules.Target(2L, "沥青", "BINDER", new BigDecimal("5"), new BigDecimal("0.5"))
        );
        ServiceException ex = assertThrows(ServiceException.class, () ->
            MesRules.validateRecipe(targets, new BigDecimal("145"), new BigDecimal("165")));
        assertTrue(ex.getMessage().contains("100%"));
    }

    @Test
    void readingsNormalizesBinNamesAndRejectsDuplicates() {
        SortedMap<String, BigDecimal> map = MesRules.readings(List.of(
            new MesInput.Reading(" agg ", new BigDecimal("950.000")),
            new MesInput.Reading("binder", new BigDecimal("50.000"))
        ));
        assertEquals(0, new BigDecimal("950").compareTo(map.get("AGG")));
        assertEquals(0, new BigDecimal("50").compareTo(map.get("BINDER")));

        assertThrows(ServiceException.class, () -> MesRules.readings(List.of(
            new MesInput.Reading("agg", new BigDecimal("500")),
            new MesInput.Reading("AGG", new BigDecimal("500"))
        )));
    }

    @Test
    void checkPassesWithinTemperatureAndTolerance() {
        SortedMap<String, BigDecimal> weights = new TreeMap<>();
        weights.put("AGG", new BigDecimal("948"));
        weights.put("BINDER", new BigDecimal("52"));

        MesRules.Check result = MesRules.check(
            sampleTargets(), weights, new BigDecimal("155"), new BigDecimal("145"), new BigDecimal("165"));

        assertTrue(result.processPass());
        assertEquals(2, result.readings().size());
        assertTrue(result.readings().stream().allMatch(MesRules.Actual::pass));
    }

    @Test
    void checkFailsWhenTemperatureOrProportionExceedsLimits() {
        SortedMap<String, BigDecimal> weights = new TreeMap<>();
        weights.put("AGG", new BigDecimal("950"));
        weights.put("BINDER", new BigDecimal("50"));

        MesRules.Check highTemp = MesRules.check(
            sampleTargets(), weights, new BigDecimal("175"), new BigDecimal("145"), new BigDecimal("165"));
        assertFalse(highTemp.processPass());

        SortedMap<String, BigDecimal> badMix = new TreeMap<>();
        badMix.put("AGG", new BigDecimal("920"));
        badMix.put("BINDER", new BigDecimal("80"));
        MesRules.Check outOfTol = MesRules.check(
            sampleTargets(), badMix, new BigDecimal("155"), new BigDecimal("145"), new BigDecimal("165"));
        assertFalse(outOfTol.processPass());
        assertTrue(outOfTol.readings().stream().anyMatch(r -> !r.pass()));
    }

    @Test
    void checkRejectsMissingOrMismatchedBinsAndZeroTotal() {
        SortedMap<String, BigDecimal> missing = new TreeMap<>();
        missing.put("AGG", new BigDecimal("950"));
        assertThrows(ServiceException.class, () ->
            MesRules.check(sampleTargets(), missing, new BigDecimal("155"), new BigDecimal("145"), new BigDecimal("165")));

        SortedMap<String, BigDecimal> zero = new TreeMap<>();
        zero.put("AGG", BigDecimal.ZERO);
        zero.put("BINDER", BigDecimal.ZERO);
        assertThrows(ServiceException.class, () ->
            MesRules.check(sampleTargets(), zero, new BigDecimal("155"), new BigDecimal("145"), new BigDecimal("165")));
    }

    @Test
    void allocateDistributesInOrderAndRejectsInsufficientStock() {
        var batches = List.of(
            new MesRules.Available("b1", new BigDecimal("400")),
            new MesRules.Available("b2", BigDecimal.ZERO),
            new MesRules.Available("b3", new BigDecimal("800"))
        );
        List<MesRules.Allocation> allocs = MesRules.allocate(new BigDecimal("1000"), batches);
        assertEquals(2, allocs.size());
        assertEquals("b1", allocs.get(0).batchId());
        assertEquals(new BigDecimal("400"), allocs.get(0).kg());
        assertEquals("b3", allocs.get(1).batchId());
        assertEquals(new BigDecimal("600"), allocs.get(1).kg());

        assertThrows(ServiceException.class, () -> MesRules.allocate(new BigDecimal("1500"), batches));
    }
}
