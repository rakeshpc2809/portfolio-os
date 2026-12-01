package com.portfolioos.core.controllers;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.portfolioos.core.dtos.ReportDtos.*;
import com.portfolioos.core.reporting.ExemptionTracker;
import com.portfolioos.core.reporting.TaxReportExporter;
import com.portfolioos.core.service.PortfolioValuationService;
import com.portfolioos.core.service.TaxOptimizationService;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

@RestController
@RequestMapping("/api/v1")
public class ReportController {

    private final PortfolioValuationService valuationService;
    private final TaxOptimizationService taxService;
    private final com.portfolioos.core.service.LedgerCacheService cacheService;
    private final com.portfolioos.core.persistence.TriggerHistoryRepository triggerHistoryRepository;

    public ReportController(PortfolioValuationService valuationService, TaxOptimizationService taxService, com.portfolioos.core.service.LedgerCacheService cacheService) {
        this(valuationService, taxService, cacheService, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public ReportController(
        PortfolioValuationService valuationService,
        TaxOptimizationService taxService,
        com.portfolioos.core.service.LedgerCacheService cacheService,
        @org.springframework.beans.factory.annotation.Autowired(required = false) com.portfolioos.core.persistence.TriggerHistoryRepository triggerHistoryRepository
    ) {
        this.valuationService = valuationService;
        this.taxService = taxService;
        this.cacheService = cacheService;
        this.triggerHistoryRepository = triggerHistoryRepository;
    }

    private String resolveFy(String fy) {
        return (fy != null && !fy.isBlank()) ? fy : com.portfolioos.core.rules.TaxRulesLoader.detectFiscalYear(LocalDate.now());
    }

    @GetMapping("/reports/summary")
    public ResponseEntity<PortfolioSummaryResponse> getSummary(
        @RequestParam(value = "fy", required = false) String fy
    ) {
        return ResponseEntity.ok(valuationService.getPortfolioSummary(resolveFy(fy)));
    }

    @GetMapping("/reports/trend")
    public ResponseEntity<NetWorthTrendResponse> getNetWorthTrend() {
        return ResponseEntity.ok(valuationService.getNetWorthTrend());
    }

    @GetMapping("/reports/holdings")
    public ResponseEntity<List<HoldingDetailDto>> getHoldings() {
        return ResponseEntity.ok(valuationService.getHoldings());
    }

    @GetMapping("/reports/allocations/asset")
    public ResponseEntity<List<AssetAllocationEntry>> getAssetAllocation() {
        return ResponseEntity.ok(valuationService.getAssetAllocation());
    }

    @GetMapping("/reports/allocations/category")
    public ResponseEntity<List<CategoryAllocationEntry>> getCategoryAllocation() {
        return ResponseEntity.ok(valuationService.getCategoryAllocation());
    }

    @GetMapping("/reports/allocations/bucket")
    public ResponseEntity<List<com.portfolioos.core.dtos.ReportDtos.BucketStatusDto>> getBucketAllocation() {
        return ResponseEntity.ok(valuationService.getBucketAllocationStatuses());
    }

    @GetMapping("/reports/tax/exemption")
    public ResponseEntity<ExemptionTracker.ExemptionStatus> getExemptionStatus(
        @RequestParam(value = "fy", required = false) String fy
    ) {
        return ResponseEntity.ok(taxService.getExemptionStatus(resolveFy(fy)));
    }

    @GetMapping("/reports/tax/itr2")
    public ResponseEntity<TaxReportExporter.Itr2ScheduleCgReport> getItr2Report(
        @RequestParam(value = "fy", required = false) String fy
    ) {
        return ResponseEntity.ok(taxService.generateItr2Report(resolveFy(fy)));
    }

    @GetMapping("/reports/tax/itr2/details")
    public ResponseEntity<TaxReportExporter.Itr2DetailsDto> getItr2Details(
        @RequestParam(value = "fy", required = false) String fy
    ) {
        return ResponseEntity.ok(taxService.getItr2Details(resolveFy(fy)));
    }

    @GetMapping("/reports/tax/harvest")
    public ResponseEntity<List<HarvestOpportunityDto>> getHarvestOpportunities() {
        return ResponseEntity.ok(taxService.getHarvestOpportunities());
    }

    @GetMapping("/reports/tax/maturation")
    public ResponseEntity<List<MaturationLadderDto>> getMaturationLadder() {
        return ResponseEntity.ok(taxService.getMaturationLadder());
    }

    @GetMapping("/reports/tax/realized")
    public ResponseEntity<List<RealizedLogDto>> getRealizedLog(
        @RequestParam(value = "fy", required = false) String fy
    ) {
        return ResponseEntity.ok(taxService.getRealizedLog(resolveFy(fy)));
    }

    @GetMapping("/reports/tax/liquidation-plan")
    public ResponseEntity<RebalancePreviewDto> getTaxOptimalLiquidationPlan(
        @RequestParam(value = "amount", defaultValue = "100000") BigDecimal amount,
        @RequestParam(value = "fy", required = false) String fy
    ) {
        return ResponseEntity.ok(taxService.getTaxOptimalLiquidationPlan(amount, resolveFy(fy)));
    }

    @GetMapping("/reports/tax/combined-plan")
    public ResponseEntity<TaxOptimizationService.CombinedHarvestAndLiquidationPlanDto> getCombinedHarvestAndLiquidationPlan(
        @RequestParam(value = "amount", defaultValue = "100000") BigDecimal amount,
        @RequestParam(value = "fy", required = false) String fy
    ) {
        return ResponseEntity.ok(taxService.getCombinedHarvestAndLiquidationPlan(amount, resolveFy(fy)));
    }

    @GetMapping("/tax/export/itr2/zip")
    public ResponseEntity<byte[]> downloadItr2Csv(
        @RequestParam(value = "fy", required = false) String fy
    ) throws IOException {
        String resolvedFy = resolveFy(fy);
        Map<String, String> files = taxService.downloadItr2Files(resolvedFy);

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            for (Map.Entry<String, String> file : files.entrySet()) {
                ZipEntry entry = new ZipEntry(file.getKey());
                zos.putNextEntry(entry);
                zos.write(file.getValue().getBytes("UTF-8"));
                zos.closeEntry();
            }
        }

        byte[] zipBytes = baos.toByteArray();

        return ResponseEntity.ok()
            .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"itr2_schedule_cg_" + resolvedFy + ".zip\"")
            .contentType(MediaType.parseMediaType("application/zip"))
            .contentLength(zipBytes.length)
            .body(zipBytes);
    }

    @GetMapping("/tax/schedule-cg/export")
    public ResponseEntity<String> downloadScheduleCgCsv(
        @RequestParam(value = "fy", required = false) String fy
    ) {
        String resolvedFy = resolveFy(fy);
        Map<String, String> files = taxService.downloadItr2Files(resolvedFy);
        String csv = files.getOrDefault("Schedule_112A.csv", "");

        return ResponseEntity.ok()
            .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"Schedule-CG-FY" + resolvedFy + ".csv\"")
            .contentType(MediaType.parseMediaType("text/csv"))
            .body(csv);
    }

    @GetMapping(value = "/tax/harvest-calendar.ics", produces = "text/calendar")
    public ResponseEntity<String> downloadHarvestCalendarIcs() {
        String ics = taxService.generateHarvestCalendarIcs();
        return ResponseEntity.ok()
            .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"portfolio_harvest_calendar.ics\"")
            .header(HttpHeaders.CONTENT_TYPE, "text/calendar; charset=UTF-8")
            .body(ics);
    }

    @GetMapping("/funds/registry")
    public ResponseEntity<Map<String, Object>> getFundRegistry() {
        return ResponseEntity.ok(valuationService.getFundRegistry());
    }

    @GetMapping("/reports/fire")
    public ResponseEntity<FireSummaryResponse> getFireSummary() {
        return ResponseEntity.ok(valuationService.getFireSummary());
    }

    @GetMapping("/rebalance/bucket")
    public ResponseEntity<BucketRebalanceResponse> getBucketRebalance(
        @RequestParam(value = "benchmarkCurrent", required = false) BigDecimal benchmarkCurrent,
        @RequestParam(value = "benchmarkRollingHigh", required = false) BigDecimal benchmarkRollingHigh,
        @RequestParam(value = "fy", required = false) String fy
    ) {
        return ResponseEntity.ok(valuationService.getBucketRebalance(benchmarkCurrent, benchmarkRollingHigh, resolveFy(fy)));
    }

    @GetMapping("/rebalance/preview")
    public ResponseEntity<RebalancePreviewDto> getRebalancePreview(
        @RequestParam(value = "amount", defaultValue = "100000") BigDecimal amount,
        @RequestParam(value = "fy", required = false) String fy
    ) {
        return ResponseEntity.ok(valuationService.getRebalancePreview(amount, resolveFy(fy)));
    }

    @GetMapping("/rebalance/waterfall")
    public ResponseEntity<WaterfallResponse> getRebalanceWaterfall(
        @RequestParam(value = "bucket", defaultValue = "EQUITY_CORE") com.portfolioos.core.valuation.BucketEngine.Bucket bucket,
        @RequestParam(value = "amount", defaultValue = "40000") BigDecimal amount,
        @RequestParam(value = "fy", required = false) String fy
    ) {
        return ResponseEntity.ok(valuationService.getRebalanceWaterfall(bucket, amount, resolveFy(fy)));
    }

    public record BackupStatusResponse(
        String status,
        String lastBackupAt,
        String latestFile,
        int backupCount,
        boolean encrypted
    ) {}

    @GetMapping("/backup/status")
    public ResponseEntity<BackupStatusResponse> getBackupStatus() {
        java.nio.file.Path backupDir = java.nio.file.Path.of("data/backups");
        if (!java.nio.file.Files.isDirectory(backupDir)) {
            java.nio.file.Path parentDir = java.nio.file.Path.of("../data/backups");
            if (java.nio.file.Files.isDirectory(parentDir)) {
                backupDir = parentDir;
            }
        }
        if (!java.nio.file.Files.isDirectory(backupDir)) {
            return ResponseEntity.ok(new BackupStatusResponse("NO_BACKUPS", null, null, 0, false));
        }
        try (var stream = java.nio.file.Files.list(backupDir)) {
            List<java.nio.file.Path> files = stream
                .filter(java.nio.file.Files::isRegularFile)
                .filter(p -> {
                    String name = p.getFileName().toString();
                    return name.startsWith("tax_ledger_") && (name.endsWith(".gz") || name.endsWith(".db") || name.endsWith(".enc"));
                })
                .sorted((a, b) -> {
                    try {
                        return java.nio.file.Files.getLastModifiedTime(b).compareTo(java.nio.file.Files.getLastModifiedTime(a));
                    } catch (IOException e) {
                        return 0;
                    }
                })
                .toList();
            if (files.isEmpty()) {
                return ResponseEntity.ok(new BackupStatusResponse("NO_BACKUPS", null, null, 0, false));
            }
            java.nio.file.Path latest = files.get(0);
            String latestName = latest.getFileName().toString();
            String lastAt = java.nio.file.Files.getLastModifiedTime(latest).toInstant().toString();
            boolean encrypted = latestName.contains(".enc");
            return ResponseEntity.ok(new BackupStatusResponse("OK", lastAt, latestName, files.size(), encrypted));
        } catch (IOException e) {
            return ResponseEntity.ok(new BackupStatusResponse("ERROR", null, null, 0, false));
        }
    }

    public record LossCarryForwardRequest(
        String fy,
        BigDecimal stclBroughtForward,
        BigDecimal ltclBroughtForward
    ) {}

    @GetMapping("/tax/loss-carry-forward")
    public ResponseEntity<List<com.portfolioos.core.persistence.TriggerHistoryRepository.LossCarryForwardEntry>> getLossCarryForwards() {
        if (triggerHistoryRepository == null) {
            return ResponseEntity.ok(List.of());
        }
        return ResponseEntity.ok(triggerHistoryRepository.getAllLossCarryForwards());
    }

    @PostMapping("/tax/loss-carry-forward")
    public ResponseEntity<?> saveLossCarryForward(@RequestBody LossCarryForwardRequest req) {
        if (triggerHistoryRepository == null) {
            return ResponseEntity.status(503).body(Map.of("error", "TriggerHistoryRepository not configured"));
        }
        String fy = resolveFy(req != null ? req.fy() : null);
        BigDecimal stcl = req != null && req.stclBroughtForward() != null ? req.stclBroughtForward() : BigDecimal.ZERO;
        BigDecimal ltcl = req != null && req.ltclBroughtForward() != null ? req.ltclBroughtForward() : BigDecimal.ZERO;
        triggerHistoryRepository.saveLossCarryForward(fy, stcl, ltcl);
        return ResponseEntity.ok(triggerHistoryRepository.getLossCarryForward(fy).orElse(null));
    }

    public record FireProfileUpdateRequest(
        String activeScenarioId,
        BigDecimal swrPercent,
        BigDecimal monthlyContribution,
        BigDecimal realReturnRatePct
    ) {}

    @GetMapping("/fire/profile")
    public ResponseEntity<Map<String, Object>> getFireProfile() {
        var profile = new com.portfolioos.core.fire.FireTracker.FireProfile();
        Map<String, Object> resp = new java.util.LinkedHashMap<>();
        resp.put("swr_percent", profile.swrPercent());
        resp.put("monthly_contribution", profile.monthlyContribution());
        resp.put("real_return_rate_pct", profile.realReturnRatePct());
        resp.put("target_retirement_age", profile.targetRetirementAge());
        resp.put("scenarios", profile.scenarios().stream().map(s -> Map.of(
            "id", s.id(),
            "label", s.label(),
            "monthly_expense_today", s.monthlyExpenseToday(),
            "active", s.active()
        )).toList());
        return ResponseEntity.ok(resp);
    }

    @PostMapping("/fire/profile")
    public ResponseEntity<FireSummaryResponse> updateFireProfile(@RequestBody FireProfileUpdateRequest req) {
        if (req != null) {
            com.portfolioos.core.fire.FireTracker.FireProfile.updateProfile(
                req.activeScenarioId(),
                req.swrPercent(),
                req.monthlyContribution(),
                req.realReturnRatePct()
            );
        }
        return ResponseEntity.ok(valuationService.getFireSummary());
    }
}
