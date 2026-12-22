package io.github.furiousrec.datadock.service;

import io.github.furiousrec.datadock.domain.ImportNotFoundException;
import io.github.furiousrec.datadock.domain.Sale;
import io.github.furiousrec.datadock.domain.SalesCsv;
import java.math.BigDecimal;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class SalesService {
    private static final Logger log = LoggerFactory.getLogger(SalesService.class);
    private final JdbcTemplate database;

    public SalesService(JdbcTemplate database) {
        this.database = database;
    }

    public record ImportResult(UUID id, int rows, String sha256) {}
    public record ImportView(UUID id, int rows, String sha256, OffsetDateTime createdAt) {}
    public record SaleView(long id, UUID importId, LocalDate soldAt, String sku,
            String category, int quantity, BigDecimal unitPrice) {}
    public record Summary(long rows, long units, BigDecimal revenue, String currency) {}
    public record DailySummary(LocalDate date, long rows, long units, BigDecimal revenue) {}
    public record CategorySummary(String category, long units, BigDecimal revenue) {}
    public record ProductSummary(String sku, long rows, long units, BigDecimal revenue) {}

    @Transactional
    public ImportResult importCsv(byte[] bytes) {
        List<Sale> sales = SalesCsv.parse(bytes);
        String hash = hash(bytes);
        UUID importId = UUID.randomUUID();
        // The UNIQUE constraint also handles simultaneous identical uploads.
        database.update("INSERT INTO import_batch(id, sha256, row_count) VALUES (?, ?, ?)",
                importId, hash, sales.size());
        database.batchUpdate("""
                INSERT INTO sale(import_id, sold_at, sku, category, quantity, unit_price)
                VALUES (?, ?, ?, ?, ?, ?)
                """, sales, 500, (statement, sale) -> {
            statement.setObject(1, importId);
            // Keep ISO dates out of java.sql.Date's Julian/Gregorian cutover.
            statement.setObject(2, sale.soldAt());
            statement.setString(3, sale.sku());
            statement.setString(4, sale.category());
            statement.setInt(5, sale.quantity());
            statement.setBigDecimal(6, sale.unitPrice());
        });
        log.info("Persisted import id={} rows={} (transaction pending commit)", importId, sales.size());
        return new ImportResult(importId, sales.size(), hash);
    }

    @Transactional(readOnly = true)
    public ImportView importById(UUID id) {
        List<ImportView> imports = database.query("""
                SELECT id, row_count, sha256, created_at
                FROM import_batch WHERE id = ?
                """, (row, index) -> new ImportView(
                        row.getObject("id", UUID.class),
                        row.getInt("row_count"),
                        row.getString("sha256").strip(),
                        row.getObject("created_at", OffsetDateTime.class)),
                id);
        if (imports.isEmpty()) {
            throw new ImportNotFoundException(id);
        }
        return imports.get(0);
    }

    @Transactional(readOnly = true)
    public List<ImportView> imports(
            OffsetDateTime beforeCreatedAt,
            UUID beforeId,
            int size) {

        if (size < 1 || size > 100) {
            throw new IllegalArgumentException("size must be 1–100.");
        }

        boolean hasCursor = beforeCreatedAt != null || beforeId != null;
        if (hasCursor && (beforeCreatedAt == null || beforeId == null)) {
            throw new IllegalArgumentException(
                    "beforeCreatedAt and beforeId must be supplied together.");
        }

        String cursorClause = hasCursor
                ? " WHERE (created_at, id) < (?, ?)"
                : "";
        List<Object> parameters = new ArrayList<>();
        if (hasCursor) {
            parameters.add(beforeCreatedAt);
            parameters.add(beforeId);
        }
        parameters.add(size);

        return database.query("""
                SELECT id, row_count, sha256, created_at
                FROM import_batch%s
                ORDER BY created_at DESC, id DESC
                LIMIT ?
                """.formatted(cursorClause),
                (row, index) -> new ImportView(
                        row.getObject("id", UUID.class),
                        row.getInt("row_count"),
                        row.getString("sha256").strip(),
                        row.getObject("created_at", OffsetDateTime.class)),
                parameters.toArray());
    }

    @Transactional(readOnly = true)
    public List<SaleView> sales(
            LocalDate from, LocalDate to, String category, String sku, UUID importId,
            LocalDate afterSoldAt, Long afterId, int page, int size) {
        checkRange(from, to);
        if (page < 0 || page > 1_000_000 || size < 1 || size > 100) {
            throw new IllegalArgumentException("page must be 0–1000000 and size must be 1–100.");
        }

        boolean hasCursor = afterSoldAt != null || afterId != null;
        if (hasCursor && (afterSoldAt == null || afterId == null)) {
            throw new IllegalArgumentException(
                    "afterSoldAt and afterId must be supplied together.");
        }
        if (hasCursor && (afterId < 1 || page != 0
                || afterSoldAt.isBefore(from) || afterSoldAt.isAfter(to))) {
            throw new IllegalArgumentException(
                    "cursor must be inside the date range with afterId >= 1 and page = 0.");
        }

        String categoryFilter = normalizeFilter(category, "category");
        String skuFilter = normalizeFilter(sku, "sku");
        String skuClause = skuFilter == null ? "" : " AND sku = ?";
        String categoryClause = categoryFilter == null ? "" : " AND category = ?";
        String importClause = importId == null ? "" : " AND import_id = ?";
        String cursorClause = hasCursor ? " AND (sold_at, id) > (?, ?)" : "";
        String paginationClause = hasCursor ? " LIMIT ?" : " LIMIT ? OFFSET ?";
        List<Object> parameters = new ArrayList<>();
        parameters.add(from);
        parameters.add(to);
        if (categoryFilter != null) parameters.add(categoryFilter);
        if (skuFilter != null) parameters.add(skuFilter);
        if (importId != null) parameters.add(importId);
        if (hasCursor) {
            parameters.add(afterSoldAt);
            parameters.add(afterId);
        }
        parameters.add(size);
        if (!hasCursor) parameters.add((long) page * size);

        return database.query("""
                SELECT id, import_id, sold_at, sku, category, quantity, unit_price
                FROM sale WHERE sold_at BETWEEN ? AND ?%s%s%s%s
                ORDER BY sold_at, id%s
                """.formatted(categoryClause, skuClause, importClause, cursorClause, paginationClause),
                (row, index) -> new SaleView(row.getLong("id"),
                        row.getObject("import_id", UUID.class),
                        row.getObject("sold_at", LocalDate.class),
                        row.getString("sku"), row.getString("category"),
                        row.getInt("quantity"), row.getBigDecimal("unit_price")),
                parameters.toArray());
    }

    @Transactional(readOnly = true)
    public Summary summary(LocalDate from, LocalDate to, String category, UUID importId) {
        checkRange(from, to);
        String categoryFilter = normalizeFilter(category, "category");
        String categoryClause = categoryFilter == null ? "" : " AND category = ?";
        String importClause = importId == null ? "" : " AND import_id = ?";
        List<Object> parameters = new ArrayList<>();
        parameters.add(from);
        parameters.add(to);
        if (categoryFilter != null) parameters.add(categoryFilter);
        if (importId != null) parameters.add(importId);
        return database.queryForObject("""
                SELECT COUNT(*) AS rows, COALESCE(SUM(quantity), 0) AS units,
                  COALESCE(SUM(quantity * unit_price), 0) AS revenue
                FROM sale WHERE sold_at BETWEEN ? AND ?%s%s
                """.formatted(categoryClause, importClause), (row, index) -> new Summary(row.getLong("rows"), row.getLong("units"),
                row.getBigDecimal("revenue"), "EUR"), parameters.toArray());
    }

    @Transactional(readOnly = true)
    public List<DailySummary> daily(
            LocalDate from,
            LocalDate to,
            String category,
            UUID importId) {
        checkRange(from, to);
        String categoryFilter = normalizeFilter(category, "category");
        String categoryClause = categoryFilter == null ? "" : " AND category = ?";
        String importClause = importId == null ? "" : " AND import_id = ?";
        List<Object> parameters = new ArrayList<>();
        parameters.add(from);
        parameters.add(to);
        if (categoryFilter != null) parameters.add(categoryFilter);
        if (importId != null) parameters.add(importId);

        return database.query("""
                SELECT sold_at, COUNT(*) AS rows, SUM(quantity) AS units,
                  SUM(quantity * unit_price) AS revenue
                FROM sale WHERE sold_at BETWEEN ? AND ?%s%s
                GROUP BY sold_at ORDER BY sold_at
                """.formatted(categoryClause, importClause), (row, index) -> new DailySummary(
                        row.getObject("sold_at", LocalDate.class),
                        row.getLong("rows"),
                        row.getLong("units"),
                        row.getBigDecimal("revenue")),
                parameters.toArray());
    }

    @Transactional(readOnly = true)
    public List<CategorySummary> categories(LocalDate from, LocalDate to, UUID importId) {
        checkRange(from, to);
        String importClause = importId == null ? "" : " AND import_id = ?";
        List<Object> parameters = new ArrayList<>();
        parameters.add(from);
        parameters.add(to);
        if (importId != null) parameters.add(importId);
        return database.query("""
                SELECT category, SUM(quantity) AS units, SUM(quantity * unit_price) AS revenue
                FROM sale WHERE sold_at BETWEEN ? AND ?%s
                GROUP BY category ORDER BY revenue DESC, category
                """.formatted(importClause), (row, index) -> new CategorySummary(row.getString("category"),
                row.getLong("units"), row.getBigDecimal("revenue")), parameters.toArray());
    }

    @Transactional(readOnly = true)
    public List<ProductSummary> products(
            LocalDate from,
            LocalDate to,
            String category,
            UUID importId,
            int limit) {
        checkRange(from, to);
        if (limit < 1 || limit > 100) {
            throw new IllegalArgumentException("limit must be 1–100.");
        }

        String categoryFilter = normalizeFilter(category, "category");
        String categoryClause = categoryFilter == null ? "" : " AND category = ?";
        String importClause = importId == null ? "" : " AND import_id = ?";
        List<Object> parameters = new ArrayList<>();
        parameters.add(from);
        parameters.add(to);
        if (categoryFilter != null) parameters.add(categoryFilter);
        if (importId != null) parameters.add(importId);
        parameters.add(limit);

        return database.query("""
                SELECT sku, COUNT(*) AS rows, SUM(quantity) AS units,
                  SUM(quantity * unit_price) AS revenue
                FROM sale WHERE sold_at BETWEEN ? AND ?%s%s
                GROUP BY sku ORDER BY revenue DESC, sku
                LIMIT ?
                """.formatted(categoryClause, importClause), (row, index) -> new ProductSummary(
                        row.getString("sku"),
                        row.getLong("rows"),
                        row.getLong("units"),
                        row.getBigDecimal("revenue")),
                parameters.toArray());
    }

    private static String normalizeFilter(String value, String parameter) {
        if (value == null) return null;
        String clean = value.strip();
        if (clean.isEmpty() || clean.length() > 80
                || clean.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException(
                    parameter + " must be 1–80 characters without control characters.");
        }
        return clean;
    }

    private static void checkRange(LocalDate from, LocalDate to) {
        // Match the four-digit, positive-year CSV contract before binding dates
        // to JDBC. Extreme LocalDate values can exceed PostgreSQL's date range.
        if (from.getYear() < 1 || from.getYear() > 9999
                || to.getYear() < 1 || to.getYear() > 9999) {
            throw new IllegalArgumentException(
                    "from and to must be between 0001-01-01 and 9999-12-31.");
        }
        if (from.isAfter(to)) throw new IllegalArgumentException("from must not be after to.");
    }

    private static String hash(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }
}
