# Design decisions

## Bounded synchronous ingestion

Files are capped at 2 MiB / 10,000 rows so validation can finish in memory before writing.
This avoids a queue, worker coordination and asynchronous job-state management for the first
version. It is not a design for arbitrarily large files or high upload concurrency.
Multipart parsing can happen before authentication reaches the controller, so the servlet
upload limits are important; add ingress rate limiting before public high-volume use.

A boundary integration regression uploads exactly 10,000 rows with maximum
quantity, price, label lengths and date through HTTP into PostgreSQL. It verifies
all twenty JDBC batches are retained, metadata counts agree, and all four analytics
routes return exactly EUR 99,999,999,000,000.00 for 100,000,000 units. A companion
case sends 10,001 rows and verifies a 400 response preserves existing imports,
sales and duplicate detection. These are correctness checks, not throughput benchmarks.

## Atomicity and concurrent duplicates

An import transaction inserts the batch row and all sales. A unique SHA-256 constraint on
the batch table is the final authority for duplicate detection, not a check-then-insert race.
Two identical simultaneous uploads produce one successful import and one duplicate conflict.
The duplicate exception escapes the transactional service so Spring can roll it back before
the HTTP exception handler returns 409.

A PostgreSQL integration regression also forces a database-only constraint failure
on row 501, after the first 500-row JDBC batch has executed. It verifies that the
failed import leaves neither sales nor an import/hash record, preserves earlier
imports, and accepts an exact-file retry once the database constraint is removed.
The temporary constraint is confined to the disposable test database. The test
also checks that internal constraint and row details do not appear in the HTTP
error response.

SHA-256 hashes the original bytes. This is reproducible, but does not deduplicate different
serializations of the same business data. Production ingestion would normally require a
source-system identifier and an immutable event ID.

## Decimal money and database-side analytics

BigDecimal and NUMERIC avoid binary floating-point rounding. Currency is fixed to EUR;
adding currencies without grouping and conversion rules would make the summary misleading.
Queries aggregate in PostgreSQL instead of loading all records into Java. A date index
supports filtering. Pagination sorts by date then unique ID. Offset pages can shift during concurrent imports,
so the sales endpoint also supports an optional `(soldAt, id)` keyset cursor. The cursor
avoids duplicates and gaps caused by rows inserted before the current position; clients
still need to retain the last returned cursor and restart if their filter changes.

Analytics accept the same optional import UUID as sales browsing. PostgreSQL
applies the bound `import_id = ?` predicate before grouping and ranking, so
uploads with overlapping dates, categories and SKUs remain independently
auditable. The existing `sale(import_id)` index supports this filter; no schema
migration is needed. An unknown UUID is an empty selection, yielding zero
summary totals or empty grouped lists rather than a provenance lookup error.

## Authentication boundary

One shared API key protects a single-tenant portfolio instance. This is not user login,
OAuth, role-based access control or multi-tenancy. There is no browser frontend, session or
cookie authentication. Do not place the key in URLs, browser code, logs or source control.
Use HTTPS in cloud deployments. The health endpoints intentionally disclose only status.

## Cloud responsibilities

Container Apps runs the container. A user-assigned identity pulls the private ACR image.
GitHub deploys through an OIDC federated identity rather than a stored Azure client secret.
The app uses a database password supplied as a Container Apps secret; managed PostgreSQL
identity authentication and Key Vault references are future improvements, not implemented claims.

The Bicep template assumes an existing registry and reachable PostgreSQL server. For a
production deployment, integrate the environment with a VNet and PostgreSQL private access.
The current template does not provision that network. Do not open PostgreSQL to the entire
internet to make the example work.

## Explicit limits

No async worker, S3/Blob storage, UI, tenancy, distributed tracing, benchmark results,
production uptime record, file-retention system or automatic database backup configuration.
Raw uploaded files are not persisted. Import metadata retains hash, ID, count and timestamp.


## Import provenance

Every sale response includes the UUID of its import batch. The authenticated
`GET /api/v1/imports/{id}` endpoint resolves that identifier to the batch row
count, byte-level SHA-256 and database creation timestamp. This makes the API's
lineage information usable without exposing database access. Missing valid UUIDs
return `404`; malformed UUID paths remain client errors.


## Import history pagination

Sales can be scoped to one upload with `GET /api/v1/sales?importId=<UUID>`.
The UUID is bound as a SQL parameter and combines with date/category predicates
before pagination. The existing `sale(import_id)` index supports provenance
lookups without a schema change. Unknown import IDs return an empty filtered
list, consistent with other sales filters; metadata lookup still returns 404.

The authenticated `GET /api/v1/imports` endpoint lists newest batches first.
It uses the compound cursor `(createdAt, id)` instead of an offset so imports
committed between requests do not shift later pages. Both cursor fields are
required together, the page size is capped at 100, and a matching descending
database index keeps the query bounded as the history grows.

A PostgreSQL/HTTP regression seeds imports sharing a microsecond-precision
timestamp and UUIDs on both sides of Java's signed comparison boundary. It
checks exact page membership in PostgreSQL UUID order, inserts a newer import
between requests, verifies the existing cursor finishes without duplicates or
gaps, and confirms a fresh listing sees the new import.


## Daily analytics

The authenticated `GET /api/v1/analytics/daily` endpoint groups rows, units and EUR
revenue by `sold_at` inside an inclusive date range. PostgreSQL performs the grouping
and returns days in ascending order, so clients can render a trend without loading raw
sales or reimplementing monetary aggregation. Days with no sales are omitted rather
than synthesized; a client that needs a continuous calendar can fill those gaps explicitly.
An optional exact category filter uses the same validated, parameterized policy as sales
browsing, so clients can request a category trend without downloading raw sale rows.


## Product ranking

The authenticated `GET /api/v1/analytics/products` endpoint ranks SKUs by exact EUR
revenue inside an inclusive date range. PostgreSQL groups repeated SKU rows and computes
row count, units and revenue without transferring raw sales to the application. The limit
is bounded to 1–100, and equal-revenue products use ascending SKU as a deterministic
tie-breaker so identical data produces stable output. An optional exact category filter
is validated before becoming a bound SQL parameter, so clients can compare leaders within
one product segment without downloading and re-aggregating raw sales.
