# SQL Enhancer Engine - Quick Start Guide

> The enhancer is now an optional external plugin. Install its shaded JAR in `ojp-libs`,
> then explicitly enable it. Docker builds include the JAR; standalone deployments may omit it.
> Explicit enablement without the JAR fails startup. See the [plugin guide](PLUGIN_DEVELOPER_GUIDE.md)
> for configuration, actual interception coverage, and limitations.
> SQL validation passes unsupported syntax through by default; set
> `ojp.sql.enhancer.failOnValidationError=true` to reject it explicitly.
> **⚠️ EXPERIMENTAL FEATURE - NOT RECOMMENDED FOR PRODUCTION**
>
> **Status:** ❌ Experimental / Not Production Ready
>
> The SQL Enhancer with Apache Calcite is **EXPERIMENTAL** and **NOT YET SUPPORTED** for production use.
>
> - **Default**: Disabled by default (opt-in only)
> - **Known Issues**: Substantial type system incompatibilities with PostgreSQL, MySQL, Oracle, SQL Server, and other traditional JDBC databases
> - **Recommendation**: **Do NOT enable in production environments**
>
> Apache Calcite is designed for big data systems (Apache Hive, Drill, Phoenix, Druid, Flink, BigQuery, Elasticsearch, MongoDB) and has significant limitations with traditional relational databases. Early testing revealed critical type mapping issues that prevent reliable query optimization.
>
> **We strongly discourage using this feature in its current state.**

**Version:** 0.4.0-beta

---

## What is the SQL Enhancer Engine?

An **experimental** feature that validates, optimizes, and caches SQL queries using Apache Calcite. While it provides interesting capabilities for SQL parsing and validation, it has known limitations with traditional JDBC databases.

**Intended capabilities** (with known limitations):
- SQL syntax validation before execution
- Query optimization and rewriting for better performance (limited by type system issues)
- Bounded query caching
- ANSI SQL support (designed for all databases, but has compatibility issues)
- Graceful error handling
- Real-time metrics and monitoring

**Known Limitations:**
- Type system mismatches with PostgreSQL, MySQL, Oracle, SQL Server
- Query optimization often fails and falls back to original SQL
- Not suitable for production use with traditional JDBC databases

## Quick Start (For Testing/Development Only)

> **⚠️ WARNING**: The following instructions are for testing and experimental purposes only. Do not use in production.

### Enable the Feature

Set a JVM system property or the corresponding environment variable:

```properties
# Enable SQL enhancer
-Dojp.sql.enhancer.enabled=true
```

Restart OJP server.

### Current Implementation

The plugin accepts `ojp.sql.enhancer.mode`, `dialect`, `targetDialect`, and the other supported
settings described in the plugin guide. Transformations require metadata and are skipped for bound
or existing statements and requests in existing sessions.

## Features

### 1. SQL Validation
- Parses SQL syntax before execution
- Validates query structure
- Catches syntax errors early

### 2. Query Optimization (NEW)
- Constant folding: Simplifies expressions
- Filter reduction: Removes redundant conditions
- Projection optimization: Eliminates unnecessary columns
- Filter and projection merging: Combines operations
- Predicate pushdown: Moves filters closer to data (aggressive)
- Join reordering: Optimizes join sequence (aggressive)

### 3. Caching
- Results cached using original SQL as keys
- Cache behavior depends on the query workload and configured limit.

### 4. Metrics & Monitoring
- The plugin logs invocation, transformation and failure totals at shutdown.

## Performance

Performance of the migrated plugin has not been measured. Benchmark with your own workload before
making any throughput or latency assumptions.

## Usage

Once enabled, the feature works automatically:
1. Queries are validated and parsed
2. Optimization rules are applied (if configured)
3. Results cached for fast repeated queries
4. Errors pass through gracefully

### Optimization Configuration

To enable query optimization (disabled by default):

```text
-Dojp.sql.enhancer.enabled=true
-Dojp.sql.enhancer.mode=OPTIMIZE
```

**Safe optimization rules (default):**
- FILTER_REDUCE
- PROJECT_REDUCE
- FILTER_MERGE
- PROJECT_MERGE
- PROJECT_REMOVE

**Aggressive optimization rules (advanced):**
- FILTER_INTO_JOIN
- JOIN_COMMUTE

## Monitoring

### Check Logs

```
[INFO] SQL Enhancer Engine initialized and enabled with dialect: GENERIC
[DEBUG] Successfully parsed and validated SQL
[INFO] SQL optimized with 5 rules in 42ms. Original length: 120, Optimized length: 85
[DEBUG] Cache hit for SQL: SELECT * FROM users
```

The plugin logs aggregate invocation, transformation and failure counts on shutdown.

## Optimization Examples

### Example 1: Constant Folding
```sql
-- Before
SELECT * FROM users WHERE 1=1 AND status='active'

-- After
SELECT * FROM users WHERE status='active'
```

### Example 2: Projection Elimination
```sql
-- Before
SELECT id, name FROM (SELECT id, name, email FROM users)

-- After
SELECT id, name FROM users
```

### Example 3: Filter Reduction
```sql
-- Before
SELECT * FROM users WHERE id > 5 AND id > 10

-- After
SELECT * FROM users WHERE id > 10
```

## Troubleshooting

### Slow First Queries

The first eligible query may load metadata and initialize the optimizer. Cached queries may have
different costs; measure them rather than assuming a latency bound.

### Feature Not Working

Check the JVM property and install the plugin JAR:
```properties
ojp.sql.enhancer.enabled=true  # Must be true
```

### Optimization Not Applying

Set `ojp.sql.enhancer.mode=OPTIMIZE`. Queries with existing sessions, bindings or statement IDs
are not rewritten, and unavailable metadata can cause fallback to original SQL.

## Disable Feature

```properties
ojp.sql.enhancer.enabled=false
```

## Testing

```bash
./mvnw -pl ojp-plugin-sql-enhancer -am test -Dtest=SqlEnhancerEngineTest -Dsurefire.failIfNoSpecifiedTests=false
```

## Future Enhancements

**Per-Datasource Configuration:** Will be added in future update.

## Documentation

- **Technical Analysis:** `/documents/analysis/sql_enhancer/SQL_ENHANCER_ENGINE_ANALYSIS.md` (comprehensive technical details)
- **GitHub:** https://github.com/Open-J-Proxy/ojp
- **Discord:** https://discord.gg/J5DdHpaUzu

---

**License:** Apache 2.0  
**Maintained By:** Open-J-Proxy Team
