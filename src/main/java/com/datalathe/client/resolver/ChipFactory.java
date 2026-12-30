package com.datalathe.client.resolver;

import com.datalathe.client.types.ChipSource;

import java.util.Map;

/**
 * Strategy for classifying tables and building chip creation requests.
 *
 * <p>Implementations tell the {@link ChipResolver} two things:</p>
 * <ul>
 *   <li><b>isPartitioned</b> — whether a table needs a separate chip per partition
 *       value (e.g. monthly snapshots) or a single chip regardless of partition
 *       context (e.g. reference data).</li>
 *   <li><b>buildSource</b> — how to construct the {@link ChipSource} for a given
 *       table and partition value, including the SQL query, source type, and any
 *       partition configuration.</li>
 * </ul>
 *
 * <h3>Example</h3>
 * <pre>{@code
 * Set<String> partitionedTables = Set.of("loan_summary", "loan_payment_history");
 *
 * ChipFactory factory = new ChipFactory() {
 *     @Override
 *     public boolean isPartitioned(String table) {
 *         return partitionedTables.contains(table);
 *     }
 *
 *     @Override
 *     public ChipSource buildSource(String table, String partitionValue) {
 *         String sql = "SELECT * FROM " + table
 *             + " WHERE tenant_id = '42'"
 *             + (partitionValue != null ? " AND month = '" + partitionValue + "'" : "");
 *
 *         return ChipSource.builder()
 *             .sourceType(SourceType.MYSQL)
 *             .databaseName("prod_db")
 *             .tableName(table)
 *             .query(sql)
 *             .partition(partitionValue != null
 *                 ? ChipSource.Partition.builder()
 *                     .partitionBy("month")
 *                     .partitionValues(List.of(partitionValue))
 *                     .build()
 *                 : null)
 *             .build();
 *     }
 * };
 * }</pre>
 */
public interface ChipFactory {

    /**
     * Whether this table needs a chip per partition value (partitioned) or a
     * single chip regardless of partition context (unpartitioned).
     *
     * @param table the table name
     * @return true if the table is partitioned
     */
    boolean isPartitioned(String table);

    /**
     * Builds the chip source for creating a chip for the given table.
     * The returned {@link ChipSource} must have {@code sourceType} set.
     *
     * @param table          the table name
     * @param partitionValue the partition value, or null for unpartitioned tables
     * @return a fully configured ChipSource
     */
    ChipSource buildSource(String table, String partitionValue);

    /**
     * Expected freshness tags for the table's chips, or null/empty when its
     * chips never go stale.
     *
     * <p>When non-empty, the {@link ChipResolver} stamps these tags on every
     * chip it creates for the table (atomically with creation, alongside the
     * tenant tag). On each resolve, an existing chip whose tags are missing
     * an entry or carry a different value is stale: the resolver creates its
     * replacement and deletes the stale chip after that create succeeds.
     * Because new chips are stamped with the current values, a freshly
     * created chip can never be immediately stale.</p>
     *
     * <p>Semantics are equality-only by design: encode each staleness
     * dimension as its own entry (e.g. a schema version, a load-generation
     * date) and change the value when chips staged under the old value must
     * be rebuilt.</p>
     *
     * <p>Called once per table (unpartitioned) or once per table/partition
     * pair (partitioned) on every resolve, so return precomputed values —
     * don't query a database or compute anything expensive here. Dynamic
     * values (e.g. the current load generation's max date) belong in the
     * factory's constructor, computed once per request.</p>
     *
     * <p>Caveats: a chip for the table created by any other writer without
     * these tags is treated as stale and replaced; on a partitioned table a
     * value change makes every partition's chip stale at once, so the next
     * resolve re-stages all of them; and a report that already holds a stale
     * chip's ID can fail when the delete lands.</p>
     *
     * @param table the table name
     * @return expected tag entries, or null/empty for no freshness tracking
     */
    default Map<String, String> freshnessTags(String table) {
        return null;
    }

    /**
     * Partition-aware variant of {@link #freshnessTags(String)}. For
     * partitioned tables the resolver calls this once per table/partition
     * pair, letting each partition's chip carry its own expected values
     * (e.g. a per-date calc timestamp) so a value change evicts only that
     * partition's chip. For unpartitioned tables {@code partitionValue} is
     * null.
     *
     * <p>The default delegates to {@link #freshnessTags(String)}, giving
     * every partition the same table-level values.</p>
     *
     * @param table          the table name
     * @param partitionValue the partition value, or null for unpartitioned tables
     * @return expected tag entries, or null/empty for no freshness tracking
     */
    default Map<String, String> freshnessTags(String table, String partitionValue) {
        return freshnessTags(table);
    }

    /**
     * Additional tags for the chip the resolver creates for the table, or
     * null/empty for none.
     *
     * <p>The {@link ChipResolver} sends these tags in the create request,
     * alongside the tenant tag and any {@link #freshnessTags freshness tags},
     * so the chip carries them from the moment it exists and no follow-up tag
     * call is needed. Unlike freshness tags, the resolver never compares them:
     * a chip whose additional tags are missing or different stays in use.</p>
     *
     * <p>The tags apply at create only. A chip that a search finds keeps the
     * tags it has, and when concurrent resolves share one create, the chip
     * carries the tags of the resolve that started it.</p>
     *
     * <p>Called on every resolve, once per table (unpartitioned) or once per
     * table/partition pair (partitioned), so return precomputed values. A key
     * that equals the tenant tag key or one of the chip's freshness tag keys
     * fails the resolve with an {@link IllegalArgumentException}.</p>
     *
     * @param table          the table name
     * @param partitionValue the partition value, or null for unpartitioned tables
     * @return tag entries to set at create, or null/empty for none
     */
    default Map<String, String> additionalTags(String table, String partitionValue) {
        return null;
    }

    /**
     * How long a resolve waits for the replacement of a stale chip before it
     * returns the stale chip, in milliseconds. A negative value, the default,
     * never returns a stale chip: the resolve waits for the replacement, and
     * leaves the table out when the create fails.
     *
     * <p>With zero or more, a resolve that finds a stale chip waits up to
     * this long for the replacement. When the replacement isn't ready, or its
     * create failed, the resolve returns the stale chip and
     * {@link ResolveStats#chipsStale()} counts it. The create keeps running,
     * and a later resolve returns the new chip. Return a negative value for a
     * table whose old rows must not be shown after its source changes, for
     * example after rows are deleted.</p>
     *
     * @param table          the table name
     * @param partitionValue the partition value, or null for unpartitioned tables
     * @return the wait in milliseconds, or a negative value to never return a stale chip
     */
    default long staleWaitMillis(String table, String partitionValue) {
        return -1;
    }
}
