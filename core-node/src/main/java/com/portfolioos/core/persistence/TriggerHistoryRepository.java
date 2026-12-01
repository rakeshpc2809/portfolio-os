package com.portfolioos.core.persistence;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import java.io.File;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Optional;

public class TriggerHistoryRepository {

    private final HikariDataSource dataSource;
    private final boolean readOnly;
    private static final DateTimeFormatter ISO_FORMATTER = DateTimeFormatter.ISO_LOCAL_DATE_TIME;

    public TriggerHistoryRepository() {
        this(com.portfolioos.core.config.DbPathResolver.resolveDatabasePath("data/tax_ledger.db", "SQLITE_PATH"));
    }

    public TriggerHistoryRepository(String dbPath) {
        this(dbPath, false);
    }

    public TriggerHistoryRepository(String dbPath, boolean readOnly) {
        this.readOnly = readOnly;
        String resolvedPath = com.portfolioos.core.config.DbPathResolver.resolveDatabasePath(dbPath, "SQLITE_PATH");
        try {
            Class.forName("org.sqlite.JDBC");
        } catch (ClassNotFoundException e) {
            throw new RuntimeException("SQLite JDBC driver not found", e);
        }

        String jdbcUrl;
        if (":memory:".equals(resolvedPath)) {
            jdbcUrl = "jdbc:sqlite::memory:";
        } else if (resolvedPath != null && resolvedPath.startsWith("jdbc:sqlite:")) {
            jdbcUrl = resolvedPath;
        } else {
            File file = new File(resolvedPath);
            if (file.getParentFile() != null) {
                file.getParentFile().mkdirs();
            }
            jdbcUrl = "jdbc:sqlite:" + file.getAbsolutePath();
        }

        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(jdbcUrl);
        config.setDriverClassName("org.sqlite.JDBC");
        config.setMaximumPoolSize(1);
        config.setMinimumIdle(1);
        config.setConnectionInitSql("PRAGMA journal_mode=WAL; PRAGMA synchronous=NORMAL; PRAGMA busy_timeout=5000;");
        config.setPoolName("TriggerHistoryPool");

        this.dataSource = new HikariDataSource(config);
        if (!readOnly) {
            initSchema();
        }
    }

    public TriggerHistoryRepository(HikariDataSource dataSource) {
        this(dataSource, false);
    }

    public TriggerHistoryRepository(HikariDataSource dataSource, boolean readOnly) {
        this.dataSource = dataSource;
        this.readOnly = readOnly;
        if (!readOnly) {
            initSchema();
        }
    }

    public TriggerHistoryRepository asReadOnly() {
        if (this.readOnly) return this;
        return new TriggerHistoryRepository(this.dataSource, true);
    }

    public boolean isReadOnly() {
        return readOnly;
    }

    private Connection getConnection() throws SQLException {
        return dataSource.getConnection();
    }

    private void initSchema() {
        try (Connection conn = getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.execute(
                "CREATE TABLE IF NOT EXISTS rebalance_trigger_history (" +
                "  plan_id TEXT PRIMARY KEY," +
                "  trigger_type TEXT NOT NULL," +
                "  reason_code TEXT NOT NULL," +
                "  fired_at TEXT NOT NULL," +
                "  has_sell_side INTEGER NOT NULL," +
                "  has_gold_buy INTEGER NOT NULL," +
                "  details_json TEXT," +
                "  drawdown_tier INTEGER DEFAULT 0" +
                ")"
            );
            boolean hasColumn = false;
            try (ResultSet rs = stmt.executeQuery("PRAGMA table_info(rebalance_trigger_history)")) {
                while (rs.next()) {
                    String colName = rs.getString("name");
                    if ("drawdown_tier".equalsIgnoreCase(colName)) {
                        hasColumn = true;
                        break;
                    }
                }
            }
            if (!hasColumn) {
                stmt.execute("ALTER TABLE rebalance_trigger_history ADD COLUMN drawdown_tier INTEGER DEFAULT 0");
            }
            stmt.execute(
                "CREATE TABLE IF NOT EXISTS active_drawdown_baseline (" +
                "  id INTEGER PRIMARY KEY CHECK (id = 1)," +
                "  baseline_value TEXT NOT NULL," +
                "  recorded_at TEXT NOT NULL," +
                "  max_fired_tier INTEGER NOT NULL DEFAULT 0" +
                ")"
            );
            boolean hasMaxFiredTier = false;
            try (ResultSet rs = stmt.executeQuery("PRAGMA table_info(active_drawdown_baseline)")) {
                while (rs.next()) {
                    String colName = rs.getString("name");
                    if ("max_fired_tier".equalsIgnoreCase(colName)) {
                        hasMaxFiredTier = true;
                        break;
                    }
                }
            }
            if (!hasMaxFiredTier) {
                stmt.execute("ALTER TABLE active_drawdown_baseline ADD COLUMN max_fired_tier INTEGER NOT NULL DEFAULT 0");
            }
            stmt.execute(
                "CREATE TABLE IF NOT EXISTS nifty_tri_watermark (" +
                "  id INTEGER PRIMARY KEY CHECK (id = 1)," +
                "  watermark_value TEXT NOT NULL," +
                "  recorded_at TEXT NOT NULL" +
                ")"
            );
            stmt.execute(
                "CREATE TABLE IF NOT EXISTS scheduled_rebalance_history (" +
                "  id INTEGER PRIMARY KEY AUTOINCREMENT," +
                "  run_year INTEGER NOT NULL," +
                "  run_month INTEGER NOT NULL," +
                "  executed_at TEXT NOT NULL," +
                "  UNIQUE (run_year, run_month)" +
                ")"
            );
            stmt.execute(
                "CREATE TABLE IF NOT EXISTS loss_carry_forward (" +
                "  fy TEXT PRIMARY KEY," +
                "  stcl_brought_forward REAL NOT NULL DEFAULT 0.0," +
                "  ltcl_brought_forward REAL NOT NULL DEFAULT 0.0," +
                "  updated_at TEXT NOT NULL" +
                ")"
            );
            stmt.execute(
                "CREATE TABLE IF NOT EXISTS pending_rebalance_orders (" +
                "  order_id TEXT PRIMARY KEY," +
                "  plan_id TEXT NOT NULL," +
                "  asset_id TEXT NOT NULL," +
                "  asset_name TEXT," +
                "  side TEXT NOT NULL," +
                "  expected_amount_inr REAL NOT NULL," +
                "  status TEXT NOT NULL DEFAULT 'PENDING_SETTLEMENT'," +
                "  created_at TEXT NOT NULL," +
                "  settled_at TEXT," +
                "  settled_units REAL," +
                "  settled_nav REAL" +
                ")"
            );
        } catch (SQLException e) {
            throw new RuntimeException("Failed to initialize rebalance_trigger_history schema", e);
        }
    }

    public void recordExecution(
        String planId,
        String triggerType,
        String reasonCode,
        LocalDateTime firedAt,
        boolean hasSellSide,
        boolean hasGoldBuy,
        String detailsJson,
        int drawdownTier
    ) {
        if (readOnly) {
            return;
        }
        String sql = "INSERT OR REPLACE INTO rebalance_trigger_history " +
                     "(plan_id, trigger_type, reason_code, fired_at, has_sell_side, has_gold_buy, details_json, drawdown_tier) " +
                     "VALUES (?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, planId);
            stmt.setString(2, triggerType);
            stmt.setString(3, reasonCode);
            stmt.setString(4, firedAt.format(ISO_FORMATTER));
            stmt.setInt(5, hasSellSide ? 1 : 0);
            stmt.setInt(6, hasGoldBuy ? 1 : 0);
            stmt.setString(7, detailsJson != null ? detailsJson : "");
            stmt.setInt(8, drawdownTier);
            stmt.executeUpdate();
        } catch (SQLException e) {
            throw new RuntimeException("Failed to record trigger execution", e);
        }
    }

    public Optional<LocalDateTime> getLastSellSideFiringDate() {
        String sql = "SELECT MAX(fired_at) FROM rebalance_trigger_history WHERE has_sell_side = 1";
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql);
             ResultSet rs = stmt.executeQuery()) {
            if (rs.next()) {
                String str = rs.getString(1);
                if (str != null && !str.isBlank()) {
                    return Optional.of(LocalDateTime.parse(str, ISO_FORMATTER));
                }
            }
            return Optional.empty();
        } catch (SQLException e) {
            throw new RuntimeException("Failed to query last sell-side firing date", e);
        }
    }

    public Optional<LocalDateTime> getLastGoldBuyDate() {
        String sql = "SELECT MAX(fired_at) FROM rebalance_trigger_history WHERE has_gold_buy = 1";
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql);
             ResultSet rs = stmt.executeQuery()) {
            if (rs.next()) {
                String str = rs.getString(1);
                if (str != null && !str.isBlank()) {
                    return Optional.of(LocalDateTime.parse(str, ISO_FORMATTER));
                }
            }
            return Optional.empty();
        } catch (SQLException e) {
            throw new RuntimeException("Failed to query last Gold buy date", e);
        }
    }

    public int getMaxFiredDrawdownTierWithinDays(java.time.LocalDate today, int days) {
        String cutoff = today.minusDays(days).atStartOfDay().format(ISO_FORMATTER);
        String sql = "SELECT COALESCE(MAX(drawdown_tier), 0) FROM rebalance_trigger_history " +
                     "WHERE trigger_type = 'DRAWDOWN' AND has_sell_side = 1 AND fired_at >= ?";
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, cutoff);
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) {
                    return rs.getInt(1);
                }
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to query max fired drawdown tier", e);
        }
        return 0;
    }

    public Optional<String> getExecutedPlanSnapshot(String planId) {
        String sql = "SELECT details_json FROM rebalance_trigger_history WHERE plan_id = ?";
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, planId);
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) {
                    String json = rs.getString(1);
                    return Optional.ofNullable(json);
                }
            }
            return Optional.empty();
        } catch (SQLException e) {
            throw new RuntimeException("Failed to query executed plan snapshot", e);
        }
    }

    public int getRecordCount() {
        String sql = "SELECT COUNT(*) FROM rebalance_trigger_history";
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql);
             ResultSet rs = stmt.executeQuery()) {
            if (rs.next()) {
                return rs.getInt(1);
            }
            return 0;
        } catch (SQLException e) {
            throw new RuntimeException("Failed to get record count", e);
        }
    }

    public int getActiveDrawdownMaxFiredTier() {
        String sql = "SELECT max_fired_tier FROM active_drawdown_baseline WHERE id = 1";
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql);
             ResultSet rs = stmt.executeQuery()) {
            if (rs.next()) {
                return rs.getInt(1);
            }
            return 0;
        } catch (SQLException e) {
            throw new RuntimeException("Failed to query active drawdown max fired tier", e);
        }
    }

    public void recordDrawdownCycleExecution(BigDecimal baselineIfUnset, int tier) {
        if (readOnly) return;
        String nowStr = LocalDateTime.now().format(ISO_FORMATTER);
        String sqlSelect = "SELECT max_fired_tier FROM active_drawdown_baseline WHERE id = 1";
        try (Connection conn = getConnection()) {
            try (PreparedStatement selectStmt = conn.prepareStatement(sqlSelect);
                 ResultSet rs = selectStmt.executeQuery()) {
                if (rs.next()) {
                    int existing = rs.getInt(1);
                    int newTier = Math.max(existing, tier);
                    String sqlUpdate = "UPDATE active_drawdown_baseline SET max_fired_tier = ?, recorded_at = ? WHERE id = 1";
                    try (PreparedStatement updateStmt = conn.prepareStatement(sqlUpdate)) {
                        updateStmt.setInt(1, newTier);
                        updateStmt.setString(2, nowStr);
                        updateStmt.executeUpdate();
                    }
                } else {
                    String sqlInsert = "INSERT INTO active_drawdown_baseline (id, baseline_value, max_fired_tier, recorded_at) VALUES (1, ?, ?, ?)";
                    try (PreparedStatement insertStmt = conn.prepareStatement(sqlInsert)) {
                        insertStmt.setString(1, baselineIfUnset != null ? baselineIfUnset.toPlainString() : "0.00");
                        insertStmt.setInt(2, tier);
                        insertStmt.setString(3, nowStr);
                        insertStmt.executeUpdate();
                    }
                }
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to record drawdown cycle execution", e);
        }
    }

    public Optional<BigDecimal> getActiveDrawdownArbitrageBaseline() {
        String sql = "SELECT baseline_value FROM active_drawdown_baseline WHERE id = 1";
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql);
             ResultSet rs = stmt.executeQuery()) {
            if (rs.next()) {
                String val = rs.getString(1);
                if (val != null && !val.isBlank()) {
                    return Optional.of(new BigDecimal(val));
                }
            }
            return Optional.empty();
        } catch (SQLException e) {
            throw new RuntimeException("Failed to query active drawdown baseline", e);
        }
    }

    public void setActiveDrawdownArbitrageBaseline(BigDecimal baseline) {
        if (readOnly || baseline == null) return;
        String sql = "INSERT OR REPLACE INTO active_drawdown_baseline (id, baseline_value, recorded_at) VALUES (1, ?, ?)";
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, baseline.toPlainString());
            stmt.setString(2, LocalDateTime.now().format(ISO_FORMATTER));
            stmt.executeUpdate();
        } catch (SQLException e) {
            throw new RuntimeException("Failed to persist active drawdown baseline", e);
        }
    }

    public void clearActiveDrawdownArbitrageBaseline() {
        if (readOnly) return;
        String sql = "DELETE FROM active_drawdown_baseline WHERE id = 1";
        try (Connection conn = getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.execute(sql);
        } catch (SQLException e) {
            throw new RuntimeException("Failed to clear active drawdown baseline", e);
        }
    }

    public Optional<BigDecimal> getNiftyTriWatermark() {
        String sql = "SELECT watermark_value FROM nifty_tri_watermark WHERE id = 1";
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql);
             ResultSet rs = stmt.executeQuery()) {
            if (rs.next()) {
                String val = rs.getString(1);
                if (val != null && !val.isBlank()) {
                    return Optional.of(new BigDecimal(val));
                }
            }
            return Optional.empty();
        } catch (SQLException e) {
            throw new RuntimeException("Failed to query Nifty TRI watermark", e);
        }
    }

    public void setNiftyTriWatermark(BigDecimal watermark) {
        if (readOnly || watermark == null) return;
        String sql = "INSERT OR REPLACE INTO nifty_tri_watermark (id, watermark_value, recorded_at) VALUES (1, ?, ?)";
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, watermark.toPlainString());
            stmt.setString(2, LocalDateTime.now().format(ISO_FORMATTER));
            stmt.executeUpdate();
        } catch (SQLException e) {
            throw new RuntimeException("Failed to persist Nifty TRI watermark", e);
        }
    }

    public boolean hasScheduledRunExecutedForMonth(int year, int month) {
        String sql = "SELECT COUNT(*) FROM scheduled_rebalance_history WHERE run_year = ? AND run_month = ?";
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setInt(1, year);
            stmt.setInt(2, month);
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) {
                    return rs.getInt(1) > 0;
                }
            }
            return false;
        } catch (SQLException e) {
            throw new RuntimeException("Failed to query scheduled rebalance history", e);
        }
    }

    public void recordScheduledRunExecution(int year, int month, LocalDateTime executedAt) {
        if (readOnly) return;
        String sql = "INSERT OR REPLACE INTO scheduled_rebalance_history (run_year, run_month, executed_at) VALUES (?, ?, ?)";
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setInt(1, year);
            stmt.setInt(2, month);
            stmt.setString(3, (executedAt != null ? executedAt : LocalDateTime.now()).format(ISO_FORMATTER));
            stmt.executeUpdate();
        } catch (SQLException e) {
            throw new RuntimeException("Failed to record scheduled rebalance run", e);
        }
    }

    public Optional<LocalDateTime> getLastScheduledRunDate() {
        String sql = "SELECT MAX(executed_at) FROM scheduled_rebalance_history";
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql);
             ResultSet rs = stmt.executeQuery()) {
            if (rs.next()) {
                String str = rs.getString(1);
                if (str != null && !str.isBlank()) {
                    return Optional.of(LocalDateTime.parse(str, ISO_FORMATTER));
                }
            }
            return Optional.empty();
        } catch (SQLException e) {
            throw new RuntimeException("Failed to query last scheduled run date", e);
        }
    }

    public record LossCarryForwardEntry(
        String fy,
        BigDecimal stclBroughtForward,
        BigDecimal ltclBroughtForward,
        String updatedAt
    ) {}

    public void saveLossCarryForward(String fy, BigDecimal stclBroughtForward, BigDecimal ltclBroughtForward) {
        if (readOnly) {
            throw new UnsupportedOperationException("Cannot call saveLossCarryForward() on read-only repository view");
        }
        String sql = "INSERT OR REPLACE INTO loss_carry_forward (fy, stcl_brought_forward, ltcl_brought_forward, updated_at) VALUES (?, ?, ?, ?)";
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, fy);
            stmt.setDouble(2, stclBroughtForward != null ? stclBroughtForward.max(BigDecimal.ZERO).doubleValue() : 0.0);
            stmt.setDouble(3, ltclBroughtForward != null ? ltclBroughtForward.max(BigDecimal.ZERO).doubleValue() : 0.0);
            stmt.setString(4, LocalDateTime.now().format(ISO_FORMATTER));
            stmt.executeUpdate();
        } catch (SQLException e) {
            throw new RuntimeException("Failed to save Sec 74 loss carry-forward for FY " + fy, e);
        }
    }

    public Optional<LossCarryForwardEntry> getLossCarryForward(String fy) {
        if (fy == null || fy.isBlank()) return Optional.empty();
        String sql = "SELECT fy, stcl_brought_forward, ltcl_brought_forward, updated_at FROM loss_carry_forward WHERE fy = ?";
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, fy);
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(new LossCarryForwardEntry(
                        rs.getString("fy"),
                        BigDecimal.valueOf(rs.getDouble("stcl_brought_forward")),
                        BigDecimal.valueOf(rs.getDouble("ltcl_brought_forward")),
                        rs.getString("updated_at")
                    ));
                }
            }
            return Optional.empty();
        } catch (SQLException e) {
            return Optional.empty();
        }
    }

    public java.util.List<LossCarryForwardEntry> getAllLossCarryForwards() {
        java.util.List<LossCarryForwardEntry> list = new java.util.ArrayList<>();
        String sql = "SELECT fy, stcl_brought_forward, ltcl_brought_forward, updated_at FROM loss_carry_forward ORDER BY fy DESC";
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql);
             ResultSet rs = stmt.executeQuery()) {
            while (rs.next()) {
                list.add(new LossCarryForwardEntry(
                    rs.getString("fy"),
                    BigDecimal.valueOf(rs.getDouble("stcl_brought_forward")),
                    BigDecimal.valueOf(rs.getDouble("ltcl_brought_forward")),
                    rs.getString("updated_at")
                ));
            }
        } catch (SQLException ignored) {}
        return list;
    }

    public record PendingRebalanceOrder(
        String orderId,
        String planId,
        String assetId,
        String assetName,
        String side,
        BigDecimal expectedAmountInr,
        String status,
        String createdAt,
        String settledAt,
        BigDecimal settledUnits,
        BigDecimal settledNav
    ) {}

    public void recordPendingOrder(
        String orderId,
        String planId,
        String assetId,
        String assetName,
        String side,
        BigDecimal expectedAmountInr
    ) {
        if (readOnly) return;
        String sql = "INSERT OR IGNORE INTO pending_rebalance_orders " +
                     "(order_id, plan_id, asset_id, asset_name, side, expected_amount_inr, status, created_at) " +
                     "VALUES (?, ?, ?, ?, ?, ?, 'PENDING_SETTLEMENT', ?)";
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, orderId);
            stmt.setString(2, planId);
            stmt.setString(3, assetId);
            stmt.setString(4, assetName != null ? assetName : assetId);
            stmt.setString(5, side);
            stmt.setDouble(6, expectedAmountInr != null ? expectedAmountInr.doubleValue() : 0.0);
            stmt.setString(7, LocalDateTime.now().format(ISO_FORMATTER));
            stmt.executeUpdate();
        } catch (SQLException e) {
            throw new RuntimeException("Failed to record pending rebalance order", e);
        }
    }

    public java.util.List<PendingRebalanceOrder> getPendingOrders(boolean includeSettled) {
        java.util.List<PendingRebalanceOrder> list = new java.util.ArrayList<>();
        String sql = includeSettled
            ? "SELECT * FROM pending_rebalance_orders ORDER BY created_at DESC LIMIT 100"
            : "SELECT * FROM pending_rebalance_orders WHERE status = 'PENDING_SETTLEMENT' ORDER BY created_at DESC";
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql);
             ResultSet rs = stmt.executeQuery()) {
            while (rs.next()) {
                double u = rs.getDouble("settled_units");
                BigDecimal settledUnits = rs.wasNull() ? null : BigDecimal.valueOf(u);
                double n = rs.getDouble("settled_nav");
                BigDecimal settledNav = rs.wasNull() ? null : BigDecimal.valueOf(n);
                list.add(new PendingRebalanceOrder(
                    rs.getString("order_id"),
                    rs.getString("plan_id"),
                    rs.getString("asset_id"),
                    rs.getString("asset_name"),
                    rs.getString("side"),
                    BigDecimal.valueOf(rs.getDouble("expected_amount_inr")),
                    rs.getString("status"),
                    rs.getString("created_at"),
                    rs.getString("settled_at"),
                    settledUnits,
                    settledNav
                ));
            }
        } catch (SQLException ignored) {}
        return list;
    }

    public boolean markOrderReconciled(String orderId, BigDecimal settledUnits, BigDecimal settledNav) {
        if (readOnly) {
            throw new UnsupportedOperationException("Cannot call markOrderReconciled() on read-only repository view");
        }
        String sql = "UPDATE pending_rebalance_orders SET status = 'RECONCILED', settled_at = ?, settled_units = ?, settled_nav = ? WHERE order_id = ?";
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, LocalDateTime.now().format(ISO_FORMATTER));
            if (settledUnits != null) stmt.setDouble(2, settledUnits.doubleValue()); else stmt.setNull(2, java.sql.Types.REAL);
            if (settledNav != null) stmt.setDouble(3, settledNav.doubleValue()); else stmt.setNull(3, java.sql.Types.REAL);
            stmt.setString(4, orderId);
            return stmt.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new RuntimeException("Failed to mark order reconciled: " + orderId, e);
        }
    }

    public int reconcileOrdersWithEvents(java.util.List<com.portfolioos.core.model.TaxEvent> events) {
        if (readOnly || events == null || events.isEmpty()) return 0;
        java.util.List<PendingRebalanceOrder> pending = getPendingOrders(false);
        if (pending.isEmpty()) return 0;
        int matchedCount = 0;
        for (PendingRebalanceOrder order : pending) {
            java.time.LocalDate orderDate;
            try {
                orderDate = LocalDateTime.parse(order.createdAt(), ISO_FORMATTER).toLocalDate();
            } catch (Exception e) {
                orderDate = java.time.LocalDate.now().minusDays(7);
            }
            for (var ev : events) {
                if (ev.assetId() == null || !ev.assetId().equalsIgnoreCase(order.assetId())) continue;
                boolean sideMatch = ("BUY".equalsIgnoreCase(order.side()) && ev.eventType() == com.portfolioos.core.model.EventType.ACQUISITION)
                    || ("SELL".equalsIgnoreCase(order.side()) && ev.eventType() == com.portfolioos.core.model.EventType.DISPOSAL);
                if (!sideMatch) continue;
                if (ev.eventDate() != null && ev.eventDate().isBefore(orderDate.minusDays(1))) continue;
                if (ev.grossAmount() != null && order.expectedAmountInr().compareTo(BigDecimal.ZERO) > 0) {
                    BigDecimal diff = ev.grossAmount().subtract(order.expectedAmountInr()).abs();
                    BigDecimal tol = order.expectedAmountInr().multiply(new BigDecimal("0.05")).max(new BigDecimal("10.0"));
                    if (diff.compareTo(tol) <= 0) {
                        markOrderReconciled(order.orderId(), ev.units(), ev.pricePerUnit());
                        matchedCount++;
                        break;
                    }
                }
            }
        }
        return matchedCount;
    }

    public void clearAll() {
        if (readOnly) {
            throw new UnsupportedOperationException("Cannot call clearAll() on read-only repository view");
        }
        try (Connection conn = getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.execute("DELETE FROM rebalance_trigger_history");
            stmt.execute("DELETE FROM active_drawdown_baseline");
            stmt.execute("DELETE FROM nifty_tri_watermark");
            stmt.execute("DELETE FROM scheduled_rebalance_history");
            stmt.execute("DELETE FROM loss_carry_forward");
            stmt.execute("DELETE FROM pending_rebalance_orders");
        } catch (SQLException e) {
            throw new RuntimeException("Failed to clear trigger history", e);
        }
    }

    public void close() {
        if (dataSource != null && !dataSource.isClosed()) {
            dataSource.close();
        }
    }
}
