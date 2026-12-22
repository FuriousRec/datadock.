package io.github.furiousrec.datadock.api;

import io.github.furiousrec.datadock.domain.InvalidCsvException;
import io.github.furiousrec.datadock.domain.SalesCsv;
import io.github.furiousrec.datadock.service.SalesService;
import io.github.furiousrec.datadock.service.SalesService.*;
import java.io.IOException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.UUID;
import java.util.List;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/v1")
public class SalesController {
    private final SalesService sales;

    public SalesController(SalesService sales) {
        this.sales = sales;
    }

    @PostMapping(value = "/imports", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    public ImportResult upload(@RequestParam("file") MultipartFile file) throws IOException {
        if (file.getSize() > SalesCsv.MAX_BYTES) throw new InvalidCsvException("Maximum CSV size is 2 MiB.");
        return sales.importCsv(file.getBytes());
    }

    @GetMapping("/imports")
    public List<ImportView> imports(
            @RequestParam(required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME)
            OffsetDateTime beforeCreatedAt,
            @RequestParam(required = false) UUID beforeId,
            @RequestParam(defaultValue = "50") int size) {
        return sales.imports(beforeCreatedAt, beforeId, size);
    }

    @GetMapping("/imports/{id}")
    public ImportView importById(@PathVariable UUID id) {
        return sales.importById(id);
    }

    @GetMapping("/sales")
    public List<SaleView> list(@RequestParam(defaultValue = "0001-01-01") @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(defaultValue = "9999-12-31") @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) String category,
            @RequestParam(required = false) String sku,
            @RequestParam(required = false) UUID importId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate afterSoldAt,
            @RequestParam(required = false) Long afterId,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "50") int size) {
        return sales.sales(from, to, category, sku, importId, afterSoldAt, afterId, page, size);
    }

    @GetMapping("/analytics/summary")
    public Summary summary(@RequestParam(defaultValue = "0001-01-01") @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(defaultValue = "9999-12-31") @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) String category,
            @RequestParam(required = false) UUID importId) {
        return sales.summary(from, to, category, importId);
    }

    @GetMapping("/analytics/daily")
    public List<DailySummary> daily(
            @RequestParam(defaultValue = "0001-01-01")
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(defaultValue = "9999-12-31")
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) String category,
            @RequestParam(required = false) UUID importId) {
        return sales.daily(from, to, category, importId);
    }

    @GetMapping("/analytics/categories")
    public List<CategorySummary> categories(@RequestParam(defaultValue = "0001-01-01") @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(defaultValue = "9999-12-31") @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) UUID importId) {
        return sales.categories(from, to, importId);
    }

    @GetMapping("/analytics/products")
    public List<ProductSummary> products(
            @RequestParam(defaultValue = "0001-01-01")
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(defaultValue = "9999-12-31")
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) String category,
            @RequestParam(required = false) UUID importId,
            @RequestParam(defaultValue = "10") int limit) {
        return sales.products(from, to, category, importId, limit);
    }
}
