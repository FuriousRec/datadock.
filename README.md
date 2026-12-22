# DataDock

**A Java API that turns bounded CSV uploads into queryable sales data.**

DataDock validates an entire upload, imports it in a PostgreSQL transaction, and exposes
paginated sales and date-filtered revenue summaries. It is a backend portfolio project,
with Docker packaging, automated test workflows, and an Azure Container Apps deployment template.

**Status:** [CI passed](https://github.com/FuriousRec/datadock./actions/runs/34278137123): Maven build, unit and PostgreSQL integration tests,
Docker image build, Docker Compose startup, sample API smoke test, and Bicep compilation.
The packaged API verified **3 rows, 6 units, EUR 357.30** and duplicate rejection.
Azure resources have **not** been provisioned or deployed.
See [validation evidence](docs/validation.md).

## Features

- Strict UTF-8 CSV parsing, including quoted commas, escaped quotes, BOM and CRLF.
- Limits of 2 MiB and 10,000 sales per upload.
- Record-level validation; invalid files do not create partial imports.
- Database-enforced deduplication of byte-identical uploads, including concurrent requests.
- Authenticated import history and provenance lookup linking each sale's import ID to its hash, row count and timestamp.
- Exact decimal prices and EUR revenue calculations.
- SQL-backed totals, category, daily trend and top-product aggregation, stable keyset or offset pagination, and exact category filtering.
- API-key authentication with constant-time comparison and environment-provided secrets.
- Flyway schema migrations, health probes and structured operational log messages.
- Non-root container, local PostgreSQL Compose stack, GitHub Actions verification.
- Azure infrastructure template and manual OIDC deployment workflow.

## Architecture

```mermaid
flowchart TD
  C["API client"] --> A["Spring Boot API"]
  A --> V["CSV validation"]
  V --> T["Transactional import"]
  T --> P["PostgreSQL"]
  A --> Q["Read and aggregate queries"]
  Q --> P
```

The domain parser has no framework dependencies. Controllers handle HTTP, the service owns
transactions and parameterized SQL, and PostgreSQL enforces uniqueness and numeric constraints.
See [design decisions](docs/design.md) for failure modes and trade-offs.

## Run locally

Requires Docker with Docker Compose. Copy the demo configuration:

```bash
cp .env.example .env
docker compose up --build
```

PowerShell users can use `Copy-Item .env.example .env`. The API binds only to localhost;
the database is not exposed on a host port. The first build needs internet access.
The example credentials are deliberately for local use only.

Use the same API key from your local `.env` when calling the API:

```bash
export APP_API_KEY='local-demo-only-replace-with-random-32-character-key'
curl --fail -H "X-API-Key: $APP_API_KEY" \
  -F file=@examples/sales.csv http://localhost:8080/api/v1/imports
curl --fail -H "X-API-Key: $APP_API_KEY" \
  'http://localhost:8080/api/v1/analytics/summary?from=2026-09-01&to=2026-09-30'
```

Expected summary for the sample CSV: **3 rows, 6 units, EUR 357.30**.
Uploading the exact same bytes again returns **409 Conflict** and adds no rows.
Use `curl.exe` in Windows PowerShell if `curl` resolves to a PowerShell alias.

## API

Every `/api/v1/*` endpoint requires `X-API-Key`. Date filters are inclusive ISO
dates from `0001-01-01` through `9999-12-31`, matching the CSV contract. Out-of-range
years and reversed ranges return `400` before querying the database.

| Method | Route | Purpose |
|---|---|---|
| POST | /api/v1/imports | Multipart upload using the field `file`; returns import UUID, row count and SHA-256 |
| GET | /api/v1/imports | Newest-first import history with `size` and optional `beforeCreatedAt` + `beforeId` cursor |
| GET | /api/v1/imports/{id} | Resolve an import UUID to its row count, SHA-256 and creation timestamp |
| GET | /api/v1/sales | `from`, `to`, optional exact `category`, exact `sku` and `importId`, `page`/`size`, or stable `afterSoldAt` + `afterId` cursor |
| GET | /api/v1/analytics/summary | Row count, total units and EUR revenue for `from` / `to`, optionally filtered by exact `category` |
| GET | /api/v1/analytics/daily | Chronological daily rows, units and EUR revenue for `from` / `to`, optionally filtered by exact `category` |
| GET | /api/v1/analytics/products | Top SKUs by exact EUR revenue for `from` / `to`, with optional exact `category` and bounded `limit` |
| GET | /api/v1/analytics/categories | Revenue and units grouped by category |
| GET | /actuator/health | Public health status, with details hidden |
| GET | /actuator/health/readiness | Readiness includes database connectivity |


Offset pagination remains available for simple browsing. For stable traversal while imports
continue, send the last row's `soldAt` and `id` as `afterSoldAt` and `afterId`.
Cursor fields must be supplied together; cursor requests use `page=0`.

To inspect rows behind a product ranking, pass its SKU to `/api/v1/sales?sku=KB-100`.
The match is exact and case-sensitive after trimming surrounding whitespace.
SKU filters must contain 1–80 characters with no control characters. They combine
with date, category and import filters before either pagination mode applies.

To audit one upload, use `/api/v1/sales?importId=<UUID>` with the ID returned
by `POST /api/v1/imports` or import history. The filter combines with dates,
category and either pagination mode. A valid UUID with no matching rows returns
`200` with `[]`; malformed UUIDs return `400`. Import metadata remains available
through `/api/v1/imports/{id}`.

All four analytics endpoints also accept `importId=<UUID>`, for example
`/api/v1/analytics/summary?importId=<UUID>`. This limits aggregation to the
selected upload and combines with date filters, exact category filters where
supported, and the product ranking limit. Omit it to aggregate all imports.
Unknown UUIDs return zero summary totals or empty grouped lists; malformed UUIDs
return `400`. This lets you reconcile each upload's revenue without downloading
its raw sales.

Summary totals support the same optional exact category filter as daily and
product analytics, for example `/api/v1/analytics/summary?category=Accessories`.
It is case-sensitive, trims surrounding whitespace and combines with `from`,
`to` and `importId`. Omit it for totals across all categories; no matches return
zero rows, units and EUR revenue. Blank categories, labels longer than 80
characters and internal control characters return `400`.

Errors use Problem Details responses: 400 invalid input, 401 missing/incorrect key,
409 duplicate file, 413 upload too large. Unexpected internal failures return 500
without application exception details. See [OpenAPI](docs/openapi.json).

## CSV contract

Exact header: `sold_at,sku,category,quantity,unit_price`.

| Column | Rule |
|---|---|
| sold_at | Valid YYYY-MM-DD, year 0001–9999 |
| sku | 1–80 characters after stripping surrounding whitespace; no control characters |
| category | Same label rules as SKU |
| quantity | Integer 1–10000 |
| unit_price | EUR, 0–999999.99, at most two decimal places; no exponent notation |

The importer accepts free-of-charge items. It rejects empty files, header-only files,
blank records, malformed UTF-8, NULs, malformed quoting and inconsistent column counts.
Quoting is parsed across record separators, but multiline SKU/category values are rejected
by label validation. Prices use a decimal dot. All data is assumed to be EUR.

Dates use the ISO proleptic Gregorian calendar throughout CSV parsing, JDBC and
PostgreSQL. Valid dates such as `1582-10-10` retain their exact value during
imports, date filtering, analytics and cursor pagination. The service binds and
reads `LocalDate` directly instead of converting through the legacy
`java.sql.Date` calendar. This prevents future date shifts; it does not repair
values already stored by older versions.

Deduplication is **file-byte based**, not business-event based. A reformatted file or
overlapping exports can double-count sales. Each row is treated as a separate sale;
duplicate rows inside one file are allowed. This limitation is intentional and documented.

## Test

With Java 17 and Maven 3.9+, unit checks run without Docker:

```bash
mvn test
```

Full verification requires Docker and uses a real PostgreSQL Testcontainer:

```bash
mvn verify
```

It covers HTTP authentication, CSV import history and provenance lookup, date/category filtering,
daily analytics ordering and category filtering, deterministic product ranking and category filtering, invalid input, duplicate uploads, and simultaneous
identical uploads. A database-only rejection on row 501 verifies rollback across
JDBC batches, preservation of earlier imports, safe error responses, and exact-file
retry after failure. CI runs verification before building the image.

The same 33 domain checks can also run without Maven or downloaded dependencies:

```bash
sh scripts/test-core.sh
```

See [validation status](docs/validation.md) for the checks actually executed.

## Azure

See the [deployment runbook](docs/azure.md). The supplied Bicep template configures a
container app, managed identity for image pulls, health probes, and logging. PostgreSQL
and the registry are provisioned separately. The workflow is manual and must pass
`mvn verify` before updating the app.

Cloud resources may incur charges, including PostgreSQL and logs when the API scales to zero.
Nothing in this repository automatically creates resources on push.

## Development

- [Design and trade-offs](docs/design.md)
- [Deployment runbook](docs/azure.md)
- [Interview preparation](docs/interview.md)
- [Validation evidence](docs/validation.md)

Stop local services with `docker compose down`. The named volume retains data.
For a deliberate local reset only, `docker compose down -v` deletes that volume.

## License

[MIT](LICENSE).
