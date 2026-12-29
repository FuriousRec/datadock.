package io.github.furiousrec.datadock;

import static org.junit.jupiter.api.Assertions.*;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.math.BigDecimal;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "app.api-key=integration-test-key-at-least-32-characters")
class ApiIT {
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17");
    static {
        POSTGRES.start();
    }
    static final String KEY = "integration-test-key-at-least-32-characters";
    static final String CSV = "sold_at,sku,category,quantity,unit_price\n"
            + "2026-09-01,A,Accessories,2,49.90\n"
            + "2026-09-02,B,Displays,1,199.00\n";
    @Value("${local.server.port}") int port;
    @Autowired JdbcTemplate database;
    final HttpClient client = HttpClient.newHttpClient();

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @BeforeEach
    void cleanDatabase() {
        database.execute("TRUNCATE sale, import_batch RESTART IDENTITY CASCADE");
    }

    @Test
    void importsAndCalculatesRevenue() throws Exception {
        assertEquals(201, upload(CSV).statusCode());
        assertEquals(2, database.queryForObject("SELECT COUNT(*) FROM sale", Integer.class));
        assertEquals(new BigDecimal("298.80"),
                database.queryForObject("SELECT SUM(quantity * unit_price) FROM sale", BigDecimal.class));
        var response = get("/api/v1/analytics/summary?from=2026-09-01&to=2026-09-01", true);
        assertEquals(200, response.statusCode());
        assertTrue(response.body().contains("99.80"), response.body());
        assertEquals(200, get("/api/v1/sales?page=0&size=1", true).statusCode());
        assertEquals(200, get("/api/v1/analytics/categories", true).statusCode());
    }

    @Test
    void preservesIsoDatesAcrossImportReadAndAnalytics() throws Exception {
        var dates = java.util.List.of("0001-01-01", "1500-03-01", "1582-10-04",
                "1582-10-05", "1582-10-10", "1582-10-14", "1582-10-15", "9999-12-31");
        StringBuilder csv = new StringBuilder("sold_at,sku,category,quantity,unit_price\n");
        for (String date : dates) {
            csv.append(date).append(",HISTORICAL,History,1,2.50\n");
        }
        assertEquals(201, upload(csv.toString()).statusCode());
        // Read as text to check stored values independently of the JDBC date mapper.
        assertEquals(dates, database.queryForList(
                "SELECT sold_at::text FROM sale ORDER BY sold_at", String.class));

        for (String date : dates) {
            var sales = get("/api/v1/sales?from=" + date + "&to=" + date, true);
            assertEquals(200, sales.statusCode());
            assertTrue(sales.body().contains("\"soldAt\":\"" + date + "\""),
                    sales.body());
        }

        String range = "?from=1582-10-10&to=1582-10-14";
        var daily = get("/api/v1/analytics/daily" + range, true);
        assertEquals(200, daily.statusCode());
        assertEquals("[{\"date\":\"1582-10-10\",\"rows\":1,\"units\":1,\"revenue\":2.50},"
                + "{\"date\":\"1582-10-14\",\"rows\":1,\"units\":1,\"revenue\":2.50}]",
                daily.body());
        var summary = get("/api/v1/analytics/summary" + range, true);
        assertEquals(200, summary.statusCode());
        assertEquals("{\"rows\":2,\"units\":2,\"revenue\":5.00,\"currency\":\"EUR\"}",
                summary.body());
        var products = get("/api/v1/analytics/products" + range, true);
        assertEquals(200, products.statusCode());
        assertEquals("[{\"sku\":\"HISTORICAL\",\"rows\":2,\"units\":2,\"revenue\":5.00}]",
                products.body());
        var categories = get("/api/v1/analytics/categories" + range, true);
        assertEquals(200, categories.statusCode());
        assertEquals("[{\"category\":\"History\",\"units\":2,\"revenue\":5.00}]",
                categories.body());
    }

    @Test
    void paginatesExistingIsoDatesWithoutCalendarCutoverShifts() throws Exception {
        assertEquals(201, upload(CSV).statusCode());
        // Seed using SQL date literals so a broken import cannot hide read/query bugs.
        database.execute("UPDATE sale SET sold_at = DATE '1582-10-10' WHERE sku = 'A'");
        database.execute("UPDATE sale SET sold_at = DATE '1582-10-11' WHERE sku = 'B'");
        long firstId = database.queryForObject("SELECT id FROM sale WHERE sku = 'A'", Long.class);

        var first = get("/api/v1/sales?size=1", true);
        assertEquals(200, first.statusCode());
        assertTrue(first.body().contains("\"soldAt\":\"1582-10-10\""), first.body());
        var next = get("/api/v1/sales?size=1&afterSoldAt=1582-10-10&afterId=" + firstId, true);
        assertEquals(200, next.statusCode());
        assertTrue(next.body().contains("\"sku\":\"B\""), next.body());
        assertTrue(next.body().contains("\"soldAt\":\"1582-10-11\""), next.body());
        assertFalse(next.body().contains("\"sku\":\"A\""), next.body());
    }

    @Test
    void resolvesSaleImportIdsToProvenanceMetadata() throws Exception {
        assertEquals(201, upload(CSV).statusCode());
        var saleResponse = get("/api/v1/sales?size=1", true);
        assertEquals(200, saleResponse.statusCode());

        var importId = database.queryForObject(
                "SELECT id FROM import_batch", java.util.UUID.class);
        assertTrue(saleResponse.body().contains(
                "\"importId\":\"" + importId + "\""), saleResponse.body());

        var provenance = get("/api/v1/imports/" + importId, true);
        assertEquals(200, provenance.statusCode());
        assertTrue(provenance.body().contains("\"id\":\"" + importId + "\""),
                provenance.body());
        assertTrue(provenance.body().contains("\"rows\":2"), provenance.body());
        assertTrue(provenance.body().matches(
                ".*\\\"sha256\\\":\\\"[0-9a-f]{64}\\\".*"),
                provenance.body());
        assertTrue(provenance.body().contains("\"createdAt\":"), provenance.body());

        var missing = get(
                "/api/v1/imports/00000000-0000-0000-0000-000000000000", true);
        assertEquals(404, missing.statusCode());
        assertTrue(missing.body().contains("was not found"), missing.body());
        assertEquals(401, get("/api/v1/imports/" + importId, false).statusCode());
    }

    @Test
    void listsRecentImportsWithStableCursorPagination() throws Exception {
        assertEquals(201, upload(CSV).statusCode());
        String secondCsv = "sold_at,sku,category,quantity,unit_price\n"
                + "2026-10-01,C,Accessories,1,5.00\n";
        assertEquals(201, upload(secondCsv).statusCode());

        var olderId = database.queryForObject(
                "SELECT id FROM import_batch WHERE row_count = 2",
                java.util.UUID.class);
        var newerId = database.queryForObject(
                "SELECT id FROM import_batch WHERE row_count = 1",
                java.util.UUID.class);
        database.update("""
                UPDATE import_batch SET created_at = '2026-10-01T00:00:00Z'
                WHERE id = ?
                """, olderId);
        database.update("""
                UPDATE import_batch SET created_at = '2026-10-02T00:00:00Z'
                WHERE id = ?
                """, newerId);

        var firstPage = get("/api/v1/imports?size=1", true);
        assertEquals(200, firstPage.statusCode());
        assertTrue(firstPage.body().contains("\"id\":\"" + newerId + "\""),
                firstPage.body());
        assertFalse(firstPage.body().contains("\"id\":\"" + olderId + "\""),
                firstPage.body());

        var nextPage = get("/api/v1/imports?size=1"
                + "&beforeCreatedAt=2026-10-02T00:00:00Z"
                + "&beforeId=" + newerId, true);
        assertEquals(200, nextPage.statusCode());
        assertTrue(nextPage.body().contains("\"id\":\"" + olderId + "\""),
                nextPage.body());
        assertFalse(nextPage.body().contains("\"id\":\"" + newerId + "\""),
                nextPage.body());

        assertEquals(400, get(
                "/api/v1/imports?beforeId=" + newerId, true).statusCode());
        assertEquals(400, get(
                "/api/v1/imports?beforeCreatedAt=2026-10-02T00:00:00Z",
                true).statusCode());
        assertEquals(400, get("/api/v1/imports?size=0", true).statusCode());
        assertEquals(400, get("/api/v1/imports?size=101", true).statusCode());
        assertEquals(401, get("/api/v1/imports", false).statusCode());
    }

    @Test
    void importHistoryCursorHandlesTimestampTiesAndNewerArrivals() throws Exception {
        String timestamp = "2026-12-10T12:00:00.123456Z";
        // PostgreSQL orders UUIDs by unsigned bytes; these cross Java UUID's
        // signed comparison boundary so an accidental Java re-sort is caught.
        var descendingIds = java.util.List.of(
                "ffffffff-ffff-ffff-ffff-ffffffffffff",
                "80000000-0000-0000-0000-000000000000",
                "7fffffff-ffff-ffff-ffff-ffffffffffff",
                "00000000-0000-0000-0000-000000000001");
        for (int index = 0; index < descendingIds.size(); index++) {
            seedCursorImport(descendingIds.get(index), Integer.toString(index + 1).repeat(64), timestamp);
        }

        var first = get("/api/v1/imports?size=3", true);
        assertEquals(descendingIds.subList(0, 3), importHistoryIds(first));

        String arrivalId = "eeeeeeee-eeee-eeee-eeee-eeeeeeeeeeee";
        seedCursorImport(arrivalId, "5".repeat(64), "2026-12-10T13:00:00Z");
        var second = get("/api/v1/imports?size=3&beforeCreatedAt=" + timestamp
                + "&beforeId=" + descendingIds.get(2), true);
        assertEquals(descendingIds.subList(3, 4), importHistoryIds(second));
        var exhausted = get("/api/v1/imports?size=3&beforeCreatedAt=" + timestamp
                + "&beforeId=" + descendingIds.get(3), true);
        assertTrue(importHistoryIds(exhausted).isEmpty(), exhausted.body());
        assertEquals("[]", exhausted.body());
        // The new row is real and visible when starting fresh, rather than
        // absent because the insertion failed or a stale snapshot was reused.
        var fresh = get("/api/v1/imports?size=1", true);
        assertEquals(java.util.List.of(arrivalId), importHistoryIds(fresh));
    }

    private void seedCursorImport(String id, String hash, String createdAt) {
        var uuid = java.util.UUID.fromString(id);
        database.update("""
                INSERT INTO import_batch(id, sha256, row_count, created_at)
                VALUES (?, ?, 1, ?::timestamptz)
                """, uuid, hash, createdAt);
        database.update("""
                INSERT INTO sale(import_id, sold_at, sku, category, quantity, unit_price)
                VALUES (?, DATE '2026-12-10', 'CURSOR', 'Test', 1, 1.00)
                """, uuid);
    }

    private java.util.List<String> importHistoryIds(HttpResponse<String> response) {
        assertEquals(200, response.statusCode(), response.body());
        return java.util.regex.Pattern.compile("\"id\":\"([0-9a-f-]+)\"")
                .matcher(response.body()).results().map(match -> match.group(1)).toList();
    }

    @Test
    void returnsDailyAnalyticsInChronologicalOrder() throws Exception {
        assertEquals(201, upload(CSV).statusCode());

        var response = get(
                "/api/v1/analytics/daily?from=2026-09-01&to=2026-09-30",
                true);
        assertEquals(200, response.statusCode());
        assertEquals(
                "[{\"date\":\"2026-09-01\",\"rows\":1,\"units\":2,"
                        + "\"revenue\":99.80},"
                        + "{\"date\":\"2026-09-02\",\"rows\":1,\"units\":1,"
                        + "\"revenue\":199.00}]",
                response.body());

        var accessories = get(
                "/api/v1/analytics/daily?from=2026-09-01&to=2026-09-30"
                        + "&category=Accessories",
                true);
        assertEquals(200, accessories.statusCode());
        assertEquals(
                "[{\"date\":\"2026-09-01\",\"rows\":1,\"units\":2,"
                        + "\"revenue\":99.80}]",
                accessories.body());

        var missingCategory = get(
                "/api/v1/analytics/daily?category=Missing",
                true);
        assertEquals(200, missingCategory.statusCode());
        assertEquals("[]", missingCategory.body());

        var empty = get(
                "/api/v1/analytics/daily?from=2026-10-01&to=2026-10-31",
                true);
        assertEquals(200, empty.statusCode());
        assertEquals("[]", empty.body());

        assertEquals(400, get(
                "/api/v1/analytics/daily?from=2026-10-02&to=2026-10-01",
                true).statusCode());
        assertEquals(400, get(
                "/api/v1/analytics/daily?category=%20", true).statusCode());
        assertEquals(400, get(
                "/api/v1/analytics/daily?category=" + "x".repeat(81),
                true).statusCode());
        assertEquals(401, get("/api/v1/analytics/daily", false).statusCode());
    }

    @Test
    void ranksProductsByExactRevenueWithDeterministicTies() throws Exception {
        String productCsv = "sold_at,sku,category,quantity,unit_price\n"
                + "2026-09-01,A,Accessories,2,10.00\n"
                + "2026-09-02,A,Accessories,1,5.00\n"
                + "2026-09-01,C,Displays,2,15.00\n"
                + "2026-09-01,B,Displays,1,30.00\n";
        assertEquals(201, upload(productCsv).statusCode());

        var all = get(
                "/api/v1/analytics/products?from=2026-09-01&to=2026-09-30",
                true);
        assertEquals(200, all.statusCode());
        assertEquals(
                "[{\"sku\":\"B\",\"rows\":1,\"units\":1,\"revenue\":30.00},"
                        + "{\"sku\":\"C\",\"rows\":1,\"units\":2,\"revenue\":30.00},"
                        + "{\"sku\":\"A\",\"rows\":2,\"units\":3,\"revenue\":25.00}]",
                all.body());

        var limited = get("/api/v1/analytics/products?limit=2", true);
        assertEquals(200, limited.statusCode());
        assertFalse(limited.body().contains("\"sku\":\"A\""), limited.body());
        assertTrue(limited.body().contains("\"sku\":\"B\""), limited.body());
        assertTrue(limited.body().contains("\"sku\":\"C\""), limited.body());

        var filtered = get(
                "/api/v1/analytics/products?from=2026-09-02&to=2026-09-02",
                true);
        assertEquals(200, filtered.statusCode());
        assertEquals(
                "[{\"sku\":\"A\",\"rows\":1,\"units\":1,\"revenue\":5.00}]",
                filtered.body());

        var displays = get(
                "/api/v1/analytics/products?category=Displays",
                true);
        assertEquals(200, displays.statusCode());
        assertEquals(
                "[{\"sku\":\"B\",\"rows\":1,\"units\":1,\"revenue\":30.00},"
                        + "{\"sku\":\"C\",\"rows\":1,\"units\":2,\"revenue\":30.00}]",
                displays.body());

        var accessories = get(
                "/api/v1/analytics/products?category=Accessories",
                true);
        assertEquals(200, accessories.statusCode());
        assertEquals(
                "[{\"sku\":\"A\",\"rows\":2,\"units\":3,\"revenue\":25.00}]",
                accessories.body());

        var missingCategory = get(
                "/api/v1/analytics/products?category=Missing",
                true);
        assertEquals(200, missingCategory.statusCode());
        assertEquals("[]", missingCategory.body());

        var empty = get(
                "/api/v1/analytics/products?from=2026-10-01&to=2026-10-31",
                true);
        assertEquals(200, empty.statusCode());
        assertEquals("[]", empty.body());

        assertEquals(400, get(
                "/api/v1/analytics/products?from=2026-09-02&to=2026-09-01",
                true).statusCode());
        assertEquals(400, get(
                "/api/v1/analytics/products?limit=0", true).statusCode());
        assertEquals(400, get(
                "/api/v1/analytics/products?limit=101", true).statusCode());
        assertEquals(400, get(
                "/api/v1/analytics/products?category=%20", true).statusCode());
        assertEquals(400, get(
                "/api/v1/analytics/products?category=" + "x".repeat(81),
                true).statusCode());
        assertEquals(401, get(
                "/api/v1/analytics/products", false).statusCode());
    }

    @Test
    void importsMaximumRowsAndValuesWithExactRevenueAcrossBatches() throws Exception {
        String sku = "S".repeat(80);
        String category = "C".repeat(80);
        String csv = "sold_at,sku,category,quantity,unit_price\n"
                + ("9999-12-31," + sku + "," + category + ",10000,999999.99\n")
                        .repeat(10_000);
        assertTrue(csv.getBytes(java.nio.charset.StandardCharsets.UTF_8).length < 2 * 1024 * 1024,
                "This must exercise the row/value limits within the byte limit");

        var imported = upload(csv);
        assertEquals(201, imported.statusCode(), imported.body());
        assertTrue(imported.body().contains("\"rows\":10000"), imported.body());
        assertEquals(10_000, database.queryForObject("SELECT COUNT(*) FROM sale", Integer.class));
        assertEquals(1, database.queryForObject("SELECT COUNT(*) FROM import_batch", Integer.class));
        assertEquals(10_000, database.queryForObject("SELECT row_count FROM import_batch", Integer.class));
        assertEquals(sku, database.queryForObject("SELECT DISTINCT sku FROM sale", String.class));
        assertEquals(category, database.queryForObject("SELECT DISTINCT category FROM sale", String.class));
        assertEquals(new BigDecimal("99999999000000.00"), database.queryForObject(
                "SELECT SUM(quantity * unit_price) FROM sale", BigDecimal.class));

        // 10,000 rows cross twenty 500-row JDBC batches. The total is far beyond
        // a single row's NUMERIC(8,2), and must retain every cent through HTTP.
        String scope = "?from=9999-12-31&to=9999-12-31";
        var summary = get("/api/v1/analytics/summary" + scope, true);
        assertEquals(200, summary.statusCode());
        assertEquals("{\"rows\":10000,\"units\":100000000,"
                + "\"revenue\":99999999000000.00,\"currency\":\"EUR\"}", summary.body());
        var daily = get("/api/v1/analytics/daily" + scope, true);
        assertEquals(200, daily.statusCode());
        assertEquals("[{\"date\":\"9999-12-31\",\"rows\":10000,"
                + "\"units\":100000000,\"revenue\":99999999000000.00}]", daily.body());
        var products = get("/api/v1/analytics/products" + scope, true);
        assertEquals(200, products.statusCode());
        assertEquals("[{\"sku\":\"" + sku + "\",\"rows\":10000,"
                + "\"units\":100000000,\"revenue\":99999999000000.00}]", products.body());
        var categories = get("/api/v1/analytics/categories" + scope, true);
        assertEquals(200, categories.statusCode());
        assertEquals("[{\"category\":\"" + category + "\",\"units\":100000000,"
                + "\"revenue\":99999999000000.00}]", categories.body());

        assertEquals(409, upload(csv).statusCode());
        assertEquals(10_000, database.queryForObject("SELECT COUNT(*) FROM sale", Integer.class));
        assertEquals(1, database.queryForObject("SELECT COUNT(*) FROM import_batch", Integer.class));
    }

    @Test
    void rejectsOneRowAboveImportLimitWithoutChangingExistingData() throws Exception {
        assertEquals(201, upload(CSV).statusCode());
        var originalImports = database.queryForList("SELECT * FROM import_batch ORDER BY id");
        var originalSales = database.queryForList("SELECT * FROM sale ORDER BY id");
        String oversized = "sold_at,sku,category,quantity,unit_price\n"
                + "2026-12-13,LIMIT,Boundary,1,1.00\n".repeat(10_001);
        var rejected = upload(oversized);
        assertEquals(400, rejected.statusCode(), rejected.body());
        assertTrue(rejected.body().contains("Maximum 10000 sales per import"), rejected.body());
        assertEquals(originalImports,
                database.queryForList("SELECT * FROM import_batch ORDER BY id"));
        assertEquals(originalSales, database.queryForList("SELECT * FROM sale ORDER BY id"));
        assertEquals(409, upload(CSV).statusCode(), "Existing duplicate detection must survive rejection");
    }

    @Test
    void enforcesMultipartFileLimitInUtf8Bytes() throws Exception {
        int limit = 2 * 1024 * 1024;
        String header = "sold_at,sku,category,quantity,unit_price\n";
        String row = "2026-09-01," + "品".repeat(80) + "," + "類".repeat(80) + ",1,1.00\n";
        int rows = (limit - header.length()) / row.getBytes(StandardCharsets.UTF_8).length;
        String csv = header + row.repeat(rows);
        int padding = limit - csv.getBytes(StandardCharsets.UTF_8).length;
        // Pad the last price field with spaces that the CSV parser strips.
        String prefix = csv.substring(0, csv.length() - 1) + " ".repeat(padding);
        String exact = prefix + "\n";
        String oversized = prefix + " \n";
        assertEquals(limit, exact.getBytes(StandardCharsets.UTF_8).length);
        assertEquals(limit + 1, oversized.getBytes(StandardCharsets.UTF_8).length);
        assertTrue(oversized.length() < limit, "The oversized CSV must only exceed the byte limit");

        var accepted = upload(exact);
        assertEquals(201, accepted.statusCode(), accepted.body());
        assertEquals(rows, database.queryForObject("SELECT COUNT(*) FROM sale", Integer.class));
        var originalImport = database.queryForMap("SELECT * FROM import_batch");
        assertEquals(rows, originalImport.get("row_count"));
        assertEquals("品".repeat(80), database.queryForObject("SELECT DISTINCT sku FROM sale", String.class));

        var rejected = upload(oversized);
        assertEquals(413, rejected.statusCode(), rejected.body());
        assertTrue(rejected.headers().firstValue("Content-Type").orElse("")
                .startsWith("application/problem+json"), rejected.body());
        assertTrue(rejected.body().contains("\"status\":413"), rejected.body());
        assertEquals(originalImport, database.queryForMap("SELECT * FROM import_batch"));
        assertEquals(rows, database.queryForObject("SELECT COUNT(*) FROM sale", Integer.class));
    }

    @Test
    void rejectsInvalidRowsWithoutPartialWrites() throws Exception {
        assertEquals(400, upload(CSV + "2026-09-02,C,Accessories,-1,1\n").statusCode());
        assertEquals(0, database.queryForObject("SELECT COUNT(*) FROM sale", Integer.class));
        assertEquals(0, database.queryForObject("SELECT COUNT(*) FROM import_batch", Integer.class));
    }

    @Test
    void databaseFailureAfterFirstBatchRollsBackAndAllowsExactRetry() throws Exception {
        assertEquals(201, upload(CSV).statusCode());
        var originalImports = database.queryForList("SELECT * FROM import_batch ORDER BY id");
        var originalSales = database.queryForList("SELECT * FROM sale ORDER BY id");

        // All rows pass CSV validation. Row 501 fails only in PostgreSQL, after
        // the service has executed its first 500-row JDBC batch.
        StringBuilder csv = new StringBuilder("sold_at,sku,category,quantity,unit_price\n");
        for (int index = 1; index <= 501; index++) {
            String sku = index == 501 ? "DATABASE_REJECT" : "ROW_" + index;
            csv.append("2026-11-01,").append(sku).append(",Rollback,1,2.00\n");
        }
        String failedCsv = csv.toString();
        database.execute("""
                ALTER TABLE sale ADD CONSTRAINT test_reject_last_row
                CHECK (sku <> 'DATABASE_REJECT')
                """);
        try {
            var failure = upload(failedCsv);
            assertEquals(500, failure.statusCode(), failure.body());
            assertFalse(failure.body().contains("test_reject_last_row"), failure.body());
            assertFalse(failure.body().contains("DATABASE_REJECT"), failure.body());
            assertEquals(originalImports,
                    database.queryForList("SELECT * FROM import_batch ORDER BY id"));
            assertEquals(originalSales,
                    database.queryForList("SELECT * FROM sale ORDER BY id"));
        } finally {
            // This constraint exists only in the disposable test database.
            database.execute("ALTER TABLE sale DROP CONSTRAINT test_reject_last_row");
        }

        // A failed transaction must not retain the upload hash and poison retries.
        var retried = upload(failedCsv);
        assertEquals(201, retried.statusCode(), retried.body());
        assertEquals(501, database.queryForObject(
                "SELECT COUNT(*) FROM sale WHERE category = 'Rollback'", Integer.class));
        assertEquals(503, database.queryForObject("SELECT COUNT(*) FROM sale", Integer.class));
        assertEquals(2, database.queryForObject("SELECT COUNT(*) FROM import_batch", Integer.class));
        assertEquals(409, upload(failedCsv).statusCode());
        assertEquals(503, database.queryForObject("SELECT COUNT(*) FROM sale", Integer.class));
    }

    @Test
    void duplicateUploadsDoNotDoubleCount() throws Exception {
        assertEquals(201, upload(CSV).statusCode());
        assertEquals(409, upload(CSV).statusCode());
        assertEquals(2, database.queryForObject("SELECT COUNT(*) FROM sale", Integer.class));
    }

    @Test
    void simultaneousDuplicatesCommitOnlyOnce() throws Exception {
        var first = CompletableFuture.supplyAsync(() -> uploadUnchecked(CSV));
        var second = CompletableFuture.supplyAsync(() -> uploadUnchecked(CSV));
        var statuses = java.util.stream.Stream.of(first.get(), second.get()).sorted().toList();
        assertEquals(java.util.List.of(201, 409), statuses);
        assertEquals(2, database.queryForObject("SELECT COUNT(*) FROM sale", Integer.class));
    }


    @Test
    void filtersSalesByExactCategory() throws Exception {
        assertEquals(201, upload(CSV).statusCode());

        var accessories = get("/api/v1/sales?category=Accessories", true);
        assertEquals(200, accessories.statusCode());
        assertTrue(accessories.body().contains("\"category\":\"Accessories\""),
                accessories.body());
        assertFalse(accessories.body().contains("\"category\":\"Displays\""),
                accessories.body());

        var missing = get("/api/v1/sales?category=Missing", true);
        assertEquals(200, missing.statusCode());
        assertEquals("[]", missing.body());
    }

    @Test
    void skuFilterCombinesWithOtherFiltersBeforeBothPaginationModes() throws Exception {
        String header = "sold_at,sku,category,quantity,unit_price\n";
        String sku = "Café+O'Neil";
        assertEquals(201, upload(header
                + "2026-09-01," + sku + ",Accessories,1,1.00\n"
                + "2026-09-01,Other,Accessories,9,1.00\n"
                + "2026-09-01," + sku + ",Accessories,2,1.00\n"
                + "2026-09-01," + sku + ",Displays,3,1.00\n"
                + "2026-09-02," + sku + ",Accessories,4,1.00\n").statusCode());
        var importId = database.queryForObject("SELECT id FROM import_batch", java.util.UUID.class);
        assertEquals(201, upload(header + "2026-09-01," + sku + ",Accessories,5,1.00\n").statusCode());
        long firstId = database.queryForObject(
                "SELECT id FROM sale WHERE import_id = ? AND sku = ? AND quantity = 1",
                Long.class, importId, sku);
        String query = "/api/v1/sales?from=2026-09-01&to=2026-09-01&category=Accessories"
                + "&sku=" + java.net.URLEncoder.encode(" " + sku + " ", StandardCharsets.UTF_8)
                + "&importId=" + importId + "&size=1";
        var first = get(query, true);
        assertEquals(200, first.statusCode());
        assertTrue(first.body().contains("\"id\":" + firstId + ","), first.body());
        var second = get(query + "&page=1", true);
        assertEquals(200, second.statusCode());
        assertTrue(second.body().contains("\"quantity\":2,"), second.body());
        var cursor = get(query + "&afterSoldAt=2026-09-01&afterId=" + firstId, true);
        assertEquals(200, cursor.statusCode());
        assertEquals(second.body(), cursor.body());
        var end = get(query + "&page=2", true);
        assertEquals(200, end.statusCode());
        assertEquals("[]", end.body());
    }

    @Test
    void skuFilterRequiresAnExactCaseSensitiveLabel() throws Exception {
        assertEquals(201, upload(CSV).statusCode());
        for (String unmatched : java.util.List.of("a", "AA", "Missing")) {
            var response = get("/api/v1/sales?sku=" + unmatched, true);
            assertEquals(200, response.statusCode());
            assertEquals("[]", response.body());
        }
        for (String invalid : java.util.List.of("%20", "x".repeat(81), "A%09B")) {
            assertEquals(400, get("/api/v1/sales?sku=" + invalid, true).statusCode());
        }
    }

    @Test
    void filtersSalesByImportWithoutMixingOverlappingUploads() throws Exception {
        var importId = uploadOverlappingBatches();
        var otherImportId = database.queryForObject(
                "SELECT import_id FROM sale WHERE sku = 'C'", java.util.UUID.class);

        var all = get("/api/v1/sales?importId=" + importId, true);
        assertEquals(200, all.statusCode());
        assertTrue(all.body().contains("\"sku\":\"A\""), all.body());
        assertTrue(all.body().contains("\"sku\":\"B\""), all.body());
        assertFalse(all.body().contains("\"sku\":\"C\""), all.body());
        assertFalse(all.body().contains(otherImportId.toString()), all.body());

        var filtered = get("/api/v1/sales?importId=" + importId
                + "&category=Accessories&from=2026-09-01&to=2026-09-01", true);
        assertEquals(200, filtered.statusCode());
        assertTrue(filtered.body().contains("\"sku\":\"A\""), filtered.body());
        assertFalse(filtered.body().contains("\"sku\":\"B\""), filtered.body());
        assertFalse(filtered.body().contains(otherImportId.toString()), filtered.body());

        assertEquals(401, get("/api/v1/sales?importId=" + importId, false).statusCode());
        assertEquals(400, get("/api/v1/sales?importId=not-a-uuid", true).statusCode());
        var missing = get("/api/v1/sales?importId=00000000-0000-0000-0000-000000000000", true);
        assertEquals(200, missing.statusCode());
        assertEquals("[]", missing.body());
    }

    @Test
    void importScopedSalesSupportOffsetAndCursorPagination() throws Exception {
        var importId = uploadOverlappingBatches();
        long firstId = database.queryForObject(
                "SELECT id FROM sale WHERE import_id = ? AND sku = 'A'", Long.class, importId);
        var first = get("/api/v1/sales?importId=" + importId + "&size=1", true);
        assertEquals(200, first.statusCode());
        assertTrue(first.body().contains("\"id\":" + firstId + ","), first.body());

        var offset = get("/api/v1/sales?importId=" + importId + "&size=1&page=1", true);
        assertEquals(200, offset.statusCode());
        assertTrue(offset.body().contains("\"sku\":\"B\""), offset.body());
        var cursor = get("/api/v1/sales?importId=" + importId
                + "&size=1&afterSoldAt=2026-09-01&afterId=" + firstId, true);
        assertEquals(200, cursor.statusCode());
        assertEquals(offset.body(), cursor.body());

        var combined = get("/api/v1/sales?importId=" + importId
                + "&category=Displays&size=1&afterSoldAt=2026-09-01&afterId=" + firstId, true);
        assertEquals(200, combined.statusCode());
        assertEquals(cursor.body(), combined.body());
    }

    @Test
    void scopesEveryAnalyticsAggregateToOneImport() throws Exception {
        var importId = uploadOverlappingBatches();
        String scope = "?importId=" + importId;
        var expected = java.util.Map.of(
                "summary", "{\"rows\":2,\"units\":3,\"revenue\":298.80,\"currency\":\"EUR\"}",
                "daily", "[{\"date\":\"2026-09-01\",\"rows\":1,\"units\":2,\"revenue\":99.80},"
                        + "{\"date\":\"2026-09-02\",\"rows\":1,\"units\":1,\"revenue\":199.00}]",
                "categories", "[{\"category\":\"Displays\",\"units\":1,\"revenue\":199.00},"
                        + "{\"category\":\"Accessories\",\"units\":2,\"revenue\":99.80}]",
                "products", "[{\"sku\":\"B\",\"rows\":1,\"units\":1,\"revenue\":199.00},"
                        + "{\"sku\":\"A\",\"rows\":1,\"units\":2,\"revenue\":99.80}]");
        for (var entry : expected.entrySet()) {
            var response = get("/api/v1/analytics/" + entry.getKey() + scope, true);
            assertEquals(200, response.statusCode(), response.body());
            assertEquals(entry.getValue(), response.body());
        }
        var unfiltered = get("/api/v1/analytics/summary", true);
        assertEquals(200, unfiltered.statusCode());
        assertEquals("{\"rows\":4,\"units\":9,\"revenue\":363.80,\"currency\":\"EUR\"}",
                unfiltered.body());
    }

    @Test
    void combinesAnalyticsImportScopeWithDatesCategoriesAndRankingLimit() throws Exception {
        uploadOverlappingBatches();
        var secondId = database.queryForObject(
                "SELECT import_id FROM sale WHERE sku = 'C'", java.util.UUID.class);
        String scope = "?importId=" + secondId;
        // Filtering must happen before aggregation and before the top-one limit:
        // the global leader B belongs to the other upload.
        var products = get("/api/v1/analytics/products" + scope + "&limit=1", true);
        assertEquals(200, products.statusCode());
        assertEquals("[{\"sku\":\"A\",\"rows\":1,\"units\":5,\"revenue\":50.00}]", products.body());
        for (String route : java.util.List.of("daily", "products")) {
            var filtered = get("/api/v1/analytics/" + route + scope
                    + "&from=2026-09-02&to=2026-09-02&category=Displays", true);
            assertEquals(200, filtered.statusCode());
            assertTrue(filtered.body().contains("\"revenue\":15.00"), filtered.body());
            var outsideCategory = get("/api/v1/analytics/" + route + scope
                    + "&from=2026-09-02&to=2026-09-02&category=Accessories", true);
            assertEquals(200, outsideCategory.statusCode());
            assertEquals("[]", outsideCategory.body());
        }
        var summary = get("/api/v1/analytics/summary" + scope
                + "&from=2026-09-02&to=2026-09-02", true);
        assertEquals(200, summary.statusCode());
        assertEquals("{\"rows\":1,\"units\":1,\"revenue\":15.00,\"currency\":\"EUR\"}", summary.body());
        var categories = get("/api/v1/analytics/categories" + scope
                + "&from=2026-09-02&to=2026-09-02", true);
        assertEquals(200, categories.statusCode());
        assertEquals("[{\"category\":\"Displays\",\"units\":1,\"revenue\":15.00}]", categories.body());
    }

    @Test
    void handlesMissingInvalidAndUnauthenticatedAnalyticsImportScopes() throws Exception {
        uploadOverlappingBatches();
        for (String route : java.util.List.of("summary", "daily", "categories", "products")) {
            String path = "/api/v1/analytics/" + route;
            var missing = get(path + "?importId=00000000-0000-0000-0000-000000000000", true);
            assertEquals(200, missing.statusCode());
            if (route.equals("summary")) {
                assertEquals("{\"rows\":0,\"units\":0,\"revenue\":0,\"currency\":\"EUR\"}", missing.body());
            } else {
                assertEquals("[]", missing.body());
            }
            assertEquals(400, get(path + "?importId=not-a-uuid", true).statusCode());
            assertEquals(401, get(path + "?importId=00000000-0000-0000-0000-000000000000", false).statusCode());
        }
    }

    @Test
    void summaryFiltersByExactCategoryAndTrimsSurroundingWhitespace() throws Exception {
        uploadOverlappingBatches();
        for (String category : java.util.List.of("Accessories", "%20Accessories%20")) {
            var response = get("/api/v1/analytics/summary?category=" + category, true);
            assertEquals(200, response.statusCode());
            assertEquals("{\"rows\":2,\"units\":7,\"revenue\":149.80,\"currency\":\"EUR\"}",
                    response.body());
        }
        for (String category : java.util.List.of("accessories", "Missing",
                "Accessories%27%20OR%201%3D1--")) {
            var response = get("/api/v1/analytics/summary?category=" + category, true);
            assertEquals(200, response.statusCode());
            assertEquals("{\"rows\":0,\"units\":0,\"revenue\":0,\"currency\":\"EUR\"}", response.body());
        }
        assertEquals(4, database.queryForObject("SELECT COUNT(*) FROM sale", Integer.class));
    }

    @Test
    void summaryCombinesCategoryWithImportAndInclusiveDateBounds() throws Exception {
        var importId = uploadOverlappingBatches();
        String query = "/api/v1/analytics/summary?category=Accessories&importId=" + importId;
        var selected = get(query + "&from=2026-09-01&to=2026-09-01", true);
        assertEquals(200, selected.statusCode());
        assertEquals("{\"rows\":1,\"units\":2,\"revenue\":99.80,\"currency\":\"EUR\"}", selected.body());
        var excluded = get(query + "&from=2026-09-02&to=2026-09-02", true);
        assertEquals(200, excluded.statusCode());
        assertEquals("{\"rows\":0,\"units\":0,\"revenue\":0,\"currency\":\"EUR\"}", excluded.body());
        var unfiltered = get("/api/v1/analytics/summary", true);
        assertEquals(200, unfiltered.statusCode());
        assertEquals("{\"rows\":4,\"units\":9,\"revenue\":363.80,\"currency\":\"EUR\"}", unfiltered.body());
    }

    @Test
    void summaryCategoryValidationAndAuthenticationMatchOtherAnalytics() throws Exception {
        for (String category : java.util.List.of("%20", "x".repeat(81), "Access%0Aories")) {
            var invalid = get("/api/v1/analytics/summary?category=" + category, true);
            assertEquals(400, invalid.statusCode());
            assertTrue(invalid.body().contains("category must be 1–80 characters without control characters."),
                    invalid.body());
        }
        assertEquals(401, get("/api/v1/analytics/summary?category=Accessories", false).statusCode());
    }

    private java.util.UUID uploadOverlappingBatches() throws Exception {
        assertEquals(201, upload(CSV).statusCode());
        assertEquals(201, upload("sold_at,sku,category,quantity,unit_price\n"
                + "2026-09-01,A,Accessories,5,10.00\n"
                + "2026-09-02,C,Displays,1,15.00\n").statusCode());
        return database.queryForObject("SELECT import_id FROM sale WHERE sku = 'B'", java.util.UUID.class);
    }

    @Test
    void cursorPaginationStaysStableWhenEarlierSalesArrive() throws Exception {
        assertEquals(201, upload(CSV).statusCode());

        var first = get("/api/v1/sales?size=1", true);
        assertEquals(200, first.statusCode());
        assertTrue(first.body().contains("\"sku\":\"A\""), first.body());
        long firstId = database.queryForObject(
                "SELECT id FROM sale WHERE sku = 'A'", Long.class);

        String earlierCsv = "sold_at,sku,category,quantity,unit_price\n"
                + "2026-08-31,EARLIER,Accessories,1,5.00\n";
        assertEquals(201, upload(earlierCsv).statusCode());

        var shiftedOffset = get("/api/v1/sales?page=1&size=1", true);
        assertTrue(shiftedOffset.body().contains("\"sku\":\"A\""),
                shiftedOffset.body());

        var stableCursor = get("/api/v1/sales?size=1"
                + "&afterSoldAt=2026-09-01&afterId=" + firstId, true);
        assertEquals(200, stableCursor.statusCode());
        assertTrue(stableCursor.body().contains("\"sku\":\"B\""),
                stableCursor.body());
        assertFalse(stableCursor.body().contains("\"sku\":\"A\""),
                stableCursor.body());
        assertFalse(stableCursor.body().contains("\"sku\":\"EARLIER\""),
                stableCursor.body());
    }

    @Test
    void validatesCursorParameters() throws Exception {
        assertEquals(400, get("/api/v1/sales?afterId=1", true).statusCode());
        assertEquals(400, get(
                "/api/v1/sales?afterSoldAt=2026-09-01", true).statusCode());
        assertEquals(400, get(
                "/api/v1/sales?afterSoldAt=2026-09-01&afterId=0", true).statusCode());
        assertEquals(400, get(
                "/api/v1/sales?afterSoldAt=2026-09-01&afterId=1&page=1", true)
                .statusCode());
        assertEquals(400, get(
                "/api/v1/sales?from=2026-09-02&afterSoldAt=2026-09-01&afterId=1",
                true).statusCode());
    }

    @Test
    void validatesDateBoundsForSalesAndEveryAnalyticsRoute() throws Exception {
        assertEquals(201, upload(CSV).statusCode());
        for (String route : java.util.List.of("/api/v1/sales", "/api/v1/analytics/summary",
                "/api/v1/analytics/daily", "/api/v1/analytics/categories", "/api/v1/analytics/products")) {
            for (String date : java.util.List.of("0000-01-01", "-0001-01-01",
                    "%2B10000-01-01", "%2B999999999-01-01")) {
                // Equal endpoints isolate year validation from reversed-range checks.
                var invalid = get(route + "?from=" + date + "&to=" + date, true);
                assertEquals(400, invalid.statusCode(), route + ": " + invalid.body());
                assertTrue(invalid.body().contains("0001-01-01 and 9999-12-31"), invalid.body());
            }
            assertEquals(400, get(route + "?to=%2B999999999-01-01", true).statusCode());
            assertEquals(400, get(route + "?from=0000-01-01", true).statusCode());
            // The inclusive endpoints remain valid, and defaults still include modern sales.
            assertEquals(200, get(route + "?from=0001-01-01&to=9999-12-31", true).statusCode());
        }
    }

    @Test
    void protectsApiAndValidatesQueries() throws Exception {
        assertEquals(401, get("/api/v1/sales", false).statusCode());
        assertEquals(400, get("/api/v1/sales?size=101", true).statusCode());
        assertEquals(400, get("/api/v1/sales?category=%20", true).statusCode());
        assertEquals(400, get("/api/v1/sales?category=" + "x".repeat(81), true).statusCode());
        assertEquals(400, get("/api/v1/analytics/summary?from=2026-09-03&to=2026-09-01", true).statusCode());
        assertEquals(200, get("/actuator/health", false).statusCode());
    }

    @Test
    void unauthorizedMultipartUploadsCannotChangePersistedSalesOrImportHistory() throws Exception {
        assertEquals(201, upload(CSV).statusCode());
        String freshCsv = CSV.replace("Accessories", "Unauthorized");
        // Include absent, empty, short, same-length wrong, prefix and suffix keys.
        String[] invalidKeys = {null, "", "wrong", "x".repeat(KEY.length()),
                KEY + "suffix", "prefix" + KEY};
        for (String suppliedKey : invalidKeys) {
            var response = upload(freshCsv, suppliedKey);
            assertEquals(401, response.statusCode(), response.body());
            assertTrue(response.headers().firstValue("Content-Type").orElse("")
                    .startsWith("application/problem+json"));
            var problem = new tools.jackson.databind.ObjectMapper().readTree(response.body());
            assertEquals(401, problem.path("status").asInt());
            assertEquals("Unauthorized", problem.path("title").asText());
            assertFalse(response.body().contains(KEY), "Responses must not expose the expected key");
            assertEquals(1, database.queryForObject("SELECT COUNT(*) FROM import_batch", Integer.class));
            assertEquals(2, database.queryForObject("SELECT COUNT(*) FROM sale", Integer.class));
            assertEquals(new BigDecimal("298.80"), database.queryForObject(
                    "SELECT SUM(quantity * unit_price) FROM sale", BigDecimal.class));
        }
        // Authentication failures must not reserve the CSV hash or poison retries.
        assertEquals(201, upload(freshCsv).statusCode());
        assertEquals(2, database.queryForObject("SELECT COUNT(*) FROM import_batch", Integer.class));
        assertEquals(4, database.queryForObject("SELECT COUNT(*) FROM sale", Integer.class));
    }

    @Test
    void wrongApiKeysCannotReadSalesAnalyticsOrImportHistory() throws Exception {
        assertEquals(201, upload(CSV).statusCode());
        for (String path : java.util.List.of("/api/v1/sales", "/api/v1/imports",
                "/api/v1/analytics/summary", "/api/v1/analytics/daily",
                "/api/v1/analytics/categories", "/api/v1/analytics/products")) {
            var response = client.send(HttpRequest.newBuilder(uri(path))
                    .header("X-API-Key", "x".repeat(KEY.length())).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(401, response.statusCode(), path);
            assertFalse(response.body().contains("Accessories"), response.body());
            assertFalse(response.body().contains(KEY), response.body());
        }
        assertEquals(200, get("/actuator/health", false).statusCode());
    }

    @Test
    void quotedBomCsvRoundTripsThroughPersistenceFiltersAndAnalytics() throws Exception {
        String sku = "Café, \"Large\"+";
        String category = "Gear, \"Premium\" & +";
        String csv = "\uFEFFsold_at,sku,category,quantity,unit_price\r\n"
                + "\"2026-09-01\",\" Café, \"\"Large\"\"+ \",\" Gear, \"\"Premium\"\" & + \",2,12.50\r\n";
        var imported = upload(csv);
        assertEquals(201, imported.statusCode(), imported.body());
        var mapper = new tools.jackson.databind.ObjectMapper();
        String importId = mapper.readTree(imported.body()).path("id").asText();
        assertEquals(sku, database.queryForObject("SELECT sku FROM sale", String.class));
        assertEquals(category, database.queryForObject("SELECT category FROM sale", String.class));
        String scope = "importId=" + importId + "&category="
                + java.net.URLEncoder.encode(category, StandardCharsets.UTF_8);
        var sales = get("/api/v1/sales?" + scope + "&sku="
                + java.net.URLEncoder.encode(sku, StandardCharsets.UTF_8), true);
        assertEquals(200, sales.statusCode(), sales.body());
        var rows = mapper.readTree(sales.body());
        assertEquals(1, rows.size());
        assertEquals(sku, rows.get(0).path("sku").asText());
        assertEquals(category, rows.get(0).path("category").asText());
        assertEquals("2026-09-01", rows.get(0).path("soldAt").asText());
        var summary = get("/api/v1/analytics/summary?" + scope, true);
        assertEquals(200, summary.statusCode(), summary.body());
        var totals = mapper.readTree(summary.body());
        assertEquals(1, totals.path("rows").asInt());
        assertEquals(2, totals.path("units").asInt());
        assertEquals(0, new BigDecimal("25.00").compareTo(totals.path("revenue").decimalValue()));
        var products = get("/api/v1/analytics/products?" + scope, true);
        assertEquals(200, products.statusCode(), products.body());
        assertEquals(sku, mapper.readTree(products.body()).get(0).path("sku").asText());
        assertEquals(409, upload(csv).statusCode());
        assertEquals(1, database.queryForObject("SELECT COUNT(*) FROM sale", Integer.class));
    }

    @Test
    void quotedMultilineLabelRejectionPreservesExistingImport() throws Exception {
        assertEquals(201, upload(CSV).statusCode());
        String invalid = "sold_at,sku,category,quantity,unit_price\r\n"
                + "2026-09-03,valid,Accessories,1,10.00\r\n"
                + "2026-09-04,\"two\r\nlines\",Accessories,1,10.00\r\n";
        var rejected = upload(invalid);
        assertEquals(400, rejected.statusCode(), rejected.body());
        assertEquals(1, database.queryForObject("SELECT COUNT(*) FROM import_batch", Integer.class));
        assertEquals(2, database.queryForObject("SELECT COUNT(*) FROM sale", Integer.class));
        assertEquals(new BigDecimal("298.80"), database.queryForObject(
                "SELECT SUM(quantity * unit_price) FROM sale", BigDecimal.class));
        assertEquals(409, upload(CSV).statusCode());
        assertEquals(201, upload(invalid.replace("two\r\nlines", "two lines")).statusCode());
        assertEquals(4, database.queryForObject("SELECT COUNT(*) FROM sale", Integer.class));
    }

    private int uploadUnchecked(String csv) {
        try {
            return upload(csv).statusCode();
        } catch (Exception exception) {
            throw new RuntimeException(exception);
        }
    }

    private HttpResponse<String> upload(String csv) throws Exception {
        return upload(csv, KEY);
    }

    private HttpResponse<String> upload(String csv, String suppliedKey) throws Exception {
        String boundary = "DataDockTestBoundary";
        String body = "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"file\"; filename=\"sales.csv\"\r\n"
                + "Content-Type: text/csv\r\n\r\n" + csv + "\r\n--" + boundary + "--\r\n";
        var request = HttpRequest.newBuilder(uri("/api/v1/imports"))
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (suppliedKey != null) request.header("X-API-Key", suppliedKey);
        return client.send(request.build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(String path, boolean authenticated) throws Exception {
        var request = HttpRequest.newBuilder(uri(path));
        if (authenticated) request.header("X-API-Key", KEY);
        return client.send(request.GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private URI uri(String path) {
        return URI.create("http://localhost:" + port + path);
    }
}
