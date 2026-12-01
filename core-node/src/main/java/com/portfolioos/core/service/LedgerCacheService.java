package com.portfolioos.core.service;

import com.portfolioos.core.matcher.FifoMatcher;
import com.portfolioos.core.model.TaxEvent;
import com.portfolioos.core.nav.AmfiNavSync;
import com.portfolioos.core.ports.EventStorePort;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

@Service
public class LedgerCacheService {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(LedgerCacheService.class);

    private final EventStorePort eventStore;
    private final AmfiNavSync amfiSync;
    private final FifoMatcher fifoMatcher;
    private final com.portfolioos.core.persistence.MarketDataRepository marketDataRepository;

    private final AtomicReference<CachedLedgerState> stateHolder = new AtomicReference<>(null);
    private volatile long lastNavSyncTime = 0L;
    private final Object updateLock = new Object();

    @org.springframework.beans.factory.annotation.Autowired
    public LedgerCacheService(
        EventStorePort eventStore,
        @org.springframework.beans.factory.annotation.Autowired(required = false) com.portfolioos.core.persistence.MarketDataRepository marketDataRepository
    ) {
        this(eventStore, new AmfiNavSync(marketDataRepository), new FifoMatcher(), marketDataRepository);
    }

    public LedgerCacheService(EventStorePort eventStore) {
        this(eventStore, new AmfiNavSync(), new FifoMatcher(), null);
    }

    public LedgerCacheService(
        EventStorePort eventStore,
        AmfiNavSync amfiSync,
        FifoMatcher fifoMatcher
    ) {
        this(eventStore, amfiSync, fifoMatcher, null);
    }

    public LedgerCacheService(
        EventStorePort eventStore,
        AmfiNavSync amfiSync,
        FifoMatcher fifoMatcher,
        com.portfolioos.core.persistence.MarketDataRepository marketDataRepository
    ) {
        this.eventStore = eventStore;
        this.amfiSync = amfiSync;
        this.fifoMatcher = fifoMatcher;
        this.marketDataRepository = marketDataRepository;
    }

    public static record CachedLedgerState(
        List<TaxEvent> events,
        FifoMatcher.FifoResult fifoResult,
        Map<String, BigDecimal> navMap,
        String ledgerHash,
        long lastNavFreshnessTimestamp,
        String healthStatus, // HEALTHY, DEGRADED_AMFI_TIMEOUT
        Map<String, java.time.LocalDate> navDateMap,
        boolean ledgerHmacVerified
    ) {
        public CachedLedgerState(
            List<TaxEvent> events,
            FifoMatcher.FifoResult fifoResult,
            Map<String, BigDecimal> navMap,
            String ledgerHash,
            long lastNavFreshnessTimestamp,
            String healthStatus
        ) {
            this(events, fifoResult, navMap, ledgerHash, lastNavFreshnessTimestamp, healthStatus, Collections.emptyMap(), true);
        }

        public CachedLedgerState(
            List<TaxEvent> events,
            FifoMatcher.FifoResult fifoResult,
            Map<String, BigDecimal> navMap,
            String ledgerHash,
            long lastNavFreshnessTimestamp,
            String healthStatus,
            Map<String, java.time.LocalDate> navDateMap
        ) {
            this(events, fifoResult, navMap, ledgerHash, lastNavFreshnessTimestamp, healthStatus, navDateMap, true);
        }
    }

    @EventListener(ApplicationReadyEvent.class)
    @Scheduled(fixedRate = 30000)
    public void refreshCacheInBackground() {
        synchronized (updateLock) {
            String health = "HEALTHY";
            try {
                String currentHash = eventStore.getLatestEventHash();
                long now = System.currentTimeMillis();

                CachedLedgerState current = stateHolder.get();
                boolean hashChanged = current == null || current.ledgerHash() == null || !currentHash.equals(current.ledgerHash());
                boolean amfiTtlExpired = (now - lastNavSyncTime) >= (6 * 3600_000L);
                if (hashChanged || amfiTtlExpired) {
                    List<TaxEvent> events = eventStore.getAllEvents();
                    Map<String, BigDecimal> fmv2018Map = marketDataRepository != null
                        ? marketDataRepository.getJan2018FmvMap()
                        : Collections.emptyMap();
                    FifoMatcher.FifoResult fifoResult = fifoMatcher.processEvents(events, fmv2018Map);
                    Map<String, BigDecimal> navMap = null;
                    Map<String, java.time.LocalDate> navDateMap = Collections.emptyMap();
                    try {
                        navMap = amfiSync.getNavMap();
                        navDateMap = amfiSync.getNavDateMap();
                        if (navMap == null || navMap.isEmpty()) {
                            log.warn("AMFI_NAV_SYNC_ALERT: navMap returned empty or null after AMFI sync attempt!");
                            health = "DEGRADED_AMFI_EMPTY";
                        }
                    } catch (Exception amfiEx) {
                        log.warn("AMFI_NAV_SYNC_ALERT: Exception during AMFI NAV sync: {}", amfiEx.getMessage());
                        health = "DEGRADED_AMFI_TIMEOUT";
                        navMap = current != null ? current.navMap() : java.util.Collections.emptyMap();
                        navDateMap = current != null && current.navDateMap() != null ? current.navDateMap() : Collections.emptyMap();
                    }
                    
                    boolean hmacVerified = (current != null) ? current.ledgerHmacVerified() : false;
                    if (hashChanged) {
                        try {
                            hmacVerified = eventStore.verifyLedgerIntegrity();
                        } catch (Exception hmacEx) {
                            log.warn("HMAC verification check failed: {}", hmacEx.getMessage());
                            hmacVerified = false;
                        }
                    }
                    long navFreshness = "HEALTHY".equals(health)
                        ? now
                        : (current != null ? current.lastNavFreshnessTimestamp() : 0L);
                    stateHolder.set(new CachedLedgerState(events, fifoResult, navMap, currentHash, navFreshness, health, navDateMap, hmacVerified));
                    if ("HEALTHY".equals(health)) {
                        lastNavSyncTime = now;
                    }
                }
            } catch (Exception e) {
                log.error("Background cache refresh failed: {}", e.getMessage(), e);
                CachedLedgerState current = stateHolder.get();
                stateHolder.set(new CachedLedgerState(
                    current != null ? current.events() : Collections.emptyList(),
                    current != null ? current.fifoResult() : new FifoMatcher.FifoResult(Collections.emptyList(), Collections.emptyList()),
                    current != null ? current.navMap() : Collections.emptyMap(),
                    current != null ? current.ledgerHash() : "",
                    current != null ? current.lastNavFreshnessTimestamp() : 0L,
                    "ERROR",
                    current != null && current.navDateMap() != null ? current.navDateMap() : Collections.emptyMap(),
                    false
                ));
            }
        }
    }

    public CachedLedgerState getCachedState() {
        CachedLedgerState current = stateHolder.get();
        if (current == null) {
            refreshCacheInBackground();
            current = stateHolder.get();
        }
        if (current == null) {
            current = new CachedLedgerState(
                Collections.emptyList(),
                new FifoMatcher.FifoResult(Collections.emptyList(), Collections.emptyList()),
                Collections.emptyMap(),
                "",
                System.currentTimeMillis(),
                "INITIALIZING"
            );
        }
        return current;
    }

    public void setCachedState(CachedLedgerState state) {
        synchronized (updateLock) {
            this.stateHolder.set(state);
            this.lastNavSyncTime = System.currentTimeMillis();
        }
    }

    public void invalidateCache() {
        synchronized (updateLock) {
            AmfiNavSync.clearCache();
            stateHolder.set(null);
            lastNavSyncTime = 0L;
            refreshCacheInBackground();
        }
    }

    public Map<String, BigDecimal> getJan2018FmvMap() {
        return marketDataRepository != null ? marketDataRepository.getJan2018FmvMap() : Collections.emptyMap();
    }
}
