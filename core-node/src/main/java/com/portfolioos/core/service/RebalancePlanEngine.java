package com.portfolioos.core.service;

import com.portfolioos.core.fire.FireTracker;
import com.portfolioos.core.dtos.RebalancePlanDtos.*;
import com.portfolioos.core.model.Lot;
import com.portfolioos.core.model.MatchedLot;
import com.portfolioos.core.matcher.FundTierClassifier;
import com.portfolioos.core.persistence.TriggerHistoryRepository;
import com.portfolioos.core.reporting.ExemptionTracker;
import com.portfolioos.core.common.PortfolioConstants;
import com.portfolioos.core.model.AssetCategory;
import com.portfolioos.core.matcher.TaxClassifier;
import com.portfolioos.core.rules.BucketConfigLoader;
import com.portfolioos.core.rules.TaxRulesConfig;
import com.portfolioos.core.rules.TaxRulesLoader;
import com.portfolioos.core.valuation.BucketEngine;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.stream.Collectors;

public class RebalancePlanEngine {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(RebalancePlanEngine.class);

    public record Section70NettingResult(
        BigDecimal netTaxableStcgEquity,
        BigDecimal netTaxableStcgSlab,
        BigDecimal ltcgExemptionUsed,
        BigDecimal netTaxableLtcgEquity,
        BigDecimal netTaxableLtcgNonEquity,
        BigDecimal totalNetTaxEstimate,
        BigDecimal remainingHeadroomAfter
    ) {}

    public static Section70NettingResult applySection70Netting(
        BigDecimal grossStcgEquity,
        BigDecimal grossStcgSlab,
        BigDecimal grossStcl,
        BigDecimal grossLtcgEquity,
        BigDecimal grossLtcgNonEquity,
        BigDecimal grossLtcl,
        BigDecimal availableExemptionHeadroom,
        TaxRulesConfig rules
    ) {
        // 1. STCL offsets highest-taxed STCG first (Slab 30%, then Equity STCG 20%)
        BigDecimal remStcl = grossStcl != null ? grossStcl.max(BigDecimal.ZERO) : BigDecimal.ZERO;
        BigDecimal gStcgSlab = grossStcgSlab != null ? grossStcgSlab.max(BigDecimal.ZERO) : BigDecimal.ZERO;
        BigDecimal offsetSlab = remStcl.min(gStcgSlab);
        BigDecimal netStcgSlab = gStcgSlab.subtract(offsetSlab);
        remStcl = remStcl.subtract(offsetSlab);

        BigDecimal gStcgEq = grossStcgEquity != null ? grossStcgEquity.max(BigDecimal.ZERO) : BigDecimal.ZERO;
        BigDecimal offsetStcgEq = remStcl.min(gStcgEq);
        BigDecimal netStcgEquity = gStcgEq.subtract(offsetStcgEq);
        remStcl = remStcl.subtract(offsetStcgEq);

        // 2. LTCL + remaining STCL offset LTCG.
        // Statutory Loss Netting (ITA 2025 Sec 108 / ITA 1961 Sec 70):
        // Losses are set off against gross LTCG before the statutory Section 112A threshold is applied on remaining net gains.
        // Non-equity LTCG (12.5% without exemption under Sec 112) is offset first, followed by Equity LTCG.
        BigDecimal remLongTermOffset = (grossLtcl != null ? grossLtcl.max(BigDecimal.ZERO) : BigDecimal.ZERO).add(remStcl);
        BigDecimal gLtcgNonEq = grossLtcgNonEquity != null ? grossLtcgNonEquity.max(BigDecimal.ZERO) : BigDecimal.ZERO;
        BigDecimal offsetNonEqLtcg = remLongTermOffset.min(gLtcgNonEq);
        BigDecimal netLtcgNonEquity = gLtcgNonEq.subtract(offsetNonEqLtcg);
        remLongTermOffset = remLongTermOffset.subtract(offsetNonEqLtcg);

        BigDecimal gLtcgEq = grossLtcgEquity != null ? grossLtcgEquity.max(BigDecimal.ZERO) : BigDecimal.ZERO;
        BigDecimal netEquityLtcgBeforeExemption = gLtcgEq.subtract(remLongTermOffset).max(BigDecimal.ZERO);
        BigDecimal headroom = availableExemptionHeadroom != null ? availableExemptionHeadroom.max(BigDecimal.ZERO) : BigDecimal.ZERO;
        BigDecimal exemptionUsed = netEquityLtcgBeforeExemption.min(headroom).setScale(2, RoundingMode.HALF_UP);
        BigDecimal netTaxableLtcgEquity = netEquityLtcgBeforeExemption.subtract(exemptionUsed).max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);
        BigDecimal headroomAfter = headroom.subtract(exemptionUsed).max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);

        BigDecimal cessMultiplier = new BigDecimal("1.04");
        BigDecimal stcgEqTax = netStcgEquity.multiply(rules.equityStcgRate().multiply(cessMultiplier)).setScale(2, RoundingMode.HALF_UP);
        BigDecimal stcgSlabTax = netStcgSlab.multiply(rules.slabRate().multiply(cessMultiplier)).setScale(2, RoundingMode.HALF_UP);
        BigDecimal ltcgEqTax = netTaxableLtcgEquity.multiply(rules.equityLtcgRate().multiply(cessMultiplier)).setScale(2, RoundingMode.HALF_UP);
        BigDecimal ltcgNonEqTax = netLtcgNonEquity.multiply(rules.goldInternationalLtcgRate().multiply(cessMultiplier)).setScale(2, RoundingMode.HALF_UP);
        BigDecimal totalNetTax = stcgEqTax.add(stcgSlabTax).add(ltcgEqTax).add(ltcgNonEqTax).setScale(2, RoundingMode.HALF_UP);

        return new Section70NettingResult(
            netStcgEquity.setScale(2, RoundingMode.HALF_UP),
            netStcgSlab.setScale(2, RoundingMode.HALF_UP),
            exemptionUsed,
            netTaxableLtcgEquity,
            netLtcgNonEquity.setScale(2, RoundingMode.HALF_UP),
            totalNetTax,
            headroomAfter
        );
    }

    public static RebalancePlanDto confirmPlanExecution(RebalancePlanDto plan, TriggerHistoryRepository repository) {
        if (plan == null) {
            return null;
        }
        if (repository == null) {
            throw new IllegalStateException("TriggerHistoryRepository cannot be null when confirming plan execution");
        }
        String planId = plan.planId();
            String triggerType = plan.trigger() != null ? plan.trigger().type() : "SCHEDULED";
            String reasonCode = plan.trigger() != null ? plan.trigger().reasonCode() : "CONFIRMED_EXECUTION";
            boolean hasSellSide = plan.sellSide() != null && plan.sellSide().totalRequired() != null && plan.sellSide().totalRequired().compareTo(BigDecimal.ZERO) > 0;
            boolean hasGoldBuy = plan.buySide() != null && plan.buySide().buckets() != null && plan.buySide().buckets().stream().anyMatch(b -> (b.bucket().contains("GOLD") || b.bucket().contains("COMMODITY")) && b.amountAllocated() != null && b.amountAllocated().compareTo(BigDecimal.ZERO) > 0);
            int drawdownTier = 0;
            if ("DRAWDOWN".equalsIgnoreCase(triggerType) && plan.trigger() != null && plan.trigger().drawdownContext() != null) {
                String armed = plan.trigger().drawdownContext().armedTier();
                com.portfolioos.core.config.BucketTargetsConfig btConfig = null;
                try {
                    btConfig = com.portfolioos.core.rules.BucketConfigLoader.loadV24Config();
                } catch (Exception ignored) {}
                if (btConfig != null && btConfig.drawdownRungs() != null) {
                    for (var rung : btConfig.drawdownRungs()) {
                        if (rung.tier().equalsIgnoreCase(armed)) {
                            drawdownTier = rung.drawdownPct().intValue();
                            break;
                        }
                    }
                }
                if (drawdownTier == 0 && armed != null && armed.startsWith("TIER_")) {
                    try {
                        drawdownTier = Integer.parseInt(armed.substring(5));
                    } catch (Exception ignored) {}
                }
            }
            String detailsJson = "";
            try {
                com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
                detailsJson = mapper.writeValueAsString(plan);
            } catch (Exception e) {
                log.warn("Failed to serialize rebalance plan snapshot JSON for plan {}", planId, e);
            }
            repository.recordExecution(
                planId,
                triggerType,
                reasonCode,
                LocalDateTime.now(),
                hasSellSide,
                hasGoldBuy,
                detailsJson,
                drawdownTier
            );
            if (drawdownTier > 0) {
                BigDecimal liquidCurVal = BigDecimal.ZERO;
                if (plan.sellSide() != null && plan.sellSide().waterfall() != null) {
                    for (WaterfallTierDto t : plan.sellSide().waterfall()) {
                        if ("ARBITRAGE_BUFFER".equals(t.tier()) && t.available() != null) {
                            liquidCurVal = t.available();
                            break;
                        }
                    }
                }
                repository.recordDrawdownCycleExecution(liquidCurVal, drawdownTier);
            }
            if ("SCHEDULED".equalsIgnoreCase(triggerType) || "SCHEDULED_MAINTENANCE".equalsIgnoreCase(triggerType)) {
                repository.recordScheduledRunExecution(LocalDateTime.now().getYear(), LocalDateTime.now().getMonthValue(), LocalDateTime.now());
            }
            // Record pending settlement orders (T+1/T+2) for CAS reconciliation
            if (plan.sellSide() != null && plan.sellSide().waterfall() != null) {
                Map<String, BigDecimal> sellByFund = new java.util.LinkedHashMap<>();
                Map<String, String> sellNames = new HashMap<>();
                for (WaterfallTierDto tier : plan.sellSide().waterfall()) {
                    if (tier.lots() == null) continue;
                    for (RebalanceLotImpactDto lot : tier.lots()) {
                        if (lot.fundId() != null && lot.saleProceeds() != null && lot.saleProceeds().compareTo(BigDecimal.ZERO) > 0) {
                            sellByFund.merge(lot.fundId(), lot.saleProceeds(), BigDecimal::add);
                            sellNames.putIfAbsent(lot.fundId(), lot.fundName());
                        }
                    }
                }
                sellByFund.forEach((fundId, amt) -> repository.recordPendingOrder(
                    planId + "_SELL_" + fundId, planId, fundId, sellNames.get(fundId), "SELL", amt
                ));
            }
            if (plan.buySide() != null && plan.buySide().buckets() != null) {
                for (RebalanceBucketAllocationDto b : plan.buySide().buckets()) {
                    if (b.fundBreakdown() != null && !b.fundBreakdown().isEmpty()) {
                        for (FundAllocationDto f : b.fundBreakdown()) {
                            if (f.fundId() != null && f.amount() != null && f.amount().compareTo(BigDecimal.ZERO) > 0) {
                                repository.recordPendingOrder(
                                    planId + "_BUY_" + f.fundId(), planId, f.fundId(), f.fundName(), "BUY", f.amount()
                                );
                            }
                        }
                    }
                }
            }
        return plan;
    }

    private static volatile RebalanceTriggerEvaluator defaultEvaluator;

    private static synchronized RebalanceTriggerEvaluator getDefaultEvaluator() {
        if (defaultEvaluator == null) {
            defaultEvaluator = new RebalanceTriggerEvaluator(new TriggerHistoryRepository());
        }
        return defaultEvaluator;
    }

    public static void setTriggerEvaluator(RebalanceTriggerEvaluator evaluator) {
        if (evaluator != null) {
            defaultEvaluator = evaluator;
        }
    }

    public static RebalancePlanDto buildPlan(
        List<Lot> openLots,
        List<MatchedLot> matchedLots,
        Map<String, BigDecimal> navMap,
        LocalDate currentDate,
        BigDecimal benchmarkCurrent,
        BigDecimal benchmarkRollingHigh,
        List<BucketEngine.BucketTarget> customTargets,
        String fiscalYear,
        String requestedTriggerType, // SCHEDULED, INDUCED, DRAWDOWN, DRIFT, MANUAL_LUMPSUM
        BigDecimal manualLumpsumAmount
    ) {
        return buildPlan(
            openLots, matchedLots, navMap, currentDate, benchmarkCurrent, benchmarkRollingHigh,
            customTargets, fiscalYear, requestedTriggerType, manualLumpsumAmount, false, getDefaultEvaluator()
        );
    }

    public static RebalancePlanDto buildPlan(
        List<Lot> openLots,
        List<MatchedLot> matchedLots,
        Map<String, BigDecimal> navMap,
        LocalDate currentDate,
        BigDecimal benchmarkCurrent,
        BigDecimal benchmarkRollingHigh,
        List<BucketEngine.BucketTarget> customTargets,
        String fiscalYear,
        String requestedTriggerType,
        BigDecimal manualLumpsumAmount,
        boolean includeRebalance
    ) {
        return buildPlan(
            openLots, matchedLots, navMap, currentDate, benchmarkCurrent, benchmarkRollingHigh,
            customTargets, fiscalYear, requestedTriggerType, manualLumpsumAmount, includeRebalance, getDefaultEvaluator()
        );
    }

    public static RebalancePlanDto buildPlan(
        List<Lot> openLots,
        List<MatchedLot> matchedLots,
        Map<String, BigDecimal> navMap,
        LocalDate currentDate,
        BigDecimal benchmarkCurrent,
        BigDecimal benchmarkRollingHigh,
        List<BucketEngine.BucketTarget> customTargets,
        String fiscalYear,
        String requestedTriggerType,
        BigDecimal manualLumpsumAmount,
        boolean includeRebalance,
        RebalanceTriggerEvaluator triggerEvaluator
    ) {
        return buildPlanInternal(
            openLots, matchedLots, navMap, currentDate, benchmarkCurrent, benchmarkRollingHigh,
            customTargets, fiscalYear, requestedTriggerType, manualLumpsumAmount, includeRebalance, triggerEvaluator, true
        );
    }

    public static RebalancePlanDto buildPlan(
        List<Lot> openLots,
        List<MatchedLot> matchedLots,
        Map<String, BigDecimal> navMap,
        LocalDate currentDate,
        BigDecimal benchmarkCurrent,
        BigDecimal benchmarkRollingHigh,
        List<BucketEngine.BucketTarget> customTargets,
        String fiscalYear,
        String requestedTriggerType,
        BigDecimal manualLumpsumAmount,
        RebalanceTriggerEvaluator triggerEvaluator
    ) {
        return buildPlanInternal(
            openLots, matchedLots, navMap, currentDate, benchmarkCurrent, benchmarkRollingHigh,
            customTargets, fiscalYear, requestedTriggerType, manualLumpsumAmount, false, triggerEvaluator, true
        );
    }

    public static RebalancePlanDto buildPreviewPlan(
        List<Lot> openLots,
        List<MatchedLot> matchedLots,
        Map<String, BigDecimal> navMap,
        LocalDate currentDate,
        BigDecimal benchmarkCurrent,
        BigDecimal benchmarkRollingHigh,
        List<BucketEngine.BucketTarget> customTargets,
        String fiscalYear,
        String requestedTriggerType,
        BigDecimal manualLumpsumAmount
    ) {
        return buildPreviewPlan(
            openLots, matchedLots, navMap, currentDate, benchmarkCurrent, benchmarkRollingHigh,
            customTargets, fiscalYear, requestedTriggerType, manualLumpsumAmount, false, getDefaultEvaluator()
        );
    }

    public static RebalancePlanDto buildPreviewPlan(
        List<Lot> openLots,
        List<MatchedLot> matchedLots,
        Map<String, BigDecimal> navMap,
        LocalDate currentDate,
        BigDecimal benchmarkCurrent,
        BigDecimal benchmarkRollingHigh,
        List<BucketEngine.BucketTarget> customTargets,
        String fiscalYear,
        String requestedTriggerType,
        BigDecimal manualLumpsumAmount,
        boolean includeRebalance
    ) {
        return buildPreviewPlan(
            openLots, matchedLots, navMap, currentDate, benchmarkCurrent, benchmarkRollingHigh,
            customTargets, fiscalYear, requestedTriggerType, manualLumpsumAmount, includeRebalance, getDefaultEvaluator()
        );
    }

    public static RebalancePlanDto buildPreviewPlan(
        List<Lot> openLots,
        List<MatchedLot> matchedLots,
        Map<String, BigDecimal> navMap,
        LocalDate currentDate,
        BigDecimal benchmarkCurrent,
        BigDecimal benchmarkRollingHigh,
        List<BucketEngine.BucketTarget> customTargets,
        String fiscalYear,
        String requestedTriggerType,
        BigDecimal manualLumpsumAmount,
        RebalanceTriggerEvaluator triggerEvaluator
    ) {
        return buildPlanInternal(
            openLots, matchedLots, navMap, currentDate, benchmarkCurrent, benchmarkRollingHigh,
            customTargets, fiscalYear, requestedTriggerType, manualLumpsumAmount, false, triggerEvaluator, false
        );
    }

    public static RebalancePlanDto buildPreviewPlan(
        List<Lot> openLots,
        List<MatchedLot> matchedLots,
        Map<String, BigDecimal> navMap,
        LocalDate currentDate,
        BigDecimal benchmarkCurrent,
        BigDecimal benchmarkRollingHigh,
        List<BucketEngine.BucketTarget> customTargets,
        String fiscalYear,
        String requestedTriggerType,
        BigDecimal manualLumpsumAmount,
        boolean includeRebalance,
        RebalanceTriggerEvaluator triggerEvaluator
    ) {
        return buildPlanInternal(
            openLots, matchedLots, navMap, currentDate, benchmarkCurrent, benchmarkRollingHigh,
            customTargets, fiscalYear, requestedTriggerType, manualLumpsumAmount, includeRebalance, triggerEvaluator, false
        );
    }

    private static RebalancePlanDto buildPlanInternal(
        List<Lot> openLots,
        List<MatchedLot> matchedLots,
        Map<String, BigDecimal> navMap,
        LocalDate currentDate,
        BigDecimal benchmarkCurrent,
        BigDecimal benchmarkRollingHigh,
        List<BucketEngine.BucketTarget> customTargets,
        String fiscalYear,
        String requestedTriggerType,
        BigDecimal manualLumpsumAmount,
        boolean includeRebalance,
        RebalanceTriggerEvaluator triggerEvaluator,
        boolean recordExecution
    ) {
        String planId = UUID.randomUUID().toString();
        LocalDate today = currentDate != null ? currentDate : LocalDate.now();
        String generatedAt = today.atStartOfDay().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);

        // 1. Point-in-Time Bucket Targets
        List<BucketEngine.BucketTarget> baseTargets = (customTargets != null && !customTargets.isEmpty())
            ? customTargets : BucketConfigLoader.getActiveBucketTargets(today);
        BucketConfigLoader.BucketTargetVersion activeVersion = BucketConfigLoader.getActiveVersion(today);
        com.portfolioos.core.config.BucketTargetsConfig v24Config = BucketConfigLoader.loadV24Config();

        // 2. Portfolio Valuation
        BigDecimal liveCorpus = BigDecimal.ZERO;
        Map<String, BigDecimal> fundValuations = new HashMap<>();

        if (openLots != null) {
            for (Lot lot : openLots) {
                BigDecimal nav = com.portfolioos.core.valuation.NavResolver.requireValidNav(navMap, lot, "RebalancePlanEngine.liveCorpus");
                BigDecimal val = lot.remainingUnits().multiply(nav).setScale(2, RoundingMode.HALF_UP);
                liveCorpus = liveCorpus.add(val);
                fundValuations.put(lot.assetId(), fundValuations.getOrDefault(lot.assetId(), BigDecimal.ZERO).add(val));
            }
        }

        boolean isLumpsum = "MANUAL_LUMPSUM".equalsIgnoreCase(requestedTriggerType);

        RebalanceTriggerEvaluator evaluator = (triggerEvaluator != null) ? triggerEvaluator : getDefaultEvaluator();
        if ((isLumpsum || !recordExecution) && evaluator.getRepository() != null && !evaluator.getRepository().isReadOnly()) {
            evaluator = new RebalanceTriggerEvaluator(evaluator.getRepository().asReadOnly());
        }
        RebalanceTriggerEvaluator.TriggerResolution resolution;

        if (isLumpsum || !recordExecution) {
            // Read-only preview or manual lumpsum entry: zero side-effects on trigger history DB
            resolution = evaluator.getCurrentStatus(
                openLots, navMap, benchmarkCurrent, benchmarkRollingHigh, customTargets, activeVersion, today
            );
        } else {
            // Execution: evaluate and record trigger firing in trigger history DB
            resolution = evaluator.evaluateAndRecord(
                planId, openLots, navMap, benchmarkCurrent, benchmarkRollingHigh, customTargets, activeVersion, today
            );
        }

        String resolvedType = requestedTriggerType != null ? requestedTriggerType : (isLumpsum ? "MANUAL_LUMPSUM" : resolution.triggerType());
        String reasonCode = isLumpsum ? "USER_LUMPSUM_ENTRY" : resolution.reasonCode();
        String reasonLabel = isLumpsum ? "Manual Lump-Sum Entry" : resolution.reasonLabel();

        RebalanceTriggerDto trigger = new RebalanceTriggerDto(
            resolvedType,
            reasonCode,
            reasonLabel,
            "March/September Reconstitution Window",
            resolution.drawdownContext(),
            resolution != null ? resolution.driftedBuckets() : List.of()
        );

        // Derive Dynamic Regime-Shifted Targets
        double ddPct = (resolution != null && resolution.drawdownContext() != null)
            ? resolution.drawdownContext().currentDrawdownPct() : 0.0;

        BigDecimal liquidCurVal = BigDecimal.ZERO;
        BigDecimal sellSideActiveCorpus = BigDecimal.ZERO;
        if (openLots != null) {
            for (Lot lot : openLots) {
                BucketEngine.Bucket b = BucketEngine.classifyAssetToBucket(lot.assetId(), lot.assetName());
                BigDecimal nav = com.portfolioos.core.valuation.NavResolver.requireValidNav(navMap, lot, "RebalancePlanEngine.activeCorpus");
                BigDecimal lotVal = lot.remainingUnits().multiply(nav).setScale(2, RoundingMode.HALF_UP);
                if (b != BucketEngine.Bucket.LEGACY_HOLDINGS) {
                    sellSideActiveCorpus = sellSideActiveCorpus.add(lotVal);
                }
                BucketEngine.Bucket mappedB = resolveTargetBucket(b, baseTargets);
                if (mappedB == BucketEngine.Bucket.LIQUID_BUFFER || mappedB == BucketEngine.Bucket.LIQUIDITY_ARBITRAGE) {
                    liquidCurVal = liquidCurVal.add(lotVal);
                }
            }
        }
        BigDecimal currentLiquidPct = sellSideActiveCorpus.compareTo(BigDecimal.ZERO) > 0
            ? liquidCurVal.multiply(new BigDecimal("100")).divide(sellSideActiveCorpus, 2, RoundingMode.HALF_UP)
            : BigDecimal.ZERO;

        List<BucketEngine.BucketTarget> activeTargets = BucketEngine.calculateRegimeShiftedTargets(baseTargets, ddPct, currentLiquidPct, v24Config);

        // Exemption status before trade
        ExemptionTracker.ExemptionStatus exBefore = ExemptionTracker.calculateExemptionStatus(matchedLots != null ? matchedLots : List.of(), fiscalYear);
        BigDecimal headroomBefore = new BigDecimal(exBefore.exemptionRemaining());

        // 3. Sell Side Sourcing Logic
        BigDecimal totalPool;
        SellSidePlanDto sellSide = null;
        BigDecimal soldArbitrageAmount = BigDecimal.ZERO;
        BigDecimal soldLegacyAmount = BigDecimal.ZERO;
        BigDecimal soldCoreAmount = BigDecimal.ZERO;
        Map<BucketEngine.Bucket, BigDecimal> bucketSoldAmounts = new HashMap<>();
        Map<String, BigDecimal> fundSoldAmounts = new HashMap<>();
        boolean isUrgent = PortfolioConstants.isUrgentRebalance(ddPct);
        List<Lot> workingLots = new ArrayList<>(openLots != null ? openLots : List.of());

        if (isLumpsum) {
            if (manualLumpsumAmount == null || manualLumpsumAmount.compareTo(BigDecimal.ZERO) <= 0) {
                throw new IllegalArgumentException("Lump-sum rebalance simulation requires a valid positive manualLumpsumAmount.");
            }
        }

        boolean hasSellSide = resolution.hasSellSide() ||
            (requestedTriggerType != null && ("DRIFT".equalsIgnoreCase(requestedTriggerType) || "SCHEDULED".equalsIgnoreCase(requestedTriggerType) || "DRAWDOWN".equalsIgnoreCase(requestedTriggerType)));

        if (isLumpsum && !includeRebalance) {
            totalPool = manualLumpsumAmount;
            sellSide = new SellSidePlanDto(
                BigDecimal.ZERO,
                List.of(
                    new WaterfallTierDto("ARBITRAGE_BUFFER", "Arbitrage Buffer", BigDecimal.ZERO, BigDecimal.ZERO, "NO_TRIGGER_ACTIVE", List.of()),
                    new WaterfallTierDto("LEGACY_FUND", "Legacy Fund Lots", BigDecimal.ZERO, BigDecimal.ZERO, "NO_TRIGGER_ACTIVE", List.of()),
                    new WaterfallTierDto("CORE_FUND", "Core Fund Lots", BigDecimal.ZERO, BigDecimal.ZERO, "NO_TRIGGER_ACTIVE", List.of())
                ),
                new TaxSummaryDto(BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, headroomBefore, headroomBefore)
            );
        } else if (!isLumpsum && !hasSellSide) {
            totalPool = BigDecimal.ZERO;
            sellSide = new SellSidePlanDto(
                BigDecimal.ZERO,
                List.of(
                    new WaterfallTierDto("ARBITRAGE_BUFFER", "Arbitrage Buffer", BigDecimal.ZERO, BigDecimal.ZERO, "NO_TRIGGER_ACTIVE", List.of()),
                    new WaterfallTierDto("LEGACY_FUND", "Legacy Fund Lots", BigDecimal.ZERO, BigDecimal.ZERO, "NO_TRIGGER_ACTIVE", List.of()),
                    new WaterfallTierDto("CORE_FUND", "Core Fund Lots", BigDecimal.ZERO, BigDecimal.ZERO, "NO_TRIGGER_ACTIVE", List.of())
                ),
                new TaxSummaryDto(BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, headroomBefore, headroomBefore)
            );
        } else {
            // Sell-side trigger active OR (isLumpsum && includeRebalance == true)
            // Calculate true excess drift across over-allocated buckets
            BigDecimal poolNeeded = BigDecimal.ZERO;
            Map<BucketEngine.Bucket, BigDecimal> bucketTrims = new java.util.LinkedHashMap<>();
            BigDecimal totalDeficit = BigDecimal.ZERO;
            double maxAbsDrift = 0.0;

            if (activeTargets != null && sellSideActiveCorpus.compareTo(BigDecimal.ZERO) > 0) {
                for (BucketEngine.BucketTarget target : activeTargets) {
                    BigDecimal targetPct = target.targetPct();
                    BigDecimal bandPct = target.bandPct() != null ? target.bandPct() : new BigDecimal("5.0");
                    BigDecimal targetVal = sellSideActiveCorpus.multiply(targetPct).divide(new BigDecimal("100"), 2, RoundingMode.HALF_UP);

                    BigDecimal curVal = BigDecimal.ZERO;
                    if (openLots != null) {
                        for (Lot lot : openLots) {
                            BucketEngine.Bucket b = BucketEngine.classifyAssetToBucket(lot.assetId(), lot.assetName());
                            BucketEngine.Bucket mappedB = resolveTargetBucket(b, activeTargets);
                            if (target.bucket() == mappedB) {
                                BigDecimal nav = com.portfolioos.core.valuation.NavResolver.requireValidNav(navMap, lot, "RebalancePlanEngine.excessVal");
                                curVal = curVal.add(lot.remainingUnits().multiply(nav));
                            }
                        }
                    }
                    if (curVal.compareTo(targetVal) > 0) {
                        BigDecimal excessVal = curVal.subtract(targetVal);
                        BigDecimal curWeightPct = curVal.multiply(new BigDecimal("100")).divide(sellSideActiveCorpus, 4, RoundingMode.HALF_UP);
                    BigDecimal driftPts = curWeightPct.subtract(targetPct);
                    maxAbsDrift = Math.max(maxAbsDrift, driftPts.abs().doubleValue());
                    boolean isLiquid = (target.bucket() == BucketEngine.Bucket.LIQUID_BUFFER || target.bucket() == BucketEngine.Bucket.LIQUIDITY_ARBITRAGE);
                    boolean isDrawdownLiquidDeploy = isLiquid && ("DRAWDOWN".equalsIgnoreCase(resolvedType) || ddPct >= 10.0);
                    // F3: Only trim an active bucket if it breached its drift band (or is a Drawdown Rung liquid buffer deployment)
                    if (!isDrawdownLiquidDeploy && driftPts.compareTo(bandPct) <= 0) {
                        continue;
                    }

                    if (excessVal.compareTo(BigDecimal.ZERO) > 0) {
                        bucketTrims.put(target.bucket(), excessVal);
                        poolNeeded = poolNeeded.add(excessVal);
                    }
                } else if (curVal.compareTo(targetVal) < 0) {
                    BigDecimal curWeightPct = sellSideActiveCorpus.compareTo(BigDecimal.ZERO) > 0
                        ? curVal.multiply(new BigDecimal("100")).divide(sellSideActiveCorpus, 4, RoundingMode.HALF_UP)
                        : BigDecimal.ZERO;
                    BigDecimal driftPts = curWeightPct.subtract(targetPct);
                    maxAbsDrift = Math.max(maxAbsDrift, driftPts.abs().doubleValue());
                    totalDeficit = totalDeficit.add(targetVal.subtract(curVal));
                }
            }
        }

        // Step 0: Legacy holdings liquidation runs unconditionally before everything else.
        // All eligible LTCG and loss-making legacy lots are liquidated with no stalling at deficit/exemption limits.
        BigDecimal totalLegacyValue = BigDecimal.ZERO;
        if (openLots != null) {
            for (Lot lot : openLots) {
                BucketEngine.Bucket b = BucketEngine.classifyAssetToBucket(lot.assetId(), lot.assetName());
                if (b == BucketEngine.Bucket.LEGACY_HOLDINGS) {
                    BigDecimal nav = com.portfolioos.core.valuation.NavResolver.requireValidNav(navMap, lot, "RebalancePlanEngine.legacyVal");
                    totalLegacyValue = totalLegacyValue.add(lot.remainingUnits().multiply(nav));
                }
            }
        }
        Map<BucketEngine.Bucket, BigDecimal> orderedTrims = new java.util.LinkedHashMap<>();
        if (totalLegacyValue.compareTo(BigDecimal.ZERO) > 0) {
            orderedTrims.put(BucketEngine.Bucket.LEGACY_HOLDINGS, totalLegacyValue.setScale(2, RoundingMode.HALF_UP));
        }
        if (bucketTrims.containsKey(BucketEngine.Bucket.LIQUID_BUFFER)) {
            orderedTrims.put(BucketEngine.Bucket.LIQUID_BUFFER, bucketTrims.get(BucketEngine.Bucket.LIQUID_BUFFER));
        } else if (bucketTrims.containsKey(BucketEngine.Bucket.LIQUIDITY_ARBITRAGE)) {
            orderedTrims.put(BucketEngine.Bucket.LIQUIDITY_ARBITRAGE, bucketTrims.get(BucketEngine.Bucket.LIQUIDITY_ARBITRAGE));
        }
        for (Map.Entry<BucketEngine.Bucket, BigDecimal> entry : bucketTrims.entrySet()) {
            if (!orderedTrims.containsKey(entry.getKey())) {
                orderedTrims.put(entry.getKey(), entry.getValue());
            }
        }
        bucketTrims = orderedTrims;
        if (totalLegacyValue.compareTo(BigDecimal.ZERO) > 0) {
            poolNeeded = poolNeeded.add(totalLegacyValue.setScale(2, RoundingMode.HALF_UP));
        }

        if (isLumpsum) {
            totalPool = poolNeeded.add(manualLumpsumAmount);
        } else {
            totalPool = poolNeeded;
        }

        List<WaterfallTierDto> waterfallTiers = new ArrayList<>();
        BigDecimal poolRemaining = poolNeeded;

        double currentDd = (resolution != null && resolution.drawdownContext() != null)
            ? resolution.drawdownContext().currentDrawdownPct() : 0.0;
        isUrgent = PortfolioConstants.isUrgentRebalance(currentDd);

        List<com.portfolioos.core.valuation.RebalanceWaterfallEngine.WaterfallStep> allSteps = new ArrayList<>();
        BigDecimal totalTaxEstimate = BigDecimal.ZERO;
        BigDecimal currentHeadroom = headroomBefore;

        workingLots = new ArrayList<>(openLots != null ? openLots : List.of());

        for (Map.Entry<BucketEngine.Bucket, BigDecimal> entry : bucketTrims.entrySet()) {
            BucketEngine.Bucket b = entry.getKey();
            BigDecimal neededForBucket = entry.getValue();

            boolean isLiquid = (b == BucketEngine.Bucket.LIQUID_BUFFER || b == BucketEngine.Bucket.LIQUIDITY_ARBITRAGE);
            boolean isDrawdownLiquidDeploy = isLiquid && ("DRAWDOWN".equalsIgnoreCase(resolvedType) || ddPct >= 10.0);
            boolean isStep0Legacy = (b == BucketEngine.Bucket.LEGACY_HOLDINGS);

            if (isStep0Legacy) {
                com.portfolioos.core.valuation.RebalanceWaterfallEngine.WaterfallResult res =
                    com.portfolioos.core.valuation.RebalanceWaterfallEngine.buildTrimWaterfall(
                        b, neededForBucket, workingLots, navMap != null ? navMap : Map.of(),
                        currentHeadroom, isUrgent, today, fiscalYear, false, true, false
                    );
                if (res.steps() != null) {
                    allSteps.addAll(res.steps());
                    currentHeadroom = currentHeadroom.subtract(res.ltcgExemptionConsumed()).max(BigDecimal.ZERO);
                    totalTaxEstimate = totalTaxEstimate.add(res.totalTaxDrag());
                    updateWorkingLots(workingLots, res.steps());
                }
            } else if (isDrawdownLiquidDeploy) {
                // Deploy exact rung excess (100% of the rung delta, no dampening)
                com.portfolioos.core.valuation.RebalanceWaterfallEngine.WaterfallResult res =
                    com.portfolioos.core.valuation.RebalanceWaterfallEngine.buildTrimWaterfall(
                        b, neededForBucket, workingLots, navMap != null ? navMap : Map.of(),
                        currentHeadroom, isUrgent, today, fiscalYear, false, true, true
                    );
                if (res.steps() != null) {
                    allSteps.addAll(res.steps());
                    currentHeadroom = currentHeadroom.subtract(res.ltcgExemptionConsumed()).max(BigDecimal.ZERO);
                    totalTaxEstimate = totalTaxEstimate.add(res.totalTaxDrag());
                    updateWorkingLots(workingLots, res.steps());
                }
            } else {
                // 2-Case Tax-Aware Trim Sizing for overweight buckets during DRIFT / SCHEDULED_MAINTENANCE:
                // Step A: allowTaxable = false up to excessVal (neededForBucket)
                com.portfolioos.core.valuation.RebalanceWaterfallEngine.WaterfallResult stepA =
                    com.portfolioos.core.valuation.RebalanceWaterfallEngine.buildTrimWaterfall(
                        b, neededForBucket, workingLots, navMap != null ? navMap : Map.of(),
                        currentHeadroom, isUrgent, today, fiscalYear, false, false, false
                    );
                if (stepA.steps() != null) {
                    allSteps.addAll(stepA.steps());
                    currentHeadroom = currentHeadroom.subtract(stepA.ltcgExemptionConsumed()).max(BigDecimal.ZERO);
                    totalTaxEstimate = totalTaxEstimate.add(stepA.totalTaxDrag());
                    updateWorkingLots(workingLots, stepA.steps());
                }

                // Step B: If remaining excess > minTradeAmountInr, trim taxable fraction (50%)
                BigDecimal remExcess = neededForBucket.subtract(stepA.satisfiedAmount()).max(BigDecimal.ZERO);
                BigDecimal minOrder = v24Config.globalInvariants().minTradeAmountInr();
                BigDecimal taxableTrimFraction = v24Config.globalInvariants().taxableTrimFraction() != null
                    ? v24Config.globalInvariants().taxableTrimFraction() : new BigDecimal("0.50");

                if (remExcess.compareTo(minOrder) > 0) {
                    BigDecimal taxableTrimTarget = remExcess.multiply(taxableTrimFraction).setScale(2, RoundingMode.HALF_UP);
                    if (taxableTrimTarget.compareTo(minOrder) >= 0) {
                        com.portfolioos.core.valuation.RebalanceWaterfallEngine.WaterfallResult stepB =
                            com.portfolioos.core.valuation.RebalanceWaterfallEngine.buildTrimWaterfall(
                                b, taxableTrimTarget, workingLots, navMap != null ? navMap : Map.of(),
                                currentHeadroom, isUrgent, today, fiscalYear, false, true, false
                            );
                        if (stepB.steps() != null) {
                            allSteps.addAll(stepB.steps());
                            currentHeadroom = currentHeadroom.subtract(stepB.ltcgExemptionConsumed()).max(BigDecimal.ZERO);
                            totalTaxEstimate = totalTaxEstimate.add(stepB.totalTaxDrag());
                            updateWorkingLots(workingLots, stepB.steps());
                        }
                    }
                }
            }
        }

        BigDecimal totalGain = BigDecimal.ZERO;
        BigDecimal grossStcgEquity = BigDecimal.ZERO;
        BigDecimal grossStcgSlab = BigDecimal.ZERO;
        BigDecimal grossStcl = BigDecimal.ZERO;
        BigDecimal grossLtcgEquity = BigDecimal.ZERO;
        BigDecimal grossLtcgNonEquity = BigDecimal.ZERO;
        BigDecimal grossLtcl = BigDecimal.ZERO;

        List<RebalanceLotImpactDto> soldArbitrageLots = new ArrayList<>();
        soldArbitrageAmount = BigDecimal.ZERO;
        List<RebalanceLotImpactDto> soldLegacyLots = new ArrayList<>();
        soldLegacyAmount = BigDecimal.ZERO;
        List<RebalanceLotImpactDto> soldCoreLots = new ArrayList<>();
        soldCoreAmount = BigDecimal.ZERO;

        if (!allSteps.isEmpty()) {
            for (com.portfolioos.core.valuation.RebalanceWaterfallEngine.WaterfallStep step : allSteps) {
                Lot origLot = null;
                if (openLots != null) {
                    for (Lot l : openLots) {
                        if (l.lotId() != null && l.lotId().equals(step.lotId())) {
                            origLot = l;
                            break;
                        }
                    }
                }

                if (origLot == null || origLot.acquisitionDate() == null) {
                    throw new IllegalStateException("CRITICAL REBALANCE AUDIT FAILURE: Lot " + step.lotId() + " (" + step.assetId() + ") missing original lot metadata or acquisition date in open lots pool");
                }

                totalGain = totalGain.add(step.realizedGain());

                // Income-tax Act, 2025 Section 108 & 111 Statutory Loss Accumulation
                boolean isLongTerm = "LONG_TERM".equals(step.taxTerm());
                AssetCategory stepCat = TaxClassifier.detectCategory(step.assetId(), step.assetName());
                if (step.realizedGain().compareTo(BigDecimal.ZERO) < 0) {
                    if (isLongTerm) {
                        grossLtcl = grossLtcl.add(step.realizedGain().abs());
                    } else {
                        grossStcl = grossStcl.add(step.realizedGain().abs());
                    }
                } else {
                    if (isLongTerm) {
                        if (stepCat == AssetCategory.EQUITY) {
                            grossLtcgEquity = grossLtcgEquity.add(step.realizedGain());
                        } else {
                            grossLtcgNonEquity = grossLtcgNonEquity.add(step.realizedGain());
                        }
                    } else {
                        if (stepCat == AssetCategory.EQUITY) {
                            grossStcgEquity = grossStcgEquity.add(step.realizedGain());
                        } else {
                            grossStcgSlab = grossStcgSlab.add(step.realizedGain());
                        }
                    }
                }
            }
        }

        // Income-tax Act, 2025 Section 108 / ITA 1961 Section 70 & 74 Statutory Loss Netting
        if (triggerEvaluator != null && triggerEvaluator.getRepository() != null) {
            var bf = triggerEvaluator.getRepository().getLossCarryForward(fiscalYear);
            if (bf.isPresent()) {
                if (bf.get().stclBroughtForward() != null) {
                    grossStcl = grossStcl.add(bf.get().stclBroughtForward());
                }
                if (bf.get().ltclBroughtForward() != null) {
                    grossLtcl = grossLtcl.add(bf.get().ltclBroughtForward());
                }
            }
        }
        TaxRulesConfig rules = TaxRulesLoader.loadRules(fiscalYear);
        Section70NettingResult nettingResult = applySection70Netting(
            grossStcgEquity,
            grossStcgSlab,
            grossStcl,
            grossLtcgEquity,
            grossLtcgNonEquity,
            grossLtcl,
            headroomBefore,
            rules
        );

        BigDecimal totalLtcgExempt = nettingResult.ltcgExemptionUsed();
        BigDecimal totalStcgTaxable = nettingResult.netTaxableStcgEquity().add(nettingResult.netTaxableStcgSlab());
        totalTaxEstimate = nettingResult.totalNetTaxEstimate();
        BigDecimal exemptionHeadroomAfter = nettingResult.remainingHeadroomAfter();

        // F5 Second Pass: Align DTO lot-level tax estimates with Section 70 statutory netting
        List<com.portfolioos.core.valuation.RebalanceWaterfallEngine.WaterfallStep> alignedSteps =
            com.portfolioos.core.valuation.RebalanceWaterfallEngine.prorateSection70Netting(allSteps, nettingResult, rules);

        if (!alignedSteps.isEmpty()) {
            for (com.portfolioos.core.valuation.RebalanceWaterfallEngine.WaterfallStep step : alignedSteps) {
                Lot origLot = null;
                if (openLots != null) {
                    for (Lot l : openLots) {
                        if (l.lotId() != null && l.lotId().equals(step.lotId())) {
                            origLot = l;
                            break;
                        }
                    }
                }

                long holdingDays = ChronoUnit.DAYS.between(origLot.acquisitionDate(), today);
                BigDecimal costBasis = step.proceeds().subtract(step.realizedGain()).max(BigDecimal.ZERO);

                // Read aligned tax metadata from WaterfallStep
                String regime = step.taxRegime();
                BigDecimal exempt = step.exemptionApplied();
                BigDecimal taxable = step.taxableAmount();

                RebalanceLotImpactDto lotImpact = new RebalanceLotImpactDto(
                    step.lotId(),
                    step.assetId(),
                    step.assetName(),
                    origLot.acquisitionDate().toString(),
                    holdingDays,
                    step.unitsSold(),
                    costBasis,
                    step.proceeds(),
                    step.realizedGain(),
                    step.taxTerm(),
                    new LotTaxImpactDto(regime, exempt, taxable, step.taxDrag(), step.lossOffsetApplied()),
                    step.lossOffsetApplied()
                );

                BucketEngine.Bucket rawBucket = origLot != null ? BucketEngine.classifyAssetToBucket(origLot.assetId(), origLot.assetName()) : null;
                BucketEngine.Bucket lotBucket = resolveTargetBucket(rawBucket, activeTargets);
                boolean isArbitrageLot = (lotBucket == BucketEngine.Bucket.LIQUID_BUFFER || lotBucket == BucketEngine.Bucket.LIQUIDITY_ARBITRAGE);

                if (isArbitrageLot) {
                    soldArbitrageLots.add(lotImpact);
                    soldArbitrageAmount = soldArbitrageAmount.add(step.proceeds());
                    bucketSoldAmounts.put(lotBucket, bucketSoldAmounts.getOrDefault(lotBucket, BigDecimal.ZERO).add(step.proceeds()));
                } else if (rawBucket == BucketEngine.Bucket.LEGACY_HOLDINGS || step.tier() == com.portfolioos.core.valuation.WaterfallTier.LEGACY_FUND) {
                    soldLegacyLots.add(lotImpact);
                    soldLegacyAmount = soldLegacyAmount.add(step.proceeds());
                } else {
                    soldCoreLots.add(lotImpact);
                    soldCoreAmount = soldCoreAmount.add(step.proceeds());
                    bucketSoldAmounts.put(lotBucket, bucketSoldAmounts.getOrDefault(lotBucket, BigDecimal.ZERO).add(step.proceeds()));
                }
                if (step.assetId() != null) {
                    String fk = step.assetId().toLowerCase().trim();
                    fundSoldAmounts.put(fk, fundSoldAmounts.getOrDefault(fk, BigDecimal.ZERO).add(step.proceeds()));
                }
            }
        }

        // Tier 1: Arbitrage Buffer
        waterfallTiers.add(new WaterfallTierDto(
            "ARBITRAGE_BUFFER",
            "Arbitrage Buffer",
            liquidCurVal,
            soldArbitrageAmount,
            soldArbitrageAmount.compareTo(BigDecimal.ZERO) == 0 ? (liquidCurVal.compareTo(BigDecimal.ZERO) == 0 ? "FULLY_DEPLOYED" : "NO_TRIGGER_ACTIVE") : null,
            soldArbitrageLots
        ));

        // Tier 2: Legacy Fund Lots
        waterfallTiers.add(new WaterfallTierDto(
            "LEGACY_FUND",
            "Legacy Fund Lots",
            totalLegacyValue,
            soldLegacyAmount,
            soldLegacyAmount.compareTo(BigDecimal.ZERO) == 0 ? "NO_TRIMMABLE_LOTS" : null,
            soldLegacyLots
        ));

        // Tier 3: Core Fund Lots
        waterfallTiers.add(new WaterfallTierDto(
            "CORE_FUND",
            "Core Fund Lots",
            soldCoreAmount,
            soldCoreAmount,
            soldCoreAmount.compareTo(BigDecimal.ZERO) == 0 ? ((soldArbitrageAmount.compareTo(BigDecimal.ZERO) > 0 || soldLegacyAmount.compareTo(BigDecimal.ZERO) > 0) ? "COVERED_BY_PRIOR_TIERS" : "NO_TRIMMABLE_LOTS") : null,
            soldCoreLots
        ));

        TaxSummaryDto taxSummary = new TaxSummaryDto(
            totalGain,
            totalLtcgExempt,
            totalStcgTaxable,
            totalTaxEstimate,
            headroomBefore,
            exemptionHeadroomAfter
        );

            BigDecimal actualSoldAmount = soldArbitrageAmount.add(soldLegacyAmount).add(soldCoreAmount);
            if (!isLumpsum) {
                totalPool = actualSoldAmount;
            } else {
                totalPool = actualSoldAmount.add(manualLumpsumAmount != null ? manualLumpsumAmount : BigDecimal.ZERO);
            }

            sellSide = new SellSidePlanDto(actualSoldAmount, waterfallTiers, taxSummary);
        }

        // 4. Dynamic Buy Side Allocations Resolving to REAL Portfolio Fund ISINs
        BigDecimal freshCash = isLumpsum ? (manualLumpsumAmount != null ? manualLumpsumAmount : BigDecimal.ZERO) : ((sellSide == null || sellSide.totalRequired() == null || sellSide.totalRequired().compareTo(BigDecimal.ZERO) == 0) ? totalPool : BigDecimal.ZERO);
        BigDecimal postCorpus = liveCorpus.add(freshCash);

        TriggerHistoryRepository historyRepo = (triggerEvaluator != null && triggerEvaluator.getRepository() != null)
            ? (recordExecution ? triggerEvaluator.getRepository() : triggerEvaluator.getRepository().asReadOnly())
            : null;
        BucketEngine.RebalanceEngineResult bucketResult = BucketEngine.evaluateRebalance(
            openLots, matchedLots, navMap, today, benchmarkCurrent, benchmarkRollingHigh, baseTargets, fiscalYear, historyRepo
        );

        Map<BucketEngine.Bucket, BucketEngine.BucketStatus> statusMap = new HashMap<>();
        BigDecimal activeCorpus = BigDecimal.ZERO;
        if (bucketResult != null && bucketResult.bucketStatuses() != null) {
            for (BucketEngine.BucketStatus s : bucketResult.bucketStatuses()) {
                statusMap.put(s.bucket(), s);
                if (s.bucket() != BucketEngine.Bucket.LEGACY_HOLDINGS) {
                    activeCorpus = activeCorpus.add(s.currentValue());
                }
            }
        }
        BigDecimal newInflowsToActive = soldLegacyAmount.add(
            isLumpsum && manualLumpsumAmount != null ? manualLumpsumAmount : BigDecimal.ZERO
        );
        BigDecimal postActiveCorpus = activeCorpus.add(newInflowsToActive);

        Map<BucketEngine.Bucket, BigDecimal> bucketShortfalls = new HashMap<>();
        BigDecimal totalShortfall = BigDecimal.ZERO;

        for (BucketEngine.BucketTarget target : activeTargets) {
            BucketEngine.BucketStatus status = statusMap.get(target.bucket());
            BigDecimal curVal = status != null ? status.currentValue() : BigDecimal.ZERO;
            BigDecimal targetVal = postActiveCorpus.multiply(target.targetPct()).divide(new BigDecimal("100"), 2, RoundingMode.HALF_UP);

            BigDecimal shortfall = targetVal.subtract(curVal).max(BigDecimal.ZERO);
            if (isLumpsum && ddPct >= 10.0) {
                if (target.bucket() == BucketEngine.Bucket.LIQUID_BUFFER || target.bucket() == BucketEngine.Bucket.LIQUIDITY_ARBITRAGE
                    || target.bucket() == BucketEngine.Bucket.GOLD_SILVER || target.bucket() == BucketEngine.Bucket.HEDGE_COMMODITY) {
                    shortfall = BigDecimal.ZERO;
                }
            }
            bucketShortfalls.put(target.bucket(), shortfall);
            totalShortfall = totalShortfall.add(shortfall);
        }

        // Determine TriggerType for v3.0 routing
        com.portfolioos.core.service.RebalanceTriggerEvaluator.TriggerType tType;
        if ("SCHEDULED".equalsIgnoreCase(resolvedType) || "SCHEDULED_MAINTENANCE".equalsIgnoreCase(resolvedType)) {
            tType = com.portfolioos.core.service.RebalanceTriggerEvaluator.TriggerType.SCHEDULED_MAINTENANCE;
        } else if ("DRAWDOWN".equalsIgnoreCase(resolvedType)) {
            tType = com.portfolioos.core.service.RebalanceTriggerEvaluator.TriggerType.DRAWDOWN;
        } else if ("DRIFT".equalsIgnoreCase(resolvedType)) {
            tType = com.portfolioos.core.service.RebalanceTriggerEvaluator.TriggerType.DRIFT;
        } else if ("CASH_INFLOW_NEEDED".equalsIgnoreCase(resolvedType)) {
            tType = com.portfolioos.core.service.RebalanceTriggerEvaluator.TriggerType.CASH_INFLOW_NEEDED;
        } else if (isLumpsum && ddPct >= 10.0) {
            tType = com.portfolioos.core.service.RebalanceTriggerEvaluator.TriggerType.DRAWDOWN;
        } else {
            tType = com.portfolioos.core.service.RebalanceTriggerEvaluator.TriggerType.NONE;
        }

        boolean hasWaterfallBuckets = activeTargets != null && activeTargets.stream().anyMatch(t -> t.bucket() == BucketEngine.Bucket.GOLD_SILVER || t.bucket() == BucketEngine.Bucket.LIQUID_BUFFER);
        if (v24Config == null) {
            v24Config = BucketConfigLoader.loadV24Config();
        }
        com.portfolioos.core.valuation.RebalanceWaterfallEngine.RoutingResult routingResult = null;

        if (hasWaterfallBuckets) {
            BigDecimal coreTrimProceeds = bucketSoldAmounts.getOrDefault(BucketEngine.Bucket.EQUITY_CORE, BigDecimal.ZERO);
            BigDecimal generalPool = totalPool.subtract(coreTrimProceeds).max(BigDecimal.ZERO);
            BigDecimal effectiveActiveCorpus = postActiveCorpus.compareTo(BigDecimal.ZERO) > 0 ? postActiveCorpus : sellSideActiveCorpus;

            Map<com.portfolioos.core.config.BucketTargetsConfig.BucketType, BigDecimal> postSellValues =
                new java.util.EnumMap<>(com.portfolioos.core.config.BucketTargetsConfig.BucketType.class);
            Map<com.portfolioos.core.config.BucketTargetsConfig.BucketType, BigDecimal> targetWeightsPct =
                new java.util.EnumMap<>(com.portfolioos.core.config.BucketTargetsConfig.BucketType.class);

            for (BucketEngine.BucketTarget target : activeTargets) {
                com.portfolioos.core.config.BucketTargetsConfig.BucketType bType = mapToV24BucketType(target.bucket());
                BigDecimal curVal = statusMap.containsKey(target.bucket()) ? statusMap.get(target.bucket()).currentValue() : BigDecimal.ZERO;
                BigDecimal soldVal = bucketSoldAmounts.getOrDefault(target.bucket(), BigDecimal.ZERO);
                BigDecimal postVal = curVal.subtract(soldVal).max(BigDecimal.ZERO);
                postSellValues.put(bType, postSellValues.getOrDefault(bType, BigDecimal.ZERO).add(postVal));
                targetWeightsPct.put(bType, targetWeightsPct.getOrDefault(bType, BigDecimal.ZERO).add(target.targetPct()));
            }

            routingResult = com.portfolioos.core.valuation.RebalanceWaterfallEngine.routeProceedsV24(
                v24Config,
                tType,
                coreTrimProceeds,
                generalPool,
                effectiveActiveCorpus,
                postSellValues,
                targetWeightsPct
            );
        }

        List<RebalanceBucketAllocationDto> buyBuckets = new ArrayList<>();
        BigDecimal totalNonRoutedAllocated = BigDecimal.ZERO;

        for (BucketEngine.BucketTarget target : activeTargets) {
            String bucketName = target.bucket().name();
            double targetPct = target.targetPct().doubleValue();

            BucketEngine.BucketStatus status = statusMap.get(target.bucket());
            BigDecimal curVal = status != null ? status.currentValue() : BigDecimal.ZERO;
            double currentPct = (status != null && status.currentPct() != null) ? status.currentPct().doubleValue() : targetPct;

            BigDecimal amountAllocated = BigDecimal.ZERO;
            BigDecimal shortfall = bucketShortfalls.getOrDefault(target.bucket(), BigDecimal.ZERO);

            if (routingResult != null) {
                com.portfolioos.core.config.BucketTargetsConfig.BucketType bType = mapToV24BucketType(target.bucket());
                amountAllocated = routingResult.bucketBuysInr().getOrDefault(bType, BigDecimal.ZERO);
            } else if ("CASH_INFLOW_NEEDED".equals(resolvedType)) {
                amountAllocated = BigDecimal.ZERO;
            } else if (totalShortfall.compareTo(BigDecimal.ZERO) > 0 && shortfall.compareTo(BigDecimal.ZERO) > 0) {
                amountAllocated = totalPool.multiply(shortfall).divide(totalShortfall, 2, RoundingMode.HALF_UP).min(shortfall);
                totalNonRoutedAllocated = totalNonRoutedAllocated.add(amountAllocated);
            }

            BigDecimal soldFromBucket = bucketSoldAmounts.getOrDefault(target.bucket(), BigDecimal.ZERO);
            if (soldFromBucket.compareTo(curVal) > 0) {
                throw new IllegalStateException("RebalancePlanEngine: Trim proceeds for bucket " + target.bucket() +
                    " (" + soldFromBucket + ") exceed pre-rebalance valuation (" + curVal + ")");
            }
            BigDecimal postVal = curVal.subtract(soldFromBucket).add(amountAllocated);
            double postPct = (postActiveCorpus.compareTo(BigDecimal.ZERO) > 0) ?
                Math.round((postVal.doubleValue() / postActiveCorpus.doubleValue()) * 1000.0) / 10.0 : currentPct;

            List<FundAllocationDto> realFunds = resolveRealFundBreakdown(target.bucket(), amountAllocated, activeVersion, openLots, navMap, liveCorpus, postCorpus, fundSoldAmounts);

            buyBuckets.add(new RebalanceBucketAllocationDto(
                bucketName,
                targetPct,
                currentPct,
                postPct,
                amountAllocated,
                realFunds
            ));
        }

        BigDecimal cashOverflow = (routingResult != null)
            ? routingResult.cashOverflowInr()
            : ("CASH_INFLOW_NEEDED".equals(resolvedType)
                ? BigDecimal.ZERO
                : totalPool.subtract(totalNonRoutedAllocated).max(BigDecimal.ZERO));
        BuySidePlanDto buySide = new BuySidePlanDto(totalPool, isLumpsum, buyBuckets, cashOverflow);

        // 5. Templated Narrative
        List<String> paragraphs = new ArrayList<>();
        if (benchmarkCurrent == null || benchmarkRollingHigh == null) {
            paragraphs.add("Notice: Drawdown protection is currently INACTIVE (no live benchmark index data source configured). Portfolio is operating under DRIFT & SCHEDULED rebalance rules.");
        }
        String headline;
        ddPct = resolution.drawdownContext().currentDrawdownPct();
        BigDecimal high = resolution.drawdownContext().rollingHighValue();

        ManualLumpsumMetaDto manualLumpsumMeta = null;
        if (isLumpsum) {
            String modeNote = includeRebalance ? "Manual Lump-Sum + Portfolio Rebalance" : "Manual Lump-Sum Only (No Sales)";
            manualLumpsumMeta = new ManualLumpsumMetaDto(manualLumpsumAmount, today.toString(), modeNote, includeRebalance);

            if (includeRebalance) {
                headline = String.format("Manual Lump-Sum (₹%,d) + Rebalance Liquidations — Combined Redeployment (Config %s)",
                    manualLumpsumAmount.longValue(), activeVersion.versionId());
                paragraphs.add(String.format("Entered manual lump-sum of ₹%,d combined with portfolio rebalance liquidations.", manualLumpsumAmount.longValue()));
            } else {
                headline = String.format("Manual Lump-Sum Inflow (₹%,d) — Redeploying per Target Allocation (Config %s)",
                    manualLumpsumAmount.longValue(), activeVersion.versionId());
                paragraphs.add(String.format("Entered manual capital inflow of ₹%,d for standalone deployment (no holdings sold).", manualLumpsumAmount.longValue()));
            }
            paragraphs.add(String.format("Current portfolio drawdown is %.1f%% below rolling high of ₹%,d.", ddPct, high.longValue()));
            paragraphs.add(String.format("Target allocations reference Config Version %s (effective from %s).", activeVersion.versionId(), activeVersion.effectiveFrom()));
        } else if (!resolution.hasSellSide()) {
            if ("CASH_INFLOW_NEEDED".equals(resolvedType)) {
                headline = "Cash Inflow Needed — Underweight Buckets Detected (0 Sells)";
                paragraphs.add("Underweight bucket(s) detected: " + resolution.reasonLabel());
                paragraphs.add("No assets sold (0 sells). Route fresh bank cash / SIP surplus to close deficits without selling equity or incurring tax drag.");
                if (bucketShortfalls != null && !bucketShortfalls.isEmpty()) {
                    List<String> defNotes = new ArrayList<>();
                    for (Map.Entry<BucketEngine.Bucket, BigDecimal> entry : bucketShortfalls.entrySet()) {
                        if (entry.getValue().compareTo(BigDecimal.ZERO) > 0) {
                            defNotes.add(String.format("%s: ₹%,d", entry.getKey().name(), entry.getValue().longValue()));
                        }
                    }
                    if (!defNotes.isEmpty()) {
                        paragraphs.add("Exact bucket deficit(s) to fund via bank cash: " + String.join(", ", defNotes));
                    }
                }
            } else {
                headline = String.format("No Rebalance Required — %s", resolution.reasonLabel());
                paragraphs.add(String.format("Current portfolio status: %s.", resolution.reasonLabel()));
                paragraphs.add("No asset sales or rebalance capital pooling are required at this time.");
            }
            paragraphs.add(String.format("Target allocations reference Config Version %s (effective from %s).", activeVersion.versionId(), activeVersion.effectiveFrom()));
        } else if ("DRAWDOWN".equalsIgnoreCase(resolvedType)) {
            headline = String.format("Drawdown Deployment Triggered — Deploying %s of Arbitrage Buffer into Equity Core",
                ddPct >= 20.0 ? "100%" : (ddPct >= 15.0 ? "50%" : "25%"));
            paragraphs.add(String.format("Triggered by %s (Nifty 500 drawdown at %.1f%% from 52-week peak).", reasonLabel, ddPct));
            double dynamicLiquidTargetPct = activeTargets.stream()
                .filter(t -> t.bucket() == BucketEngine.Bucket.LIQUID_BUFFER || t.bucket() == BucketEngine.Bucket.LIQUIDITY_ARBITRAGE)
                .findFirst().map(t -> t.targetPct().doubleValue()).orElse(0.0);
            paragraphs.add(String.format("Drawdown Rung active: target for Arbitrage Buffer shifted to %.1f%%, deploying ₹%,d into core equity.",
                dynamicLiquidTargetPct, soldArbitrageAmount.longValue()));
            if (sellSide != null && sellSide.taxSummary() != null) {
                TaxSummaryDto ts = sellSide.taxSummary();
                paragraphs.add(String.format("Redeeming dry powder lots realized ₹%,d total gain (₹%,d LTCG exempt under Sec 112A, ₹%,d STCG taxable).",
                    ts.totalRealizedGain().longValue(), ts.totalLtcgExempt().longValue(), ts.totalStcgTaxable().longValue()));
                paragraphs.add(String.format("Total estimated tax for this deployment: ₹%,d. Remaining FY exemption headroom: ₹%,d.",
                    ts.totalTaxEstimate().longValue(), ts.exemptionHeadroomAfter().longValue()));
            }
            paragraphs.add(String.format("Target allocations reference Config Version %s (effective from %s).", activeVersion.versionId(), activeVersion.effectiveFrom()));
        } else {
            headline = String.format("%s triggered — trimming legacy funds first to preserve tax efficiency", reasonLabel);
            paragraphs.add(String.format("Triggered by %s.", reasonLabel));
            paragraphs.add("Per your rebalance waterfall priority, arbitrage buffer was checked first (currently fully deployed).");
            if (sellSide != null && sellSide.taxSummary() != null) {
                TaxSummaryDto ts = sellSide.taxSummary();
                paragraphs.add(String.format("Trimming open lots realized ₹%,d total gain (₹%,d LTCG exempt under Sec 112A, ₹%,d STCG taxable).",
                    ts.totalRealizedGain().longValue(), ts.totalLtcgExempt().longValue(), ts.totalStcgTaxable().longValue()));
                paragraphs.add(String.format("Total estimated tax for this rebalance: ₹%,d. Remaining FY exemption headroom after trade: ₹%,d.",
                    ts.totalTaxEstimate().longValue(), ts.exemptionHeadroomAfter().longValue()));
            }
            paragraphs.add(String.format("Target allocations reference Config Version %s (effective from %s).", activeVersion.versionId(), activeVersion.effectiveFrom()));
        }

        if (cashOverflow.compareTo(BigDecimal.ZERO) > 0) {
            paragraphs.add(String.format("Cash overflow of ₹%,.2f held in unallocated reserve due to liquid buffer cap or minimum trade thresholds.", cashOverflow));
        }

        ReasoningNarrativeDto narrative = new ReasoningNarrativeDto(
            headline,
            paragraphs,
            "waterfall-v1"
        );

        ManualLumpsumMetaDto lumpsumMeta = isLumpsum ? new ManualLumpsumMetaDto(
            totalPool,
            today.toString(),
            String.format("Portfolio currently %.1f%% below rolling high", ddPct)
        ) : null;

        GoldSilverContextDto goldSilverCtx = null;
        ReconstitutionContextDto reconCtx = null;
        BeerSpreadContextDto beerSpreadCtx = loadMarketIndicators();

        // 6-Invariant Runtime Firewall: Verify invariants before computing digest and releasing plan
        BigDecimal actualSoldAmount = (sellSide != null && sellSide.totalRequired() != null)
            ? sellSide.totalRequired() : BigDecimal.ZERO;
        if (hasWaterfallBuckets && v24Config != null && sellSide != null && buySide != null && (!buyBuckets.isEmpty() || actualSoldAmount.compareTo(BigDecimal.ZERO) > 0)) {
            com.portfolioos.core.valuation.RebalanceInvariantVerifier verifier = new com.portfolioos.core.valuation.RebalanceInvariantVerifier();

            Map<String, String> lotFolioMap = new HashMap<>();
            if (openLots != null) {
                for (Lot ol : openLots) {
                    if (ol.lotId() != null) {
                        lotFolioMap.put(ol.lotId(), ol.folioNo());
                    }
                }
            }

            List<com.portfolioos.core.valuation.RebalanceInvariantVerifier.LotOrder> soldLotOrders = new ArrayList<>();
            if (sellSide.waterfall() != null) {
                for (WaterfallTierDto t : sellSide.waterfall()) {
                    if (t.lots() != null) {
                        for (RebalanceLotImpactDto l : t.lots()) {
                            BigDecimal estTax = (l.taxImpact() != null && l.taxImpact().taxAmount() != null)
                                ? l.taxImpact().taxAmount() : BigDecimal.ZERO;
                            BigDecimal ltcgUsed = (l.taxImpact() != null && l.taxImpact().exemptionApplied() != null)
                                ? l.taxImpact().exemptionApplied() : BigDecimal.ZERO;
                            boolean withinExitLoad = l.holdingDays() < com.portfolioos.core.valuation.ExitLoadCalculator.getRequiredExitLoadDays(l.fundId(), l.fundName());
                            String folio = lotFolioMap.get(l.lotId());
                            boolean isArbitrage = "ARBITRAGE_BUFFER".equals(t.tier()) || (l.fundName() != null && l.fundName().toLowerCase().contains("arbitrage"));
                            boolean isPositiveGainStcg = "SHORT_TERM".equals(l.taxTerm()) && l.realizedGain().compareTo(BigDecimal.ZERO) > 0 && !isArbitrage;
                            soldLotOrders.add(new com.portfolioos.core.valuation.RebalanceInvariantVerifier.LotOrder(
                                l.lotId(),
                                folio,
                                l.fundId(),
                                l.acquisitionDate() != null ? LocalDate.parse(l.acquisitionDate()) : today,
                                l.saleProceeds(),
                                estTax,
                                ltcgUsed,
                                withinExitLoad,
                                isPositiveGainStcg
                            ));
                        }
                    }
                }
            }

            List<com.portfolioos.core.valuation.RebalanceInvariantVerifier.BuyOrder> buyOrders = new ArrayList<>();
            for (RebalanceBucketAllocationDto b : buyBuckets) {
                if (b.amountAllocated() == null || b.amountAllocated().compareTo(BigDecimal.ZERO) <= 0) {
                    continue;
                }
                try {
                    com.portfolioos.core.config.BucketTargetsConfig.BucketType bType =
                        mapToV24BucketType(BucketEngine.Bucket.valueOf(b.bucket()));
                    if (b.fundBreakdown() != null && !b.fundBreakdown().isEmpty()) {
                        for (FundAllocationDto f : b.fundBreakdown()) {
                            if (f.amount() != null && f.amount().compareTo(BigDecimal.ZERO) > 0) {
                                buyOrders.add(new com.portfolioos.core.valuation.RebalanceInvariantVerifier.BuyOrder(
                                    bType,
                                    f.fundId() != null ? f.fundId() : (f.fundName() != null ? f.fundName() : b.bucket()),
                                    f.amount()
                                ));
                            }
                        }
                    } else {
                        buyOrders.add(new com.portfolioos.core.valuation.RebalanceInvariantVerifier.BuyOrder(
                            bType,
                            b.bucket(),
                            b.amountAllocated()
                        ));
                    }
                } catch (Exception e) {
                    // ignore unmapped bucket
                }
            }

            Map<String, List<LocalDate>> remainingUnsoldLotDates = new HashMap<>();
            if (workingLots != null) {
                for (Lot wl : workingLots) {
                    String key = "DEFAULT::" + wl.assetId();
                    remainingUnsoldLotDates.computeIfAbsent(key, k -> new ArrayList<>()).add(wl.acquisitionDate());
                }
            }

            Map<com.portfolioos.core.config.BucketTargetsConfig.BucketType, BigDecimal> postTradeVals = new EnumMap<>(com.portfolioos.core.config.BucketTargetsConfig.BucketType.class);
            for (RebalanceBucketAllocationDto b : buyBuckets) {
                try {
                    com.portfolioos.core.config.BucketTargetsConfig.BucketType bType =
                        mapToV24BucketType(BucketEngine.Bucket.valueOf(b.bucket()));
                    BigDecimal curVal = statusMap.containsKey(BucketEngine.Bucket.valueOf(b.bucket()))
                        ? statusMap.get(BucketEngine.Bucket.valueOf(b.bucket())).currentValue() : BigDecimal.ZERO;
                    BigDecimal soldVal = bucketSoldAmounts.getOrDefault(BucketEngine.Bucket.valueOf(b.bucket()), BigDecimal.ZERO);
                    BigDecimal postVal = curVal.subtract(soldVal).add(b.amountAllocated());
                    postTradeVals.put(bType, postVal);
                } catch (Exception e) {}
            }

            List<com.portfolioos.core.valuation.RebalanceInvariantVerifier.PreTradeLotSnapshot> preTradeSnapshots = new ArrayList<>();
            if (openLots != null) {
                for (Lot ol : openLots) {
                    preTradeSnapshots.add(new com.portfolioos.core.valuation.RebalanceInvariantVerifier.PreTradeLotSnapshot(
                        ol.lotId(), ol.folioNo(), ol.assetId(), ol.acquisitionDate()
                    ));
                }
            }

            BigDecimal summaryTax = (sellSide.taxSummary() != null && sellSide.taxSummary().totalTaxEstimate() != null)
                ? sellSide.taxSummary().totalTaxEstimate() : BigDecimal.ZERO;
            BigDecimal remainingExemption = (sellSide.taxSummary() != null && sellSide.taxSummary().exemptionHeadroomBefore() != null)
                ? sellSide.taxSummary().exemptionHeadroomBefore() : (headroomBefore != null ? headroomBefore : BigDecimal.ZERO);

            boolean coreTrimmed = bucketSoldAmounts.getOrDefault(BucketEngine.Bucket.EQUITY_CORE, BigDecimal.ZERO).compareTo(BigDecimal.ZERO) > 0;
            BigDecimal effectiveCorpus = postActiveCorpus.compareTo(BigDecimal.ZERO) > 0 ? postActiveCorpus : (sellSideActiveCorpus.compareTo(BigDecimal.ZERO) > 0 ? sellSideActiveCorpus : liveCorpus);

            BigDecimal freshCashInflow = isLumpsum && manualLumpsumAmount != null ? manualLumpsumAmount : BigDecimal.ZERO;

            com.portfolioos.core.valuation.RebalanceInvariantVerifier.VerifiablePlan vPlan =
                new com.portfolioos.core.valuation.RebalanceInvariantVerifier.VerifiablePlan(
                    tType,
                    isUrgent,
                    coreTrimmed,
                    effectiveCorpus,
                    soldLotOrders,
                    remainingUnsoldLotDates,
                    buyOrders,
                    postTradeVals,
                    cashOverflow,
                    summaryTax,
                    remainingExemption,
                    freshCashInflow
                );

            // FAIL CLOSED: Invariant violation aborts plan creation
            verifier.assertAllInvariants(vPlan, preTradeSnapshots, v24Config);
        }

        return new RebalancePlanDto(
            planId,
            generatedAt,
            trigger,
            sellSide,
            buySide,
            narrative,
            lumpsumMeta,
            goldSilverCtx,
            reconCtx,
            beerSpreadCtx
        );
    }

    @SuppressWarnings("unchecked")
    public static BeerSpreadContextDto loadMarketIndicators() {
        List<java.io.File> candidates = List.of(
            new java.io.File("data/market_indicators.json"),
            new java.io.File("../data/market_indicators.json"),
            new java.io.File("../../data/market_indicators.json"),
            new java.io.File("/app/data/market_indicators.json")
        );
        for (java.io.File f : candidates) {
            if (f.exists()) {
                try {
                    com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
                    Map<String, Object> map = mapper.readValue(f, Map.class);
                    double gsec = map.get("gsec_10y_yield_pct") != null ? Double.parseDouble(map.get("gsec_10y_yield_pct").toString()) : 7.10;
                    double pe = map.get("nifty50_pe") != null ? Double.parseDouble(map.get("nifty50_pe").toString()) : 22.40;
                    double ey = pe > 0 ? (100.0 / pe) : 0.0;
                    double beer = gsec - ey;
                    String asOf = String.valueOf(map.getOrDefault("as_of_date", LocalDate.now().toString()));
                    boolean isFb = Boolean.parseBoolean(String.valueOf(map.getOrDefault("is_fallback", "true")));
                    String src = String.valueOf(map.getOrDefault("source_status", "FALLBACK_CACHED"));
                    String zone = beer > 2.5 ? "OVERVALUED" : (beer < 1.0 ? "UNDERVALUED" : "FAIR");
                    return new BeerSpreadContextDto(gsec, pe, ey, beer, zone, asOf, isFb, src);
                } catch (Exception e) {
                    // fallback below
                }
            }
        }
        return new BeerSpreadContextDto(7.10, 22.40, 100.0 / 22.40, 7.10 - (100.0 / 22.40), "FAIR", LocalDate.now().toString(), true, "FALLBACK");
    }

    public static List<FundAllocationDto> resolveRealFundBreakdown(
        BucketEngine.Bucket bucket,
        BigDecimal totalAmount,
        BucketConfigLoader.BucketTargetVersion activeVersion,
        List<Lot> openLots,
        Map<String, BigDecimal> navMap,
        BigDecimal preActiveCorpus,
        BigDecimal postActiveCorpus
    ) {
        return resolveRealFundBreakdown(bucket, totalAmount, activeVersion, openLots, navMap, preActiveCorpus, postActiveCorpus, Map.of());
    }

    public static List<FundAllocationDto> resolveRealFundBreakdown(
        BucketEngine.Bucket bucket,
        BigDecimal totalAmount,
        BucketConfigLoader.BucketTargetVersion activeVersion,
        List<Lot> openLots,
        Map<String, BigDecimal> navMap,
        BigDecimal preActiveCorpus,
        BigDecimal postActiveCorpus,
        Map<String, BigDecimal> fundSoldAmounts
    ) {
        if (totalAmount == null || totalAmount.compareTo(BigDecimal.ZERO) <= 0) {
            return List.of();
        }

        List<BucketConfigLoader.PreferredFundConfig> prefFunds = List.of();
        if (activeVersion != null && activeVersion.targets() != null) {
            for (BucketConfigLoader.BucketTargetConfig tc : activeVersion.targets()) {
                String tcB = tc.bucket().toUpperCase();
                if (bucket.name().equals(tcB) ||
                    (bucket == BucketEngine.Bucket.EQUITY_CORE && "CORE".equals(tcB)) ||
                    (bucket == BucketEngine.Bucket.GOLD_SILVER && "HEDGE_COMMODITY".equals(tcB)) ||
                    (bucket == BucketEngine.Bucket.LIQUID_BUFFER && "LIQUIDITY_ARBITRAGE".equals(tcB)) ||
                    (bucket == BucketEngine.Bucket.HEDGE_COMMODITY && "GOLD_SILVER".equals(tcB)) ||
                    (bucket == BucketEngine.Bucket.LIQUIDITY_ARBITRAGE && "LIQUID_BUFFER".equals(tcB))) {
                    prefFunds = tc.preferredFunds();
                    break;
                }
            }
        }

        if (prefFunds == null || prefFunds.isEmpty()) {
            prefFunds = BucketConfigLoader.getDefaultPreferredFundsForBucket(bucket.name());
        }

        if (prefFunds == null || prefFunds.isEmpty()) {
            return List.of();
        }

        // Map existing fund valuations by assetId and assetName
        Map<String, BigDecimal> fundValByAssetId = new HashMap<>();
        Map<String, BigDecimal> fundValByName = new HashMap<>();
        if (openLots != null) {
            for (Lot lot : openLots) {
                BigDecimal nav = com.portfolioos.core.valuation.NavResolver.requireValidNav(navMap, lot, "fundPreVal");
                BigDecimal val = lot.remainingUnits().multiply(nav);
                if (lot.assetId() != null) {
                    String aId = lot.assetId().toLowerCase().trim();
                    fundValByAssetId.put(aId, fundValByAssetId.getOrDefault(aId, BigDecimal.ZERO).add(val));
                }
                if (lot.assetName() != null) {
                    String aName = lot.assetName().toLowerCase().trim();
                    fundValByName.put(aName, fundValByName.getOrDefault(aName, BigDecimal.ZERO).add(val));
                }
            }
        }

        var v24 = BucketConfigLoader.loadV24Config();
        if (v24 == null || v24.globalInvariants() == null || v24.globalInvariants().minTradeAmountInr() == null) {
            throw new IllegalStateException("CRITICAL CONFIGURATION ERROR: minTradeAmountInr missing in globalInvariants!");
        }
        BigDecimal minOrder = v24.globalInvariants().minTradeAmountInr();

        List<BigDecimal> preValList = new ArrayList<>();
        List<BigDecimal> soldValList = new ArrayList<>();
        List<BigDecimal> postSellValList = new ArrayList<>();
        for (BucketConfigLoader.PreferredFundConfig pf : prefFunds) {
            BigDecimal preVal = BigDecimal.ZERO;
            BigDecimal soldVal = BigDecimal.ZERO;
            if (pf.fundId() != null) {
                String fk = pf.fundId().toLowerCase().trim();
                if (fundValByAssetId.containsKey(fk)) {
                    preVal = fundValByAssetId.get(fk);
                }
                if (fundSoldAmounts != null && fundSoldAmounts.containsKey(fk)) {
                    soldVal = fundSoldAmounts.get(fk);
                }
            }
            if (preVal.compareTo(BigDecimal.ZERO) == 0 && pf.fundName() != null && fundValByName.containsKey(pf.fundName().toLowerCase().trim())) {
                preVal = fundValByName.get(pf.fundName().toLowerCase().trim());
            }
            preValList.add(preVal);
            soldValList.add(soldVal);
            postSellValList.add(preVal.subtract(soldVal).max(BigDecimal.ZERO));
        }

        List<BigDecimal> allocations = new ArrayList<>();
        for (int i = 0; i < prefFunds.size(); i++) {
            allocations.add(BigDecimal.ZERO);
        }

        // Check intra-bucket 60/40 skewing rule (bucket_targets.yaml:46-51)
        com.portfolioos.core.config.BucketTargetsConfig.IntraBucketRoutingSpec intraSpec = null;
        if (v24.buckets() != null) {
            var bSpec = v24.buckets().get(mapToV24BucketType(bucket));
            if (bSpec != null) {
                intraSpec = bSpec.intraBucketRouting();
            }
        }
        boolean applyIntraSkew = false;
        if (intraSpec != null && prefFunds.size() >= 2 && intraSpec.primaryTargetRatio() != null && intraSpec.ratioBand() != null) {
            int primaryIdx = 0;
            if (intraSpec.primaryIsin() != null) {
                for (int i = 0; i < prefFunds.size(); i++) {
                    if (intraSpec.primaryIsin().equalsIgnoreCase(prefFunds.get(i).fundId())) {
                        primaryIdx = i;
                        break;
                    }
                }
            }
            BigDecimal bucketPostSellTotal = postSellValList.stream().reduce(BigDecimal.ZERO, BigDecimal::add);
            if (bucketPostSellTotal.compareTo(BigDecimal.ZERO) > 0) {
                BigDecimal currentPrimaryRatio = postSellValList.get(primaryIdx)
                    .divide(bucketPostSellTotal, 4, RoundingMode.HALF_UP);
                BigDecimal lowerBound = intraSpec.primaryTargetRatio().subtract(intraSpec.ratioBand());
                BigDecimal upperBound = intraSpec.primaryTargetRatio().add(intraSpec.ratioBand());
                if (currentPrimaryRatio.compareTo(lowerBound) < 0 || currentPrimaryRatio.compareTo(upperBound) > 0) {
                    applyIntraSkew = true;
                }
            }
        }

        BigDecimal thresholdAllFunds = minOrder.multiply(BigDecimal.valueOf(prefFunds.size()));
        if (totalAmount.compareTo(thresholdAllFunds) < 0) {
            // Bug C: If totalAmount < prefFunds.size() * minOrder, allocate totalAmount
            // entirely to the most underweight scheme (lowest postSellVal).
            int lowestIdx = 0;
            BigDecimal minPostSell = postSellValList.get(0);
            for (int i = 1; i < prefFunds.size(); i++) {
                if (postSellValList.get(i).compareTo(minPostSell) < 0) {
                    minPostSell = postSellValList.get(i);
                    lowestIdx = i;
                }
            }
            allocations.set(lowestIdx, totalAmount);
        } else if (applyIntraSkew) {
            // Piggyback-only intra-bucket skewing: allocate incoming cash toward underweight funds
            // to restore target intra-bucket weights (e.g. 60/40)
            BigDecimal bucketPostBuyTotal = postSellValList.stream().reduce(BigDecimal.ZERO, BigDecimal::add).add(totalAmount);
            List<BigDecimal> deficits = new ArrayList<>();
            BigDecimal totalDeficit = BigDecimal.ZERO;
            for (int i = 0; i < prefFunds.size(); i++) {
                BigDecimal targetFundVal = bucketPostBuyTotal.multiply(BigDecimal.valueOf(prefFunds.get(i).allocationWeight()));
                BigDecimal def = targetFundVal.subtract(postSellValList.get(i)).max(BigDecimal.ZERO);
                deficits.add(def);
                totalDeficit = totalDeficit.add(def);
            }
            if (totalDeficit.compareTo(BigDecimal.ZERO) > 0) {
                BigDecimal remaining = totalAmount;
                int lastNonZeroIdx = -1;
                for (int i = 0; i < prefFunds.size(); i++) {
                    if (deficits.get(i).compareTo(BigDecimal.ZERO) > 0) {
                        lastNonZeroIdx = i;
                    }
                }
                for (int i = 0; i < prefFunds.size(); i++) {
                    BigDecimal alloc;
                    if (i == lastNonZeroIdx) {
                        alloc = remaining;
                    } else if (deficits.get(i).compareTo(BigDecimal.ZERO) > 0) {
                        alloc = totalAmount.multiply(deficits.get(i)).divide(totalDeficit, 2, RoundingMode.HALF_UP);
                        remaining = remaining.subtract(alloc);
                    } else {
                        alloc = BigDecimal.ZERO;
                    }
                    allocations.set(i, alloc);
                }
            } else {
                allocations.set(0, totalAmount);
            }

            // Roll any < minOrder fractional allocations into the largest-allocation scheme
            int primaryDestIdx = 0;
            for (int i = 1; i < allocations.size(); i++) {
                if (allocations.get(i).compareTo(allocations.get(primaryDestIdx)) > 0) {
                    primaryDestIdx = i;
                }
            }
            BigDecimal rolled = BigDecimal.ZERO;
            for (int i = 0; i < allocations.size(); i++) {
                if (i == primaryDestIdx) continue;
                BigDecimal a = allocations.get(i);
                if (a.compareTo(BigDecimal.ZERO) > 0 && a.compareTo(minOrder) < 0) {
                    rolled = rolled.add(a);
                    allocations.set(i, BigDecimal.ZERO);
                }
            }
            if (rolled.compareTo(BigDecimal.ZERO) > 0) {
                allocations.set(primaryDestIdx, allocations.get(primaryDestIdx).add(rolled));
            }
        } else {
            // If totalAmount >= prefFunds.size() * minOrder, do weighted allocation
            BigDecimal remaining = totalAmount;
            for (int i = 0; i < prefFunds.size(); i++) {
                BucketConfigLoader.PreferredFundConfig pf = prefFunds.get(i);
                BigDecimal alloc;
                if (i == prefFunds.size() - 1) {
                    alloc = remaining;
                } else {
                    alloc = totalAmount.multiply(BigDecimal.valueOf(pf.allocationWeight())).setScale(2, RoundingMode.HALF_UP);
                    remaining = remaining.subtract(alloc);
                }
                allocations.set(i, alloc);
            }

            // Roll any < minOrder fractional allocations into primary scheme (index 0)
            BigDecimal rolledToPrimary = BigDecimal.ZERO;
            for (int i = 1; i < allocations.size(); i++) {
                BigDecimal a = allocations.get(i);
                if (a.compareTo(BigDecimal.ZERO) > 0 && a.compareTo(minOrder) < 0) {
                    rolledToPrimary = rolledToPrimary.add(a);
                    allocations.set(i, BigDecimal.ZERO);
                }
            }
            if (rolledToPrimary.compareTo(BigDecimal.ZERO) > 0) {
                allocations.set(0, allocations.get(0).add(rolledToPrimary));
            }
        }

        List<FundAllocationDto> funds = new ArrayList<>();
        for (int i = 0; i < prefFunds.size(); i++) {
            BucketConfigLoader.PreferredFundConfig pf = prefFunds.get(i);
            BigDecimal alloc = allocations.get(i);
            BigDecimal preVal = preValList.get(i);
            BigDecimal postVal = postSellValList.get(i).add(alloc);
            double currentPct = (preActiveCorpus != null && preActiveCorpus.compareTo(BigDecimal.ZERO) > 0)
                ? Math.round((preVal.doubleValue() / preActiveCorpus.doubleValue()) * 1000.0) / 10.0
                : 0.0;
            double postPct = (postActiveCorpus != null && postActiveCorpus.compareTo(BigDecimal.ZERO) > 0)
                ? Math.round((postVal.doubleValue() / postActiveCorpus.doubleValue()) * 1000.0) / 10.0
                : currentPct;

            funds.add(new FundAllocationDto(pf.fundId(), pf.fundName(), alloc, currentPct, postPct, preVal, postVal));
        }

        return funds;
    }

    static BucketEngine.Bucket resolveTargetBucket(BucketEngine.Bucket rawBucket, List<BucketEngine.BucketTarget> targets) {
        if (rawBucket == null || targets == null) return rawBucket;
        for (BucketEngine.BucketTarget t : targets) {
            if (t.bucket() == rawBucket) return rawBucket;
        }
        if (rawBucket == BucketEngine.Bucket.SATELLITE_VALUE ||
            rawBucket == BucketEngine.Bucket.SATELLITE_MOMENTUM ||
            rawBucket == BucketEngine.Bucket.SATELLITE_SMALLCAP) {
            for (BucketEngine.BucketTarget t : targets) {
                if (t.bucket() == BucketEngine.Bucket.EQUITY_SATELLITE) return BucketEngine.Bucket.EQUITY_SATELLITE;
            }
        }
        if (rawBucket == BucketEngine.Bucket.HEDGE_COMMODITY) {
            for (BucketEngine.BucketTarget t : targets) {
                if (t.bucket() == BucketEngine.Bucket.GOLD_SILVER) return BucketEngine.Bucket.GOLD_SILVER;
            }
        }
        if (rawBucket == BucketEngine.Bucket.LIQUIDITY_ARBITRAGE) {
            for (BucketEngine.BucketTarget t : targets) {
                if (t.bucket() == BucketEngine.Bucket.LIQUID_BUFFER) return BucketEngine.Bucket.LIQUID_BUFFER;
            }
        }
        return rawBucket;
    }

    private static com.portfolioos.core.config.BucketTargetsConfig.BucketType mapToV24BucketType(BucketEngine.Bucket b) {
        if (b == null) return com.portfolioos.core.config.BucketTargetsConfig.BucketType.LIQUID_BUFFER;
        return switch (b) {
            case EQUITY_CORE -> com.portfolioos.core.config.BucketTargetsConfig.BucketType.EQUITY_CORE;
            case EQUITY_SATELLITE, SATELLITE_VALUE, SATELLITE_MOMENTUM, SATELLITE_SMALLCAP -> com.portfolioos.core.config.BucketTargetsConfig.BucketType.EQUITY_SATELLITE;
            case GOLD_SILVER, HEDGE_COMMODITY -> com.portfolioos.core.config.BucketTargetsConfig.BucketType.GOLD_SILVER;
            case LIQUID_BUFFER, LIQUIDITY_ARBITRAGE -> com.portfolioos.core.config.BucketTargetsConfig.BucketType.LIQUID_BUFFER;
            case LEGACY_HOLDINGS -> com.portfolioos.core.config.BucketTargetsConfig.BucketType.LEGACY_HOLDINGS;
        };
    }

    private static void updateWorkingLots(List<Lot> workingLots, List<com.portfolioos.core.valuation.RebalanceWaterfallEngine.WaterfallStep> steps) {
        if (steps == null || workingLots == null) return;
        for (com.portfolioos.core.valuation.RebalanceWaterfallEngine.WaterfallStep s : steps) {
            for (int i = 0; i < workingLots.size(); i++) {
                Lot l = workingLots.get(i);
                if (l.lotId().equals(s.lotId())) {
                    BigDecimal newUnits = l.remainingUnits().subtract(s.unitsSold());
                    if (newUnits.compareTo(BigDecimal.ZERO) <= 0) {
                        workingLots.remove(i);
                    } else {
                        workingLots.set(i, l.withRemainingUnitsAndCost(
                            newUnits, l.costPerUnit(),
                            l.costPerUnit().multiply(newUnits).setScale(2, RoundingMode.HALF_UP)
                        ));
                    }
                    break;
                }
            }
        }
    }

    /**
     * Core Lumpsum Allocation Parity Helper.
     * Computes lump-sum deployment amounts across portfolio buckets given an available cash corpus
     * and an existing RebalancePlanDto:
     * - Normal regime (ddPct < 10.0): distribute proportionally to underweight deficits across all 4 buckets
     *   (or target weights if none are underweight). Refills Gold and Arbitrage alongside equity.
     * - Drawdown regime (ddPct >= 10.0): exclude both LIQUID_BUFFER and GOLD_SILVER; route 100% into
     *   underweight EQUITY_CORE / EQUITY_SATELLITE.
     *
     * @param availableCash Cash amount available for lump-sum deployment
     * @param rebalancePlan Existing rebalance plan containing target buckets and trigger/drawdown context
     * @return Map of bucket name to allocated lump-sum deployment amount
     */
    public static Map<String, BigDecimal> allocateLumpsum(BigDecimal availableCash, RebalancePlanDto rebalancePlan) {
        if (availableCash == null || availableCash.compareTo(BigDecimal.ZERO) <= 0 || rebalancePlan == null) {
            return Map.of();
        }
        BuySidePlanDto buySide = rebalancePlan.buySide();
        List<RebalanceBucketAllocationDto> buckets = buySide != null ? buySide.buckets() : null;
        if (buckets == null || buckets.isEmpty()) {
            return Map.of();
        }

        BigDecimal remainingCash = availableCash;
        Map<String, BigDecimal> allocations = new LinkedHashMap<>();

        double drawdownPct = 0.0;
        if (rebalancePlan.trigger() != null && rebalancePlan.trigger().drawdownContext() != null) {
            drawdownPct = rebalancePlan.trigger().drawdownContext().currentDrawdownPct();
        }

        // Drawdown Regime Exclusion:
        // During market crash (drawdown >= 10%), exclude BOTH LIQUID_BUFFER and GOLD_SILVER (100% into Core / Satellite)
        List<RebalanceBucketAllocationDto> effectiveBuckets = new ArrayList<>();
        for (RebalanceBucketAllocationDto b : buckets) {
            if (drawdownPct >= 10.0) {
                String nameUpper = b.bucket().toUpperCase();
                if (nameUpper.contains("LIQUID") || nameUpper.contains("ARBITRAGE")
                    || nameUpper.contains("GOLD") || nameUpper.contains("COMMODITY") || nameUpper.contains("HEDGE")) {
                    continue;
                }
            }
            effectiveBuckets.add(b);
        }

        Map<String, Double> underweights = new LinkedHashMap<>();
        for (RebalanceBucketAllocationDto b : effectiveBuckets) {
            double deficit = b.targetPct() - b.currentPct();
            if (deficit > 0.0) {
                underweights.put(b.bucket(), deficit);
            }
        }

        if (underweights.isEmpty()) {
            double totalTarget = 0.0;
            for (RebalanceBucketAllocationDto b : effectiveBuckets) {
                totalTarget += b.targetPct();
            }
            if (totalTarget > 0.0) {
                for (RebalanceBucketAllocationDto b : effectiveBuckets) {
                    BigDecimal share = remainingCash.multiply(BigDecimal.valueOf(b.targetPct() / totalTarget));
                    BigDecimal prev = allocations.getOrDefault(b.bucket(), BigDecimal.ZERO);
                    allocations.put(b.bucket(), prev.add(share).setScale(2, RoundingMode.HALF_UP));
                }
            }
            return allocations;
        }

        double totalDeficit = 0.0;
        for (double deficit : underweights.values()) {
            totalDeficit += deficit;
        }

        for (Map.Entry<String, Double> entry : underweights.entrySet()) {
            String bucket = entry.getKey();
            double deficit = entry.getValue();
            BigDecimal share = remainingCash.multiply(BigDecimal.valueOf(deficit / totalDeficit));
            BigDecimal prev = allocations.getOrDefault(bucket, BigDecimal.ZERO);
            allocations.put(bucket, prev.add(share).setScale(2, RoundingMode.HALF_UP));
        }

        return allocations;
    }
}
