package com.datalathe.client.resolver;

import com.datalathe.client.ChipNotFoundException;
import com.datalathe.client.DatalatheApiException;
import com.datalathe.client.DatalatheClient;
import com.datalathe.client.SearchChipsResponse;
import com.datalathe.client.types.ChipSource;
import com.datalathe.client.types.SeriesRef;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * Resolves the set of chips needed for a report, creating any that are missing.
 *
 * <p>Given a set of table names (or SQL queries to parse), partition values, and
 * a tag for tenant isolation, the resolver:</p>
 * <ol>
 *   <li>Searches the engine for existing chips matching the tag, sharing one
 *       search among resolves for the same tag that overlap in time</li>
 *   <li>Diffs against what's needed, splitting tables into partitioned (one chip
 *       per partition value) and unpartitioned (one chip total) via the
 *       {@link ChipFactory}</li>
 *   <li>Creates missing chips in parallel, deduplicating concurrent requests for
 *       the same chip</li>
 *   <li>Tags new chips for future lookups</li>
 * </ol>
 *
 * <p>Create one resolver per application and share it across threads. The
 * built-in gate ensures that if two threads both need the same chip, only one
 * API call is made — the other joins the same future.</p>
 *
 * <h3>Usage</h3>
 * <pre>{@code
 * ChipResolver resolver = new ChipResolver(client);
 *
 * // From SQL — extracts table names automatically
 * ResolvedChips chips = resolver.resolve(
 *     List.of("SELECT ls.*, ld.status FROM loan_summary ls JOIN loan_delinquency ld ..."),
 *     List.of("2025-03", "2025-04", ..., "2026-03"),
 *     "tenant", "42",
 *     myFactory);
 *
 * // Or from known table names
 * ResolvedChips chips = resolver.resolveForTables(
 *     Set.of("loan_summary", "loan_delinquency"),
 *     List.of("2025-03", ..., "2026-03"),
 *     "tenant", "42",
 *     myFactory);
 *
 * client.generateReport(chips.allChipIds(), queries);
 * }</pre>
 *
 * <h3>Incremental creation</h3>
 * <p>On the first run for a 13-month trend report, the resolver creates all chips.
 * On subsequent runs it finds them via search and creates nothing. When the window
 * slides forward one month, only the single new partitioned chip per partitioned
 * table is created — the other 12 months already exist.</p>
 *
 * <h3>Shared search</h3>
 * <p>Resolves for the same tag key and value that overlap in time share one
 * chip search: a resolve that starts while a search for its tag is in flight
 * waits for that search instead of sending another, unless this resolver has
 * created or evicted a chip for the tag since the search started. Nothing is
 * cached once the search returns, so a resolve that starts later sends its
 * own. Sharing spans {@link #withCorrelationId} and {@link #withSeries} views;
 * a shared search carries the correlation ID of the resolve that sent it.</p>
 *
 * <h3>Statistics</h3>
 * <p>{@link ResolvedChips#stats()} reports what each resolve call did: chips
 * found, created, awaited, evicted and returned stale, and the time spent on the search, on
 * creates and on waiting for creates and evictions that other calls
 * started.</p>
 *
 * <h3>Freshness</h3>
 * <p>Chips are snapshots of their source; by default the resolver serves a found
 * chip forever. A factory can opt a table into staleness tracking by returning
 * expected tag entries from {@link ChipFactory#freshnessTags}. The resolver stamps
 * those tags atomically when it creates the table's chips. On every resolve, a
 * matched chip whose tags are missing an entry or hold a different value is
 * stale: the resolver starts the create of its replacement, or joins the one
 * in flight, and deletes the stale chip after that create succeeds. A failed
 * create leaves the stale chip in place. A stale chip that the search lists
 * next to a fresh one is deleted when a resolve sees it. Semantics and caveats
 * are documented on {@link ChipFactory#freshnessTags}.</p>
 *
 * <p>A resolve waits for the replacement by default.
 * {@link ChipFactory#staleWaitMillis} lets a table return its stale chip when
 * the replacement isn't ready in time.</p>
 *
 * <p>This resolver and its {@link #withCorrelationId} and {@link #withSeries}
 * views run one delete per chip at a time, and no resolve returns a chip that
 * the resolver has deleted or is deleting. When a delete fails with anything
 * other than a 404, the resolver looks the chip up, and looks again after
 * delays that total 750 ms. A chip that the last lookup still lists or can't
 * check stays next to its replacement, and a later resolve deletes it.</p>
 */
public class ChipResolver {

    private static final Logger log = LogManager.getLogger(ChipResolver.class);
    private static final long DEFAULT_TIMEOUT_MINUTES = 10;
    private static final long DEFAULT_EMPTY_RECHECK_MINUTES = 30;
    private static final String LEGACY_EMPTY_MESSAGE = "No partitions to register";
    private static final Pattern SERIES_ID = Pattern.compile("^[A-Za-z0-9._:-]{1,128}$");

    private final DatalatheClient client;
    private final ExecutorService executor;
    private final long timeoutMinutes;
    private final long emptyRecheckMinutes;
    private final ConcurrentHashMap<String, Creation> inflight;
    private final ConcurrentHashMap<String, CompletableFuture<Boolean>> evictions;
    private final SearchCoordinator searches;
    private final ConcurrentHashMap<String, Long> emptySince;
    private final SeriesNamer seriesNamer;

    LongSupplier clock = System::currentTimeMillis;
    long[] evictRecheckDelaysMillis = {50, 100, 200, 400};

    public ChipResolver(DatalatheClient client) {
        this(client, Executors.newFixedThreadPool(
                Math.max(4, Runtime.getRuntime().availableProcessors()),
                r -> {
                    Thread t = new Thread(r, "chip-resolver");
                    t.setDaemon(true);
                    return t;
                }), DEFAULT_TIMEOUT_MINUTES);
    }

    public ChipResolver(DatalatheClient client, ExecutorService executor, long timeoutMinutes) {
        this(client, executor, timeoutMinutes, DEFAULT_EMPTY_RECHECK_MINUTES);
    }

    /**
     * @param emptyRecheckMinutes how long a create that failed because the
     *                            source was empty is remembered before the
     *                            resolver retries it; 0 disables the cache
     */
    public ChipResolver(DatalatheClient client, ExecutorService executor, long timeoutMinutes,
                        long emptyRecheckMinutes) {
        this.client = client;
        this.executor = executor;
        this.timeoutMinutes = timeoutMinutes;
        this.emptyRecheckMinutes = emptyRecheckMinutes;
        this.inflight = new ConcurrentHashMap<>();
        this.evictions = new ConcurrentHashMap<>();
        this.searches = new SearchCoordinator();
        this.emptySince = new ConcurrentHashMap<>();
        this.seriesNamer = null;
    }

    private ChipResolver(ChipResolver base, DatalatheClient client) {
        this(base, client, base.seriesNamer);
    }

    private ChipResolver(ChipResolver base, DatalatheClient client, SeriesNamer seriesNamer) {
        this.seriesNamer = seriesNamer;
        this.client = client;
        this.executor = base.executor;
        this.timeoutMinutes = base.timeoutMinutes;
        this.emptyRecheckMinutes = base.emptyRecheckMinutes;
        this.inflight = base.inflight;
        this.evictions = base.evictions;
        this.searches = base.searches;
        this.emptySince = base.emptySince;
        this.clock = base.clock;
        this.evictRecheckDelaysMillis = base.evictRecheckDelaysMillis;
    }

    /**
     * Returns a resolver whose requests carry {@code correlationId} (see
     * {@link DatalatheClient#withCorrelationId}) and that shares this resolver's
     * executor, in-flight creates, in-flight evictions, in-flight searches and
     * empty-source cache.
     * Use it instead of a second {@code ChipResolver}: two resolvers built from
     * the same client do not see each other's in-flight creates and stage the
     * same chip twice.
     *
     * <p>When two scoped resolvers race for the same chip, one create runs and
     * both wait on it, so the chip carries the ID of whichever started it.
     * A shared chip search likewise carries the ID of the resolve that sent it.
     * A null, blank or invalid ID returns this resolver.</p>
     */
    public ChipResolver withCorrelationId(String correlationId) {
        DatalatheClient scoped = client.withCorrelationId(correlationId);
        return scoped == client ? this : new ChipResolver(this, scoped);
    }

    /**
     * Returns a resolver that publishes every chip it creates into the series
     * that {@code namer} returns for the chip's isolation tag, and that shares
     * this resolver's executor, in-flight creates, in-flight evictions,
     * in-flight searches and empty-source cache.
     *
     * <p>A series holds one current chip per table and partition, so
     * {@code series:<id>@latest} reads the tag's whole data set and the series
     * can be browsed without knowing chip IDs. Each partition of a table must
     * be its own chip partition: two chips with the same table and partition
     * value in one series replace each other.</p>
     *
     * <p>A null or invalid series ID leaves that chip out of any series; it
     * never fails the create. The engine needs a chip manager.</p>
     */
    public ChipResolver withSeries(SeriesNamer namer) {
        return new ChipResolver(this, client, namer);
    }

    private SeriesRef seriesFor(String tagKey, String tagValue) {
        if (seriesNamer == null) {
            return null;
        }
        String id = seriesNamer.seriesId(tagKey, tagValue);
        if (id == null) {
            return null;
        }
        if (!SERIES_ID.matcher(id).matches()) {
            log.warn("Series id '{}' for tag {}={} is not valid; creating the chip outside any series",
                    id, tagKey, tagValue);
            return null;
        }
        return SeriesRef.of(id);
    }

    public long getEmptyRecheckMinutes() {
        return emptyRecheckMinutes;
    }

    /**
     * Resolves chips from SQL queries. Extracts table names via
     * {@code extractTables()}, then resolves.
     *
     * @param reportQueries   SQL queries to parse for table names
     * @param partitionValues partition values for partitioned tables (e.g. months)
     * @param tagKey          tag key for tenant isolation (used in search and tagging)
     * @param tagValue        tag value for tenant isolation
     * @param factory         strategy for classifying tables and building sources
     * @return resolved chips split into unpartitioned and partitioned
     * @throws IOException if table extraction or chip search fails
     */
    public ResolvedChips resolve(List<String> reportQueries,
                                 List<String> partitionValues,
                                 String tagKey, String tagValue,
                                 ChipFactory factory) throws IOException {
        return resolve(reportQueries, partitionValues, tagKey, tagValue, factory, false);
    }

    /**
     * Resolves chips from SQL queries with optional MySQL-to-engine-dialect transform.
     *
     * @param reportQueries   SQL queries to parse for table names
     * @param partitionValues partition values for partitioned tables (e.g. months)
     * @param tagKey          tag key for tenant isolation
     * @param tagValue        tag value for tenant isolation
     * @param factory         strategy for classifying tables and building sources
     * @param transform       when true, transforms MySQL/MariaDB syntax before extracting tables
     * @return resolved chips split into unpartitioned and partitioned
     * @throws IOException if table extraction or chip search fails
     */
    public ResolvedChips resolve(List<String> reportQueries,
                                 List<String> partitionValues,
                                 String tagKey, String tagValue,
                                 ChipFactory factory,
                                 boolean transform) throws IOException {
        Set<String> tables = new HashSet<>();
        for (String query : reportQueries) {
            if (transform) {
                tables.addAll(client.extractTablesWithTransform(query, true).getTables());
            } else {
                tables.addAll(client.extractTables(query));
            }
        }
        return resolveForTables(tables, partitionValues, tagKey, tagValue, factory);
    }

    /**
     * Resolves chips for known table names.
     *
     * @param tables          the table names that the report requires
     * @param partitionValues partition values for partitioned tables (e.g. months)
     * @param tagKey          tag key for tenant isolation
     * @param tagValue        tag value for tenant isolation
     * @param factory         strategy for classifying tables and building sources
     * @return resolved chips split into unpartitioned and partitioned
     * @throws IOException if chip search fails
     */
    public ResolvedChips resolveForTables(Set<String> tables,
                                          List<String> partitionValues,
                                          String tagKey, String tagValue,
                                          ChipFactory factory) throws IOException {

        long startNanos = System.nanoTime();

        Set<String> pvSet = new HashSet<>();
        for (Object pv : partitionValues) {
            pvSet.add(String.valueOf(pv));
        }

        // Classify tables via factory; expected freshness is per table for
        // unpartitioned tables (keyed "table|null") and per table/partition
        // pair for partitioned ones (keyed "table|pv")
        Set<String> partitionedTables = new HashSet<>();
        Set<String> unpartitionedTables = new HashSet<>();
        Map<String, Map<String, String>> freshnessByKey = new HashMap<>();
        Map<String, Map<String, String>> additionalByKey = new HashMap<>();
        for (String table : tables) {
            if (factory.isPartitioned(table)) {
                partitionedTables.add(table);
                for (String pv : pvSet) {
                    putFreshness(freshnessByKey, table, pv, tagKey,
                            factory.freshnessTags(table, pv));
                    putAdditional(additionalByKey, freshnessByKey, table, pv, tagKey,
                            factory.additionalTags(table, pv));
                }
            } else {
                unpartitionedTables.add(table);
                putFreshness(freshnessByKey, table, null, tagKey,
                        factory.freshnessTags(table, null));
                putAdditional(additionalByKey, freshnessByKey, table, null, tagKey,
                        factory.additionalTags(table, null));
            }
        }

        String tag = tagKey + ":" + tagValue;
        String keyPrefix = tag + "|";

        List<String> existingUnpartitionedIds = new ArrayList<>();
        List<String> existingPartitionedIds = new ArrayList<>();
        List<Pending> unpartitionedPending = new ArrayList<>();
        List<Pending> partitionedPending = new ArrayList<>();
        long searchStart = System.nanoTime();
        SearchTicket ticket = search(tag, tagKey, tagValue);
        long searchNanos = System.nanoTime() - searchStart;
        Walk walk = new Walk(tag, ticket.search);
        try {
            SearchChipsResponse existing = ticket.response;

            // Index existing chips by table and (table|pv)
            Set<String> existingUnpartitionedTables = new HashSet<>();
            Set<String> existingPartitionedKeys = new HashSet<>();

            if (existing.getTags() != null) {
                for (var chipTag : existing.getTags()) {
                    walk.tagsByChip.computeIfAbsent(chipTag.getChipId(), k -> new HashMap<>())
                            .put(chipTag.getKey(), chipTag.getValue());
                }
            }

            Map<String, List<SearchChipsResponse.ChipRecord>> staleByKey = new LinkedHashMap<>();
            Set<String> freshKeys = new HashSet<>();

            if (existing.getChips() != null) {
                for (var chip : existing.getChips()) {
                    String table = chip.getTableName();
                    String chipId = chip.getChipId();

                    if (unpartitionedTables.contains(table)
                            && chipId.equals(chip.getSubChipId())) {
                        String key = keyPrefix + table + "|" + null;
                        State state = state(walk, chip, freshnessByKey.get(table + "|" + null));
                        if (state == State.STALE) {
                            staleByKey.computeIfAbsent(key, k -> new ArrayList<>()).add(chip);
                        } else if (state == State.FRESH && existingUnpartitionedTables.add(table)) {
                            freshKeys.add(key);
                            existingUnpartitionedIds.add(chipId);
                            noteSighting(tag, key);
                        }
                    } else if (partitionedTables.contains(table)
                            && pvSet.contains(chip.getPartitionValue())) {
                        String key = keyPrefix + table + "|" + chip.getPartitionValue();
                        State state = state(walk, chip,
                                freshnessByKey.get(table + "|" + chip.getPartitionValue()));
                        if (state == State.STALE) {
                            staleByKey.computeIfAbsent(key, k -> new ArrayList<>()).add(chip);
                        } else if (state == State.FRESH
                                && existingPartitionedKeys.add(table + "|" + chip.getPartitionValue())) {
                            freshKeys.add(key);
                            existingPartitionedIds.add(chipId);
                            noteSighting(tag, key);
                        }
                    }
                }
            }

            // A stale chip goes once every wanted key that it serves has a
            // fresh chip: one already listed, or the replacement created below
            Map<String, Replaced> replacedByChip = new LinkedHashMap<>();
            Map<String, List<Replaced>> replacedByKey = new HashMap<>();
            for (var entry : staleByKey.entrySet()) {
                String key = entry.getKey();
                boolean hasFresh = freshKeys.contains(key);
                for (var chip : entry.getValue()) {
                    Replaced replaced = replacedByChip.computeIfAbsent(chip.getChipId(),
                            id -> new Replaced(chip, key));
                    if (!hasFresh) {
                        replaced.remaining.incrementAndGet();
                        replacedByKey.computeIfAbsent(key, k -> new ArrayList<>()).add(replaced);
                        walk.staleIds.add(chip.getChipId());
                    }
                }
            }

            // Create missing chips in parallel with dedup gate
            for (String table : unpartitionedTables) {
                if (!existingUnpartitionedTables.contains(table)) {
                    String key = keyPrefix + table + "|" + null;
                    Pending p = getOrCreate(walk, table, null, tagKey, tagValue, factory,
                            freshnessByKey.get(table + "|" + null),
                            additionalByKey.get(table + "|" + null));
                    unpartitionedPending.add(withStale(p, key, null, table, factory,
                            staleByKey, replacedByKey));
                }
            }
            for (String pv : pvSet) {
                for (String table : partitionedTables) {
                    if (!existingPartitionedKeys.contains(table + "|" + pv)) {
                        String key = keyPrefix + table + "|" + pv;
                        Pending p = getOrCreate(walk, table, pv, tagKey, tagValue, factory,
                                freshnessByKey.get(table + "|" + pv),
                                additionalByKey.get(table + "|" + pv));
                        partitionedPending.add(withStale(p, key, pv, table, factory,
                                staleByKey, replacedByKey));
                    }
                }
            }

            for (Replaced replaced : replacedByChip.values()) {
                if (replaced.remaining.get() == 0 && replaced.claim()) {
                    evict(walk, replaced.chip, replaced.key);
                }
            }
        } finally {
            searches.end(tag, ticket.search);
        }

        int found = existingUnpartitionedIds.size() + existingPartitionedIds.size();

        List<Pending> pending = new ArrayList<>();
        for (Pending p : unpartitionedPending) {
            if (p != null) pending.add(p);
        }
        for (Pending p : partitionedPending) {
            if (p != null) pending.add(p);
        }
        if (pending.isEmpty()) {
            return new ResolvedChips(existingUnpartitionedIds, existingPartitionedIds,
                    new ResolveStats(found, 0, 0, walk.evicted, 0, ticket.shared, millis(searchNanos), 0,
                            millis(walk.evictionWaitNanos), millis(System.nanoTime() - startNanos)));
        }

        long waitStart = System.nanoTime();
        CompletableFuture<Long> awaitedDone = CompletableFuture
                .allOf(pending.stream().filter(p -> !p.started && p.staleChipId == null)
                        .map(p -> p.creation.future).toArray(CompletableFuture[]::new))
                .handle((v, ex) -> System.nanoTime());
        CompletableFuture.allOf(pending.stream().filter(p -> p.staleChipId == null)
                .map(p -> p.creation.future).toArray(CompletableFuture[]::new)).join();

        // Collect results
        int created = 0;
        int awaited = 0;
        int stale = 0;
        int evicted = walk.evicted;
        long createNanos = 0;
        long staleWaitNanos = 0;
        List<String> unpartitionedIds = new ArrayList<>(existingUnpartitionedIds);
        List<String> partitionedIds = new ArrayList<>(existingPartitionedIds);
        for (Pending p : pending) {
            String id;
            if (p.staleChipId == null) {
                id = p.creation.future.join();
            } else {
                long staleWaitStart = System.nanoTime();
                id = replacementWithin(p, waitStart);
                if (!p.started) {
                    staleWaitNanos += System.nanoTime() - staleWaitStart;
                }
            }
            if (p.started && p.creation.future.isDone()) {
                createNanos += p.creation.nanos;
                evicted += p.creation.evicted;
            }
            if (id == null) {
                if (p.staleChipId != null && !p.creation.replacedByNothing()) {
                    stale++;
                    (p.partitioned ? partitionedIds : unpartitionedIds).add(p.staleChipId);
                }
                continue;
            }
            if (p.started) {
                created++;
            } else {
                awaited++;
            }
            (p.partitioned ? partitionedIds : unpartitionedIds).add(id);
        }
        long waitNanos = walk.evictionWaitNanos + staleWaitNanos
                + (awaited == 0 ? 0 : Math.max(0, awaitedDone.join() - waitStart));

        return new ResolvedChips(unpartitionedIds, partitionedIds,
                new ResolveStats(found, created, awaited, evicted, stale, ticket.shared, millis(searchNanos),
                        millis(createNanos), millis(waitNanos), millis(System.nanoTime() - startNanos)));
    }

    /**
     * Attaches the stale chip that the create replaces. A create that already
     * succeeded counts as the replacement at once, and so does an empty
     * source that is still remembered: its replacement is no chip.
     */
    private Pending withStale(Pending pending, String key, String partitionValue, String table,
                              ChipFactory factory,
                              Map<String, List<SearchChipsResponse.ChipRecord>> staleByKey,
                              Map<String, List<Replaced>> replacedByKey) {
        List<Replaced> replaced = replacedByKey.getOrDefault(key, List.of());
        if (pending == null) {
            for (Replaced r : replaced) {
                r.remaining.decrementAndGet();
            }
            return null;
        }
        for (Replaced r : replaced) {
            if (pending.creation.replaces(r) == Creation.Outcome.SUCCEEDED) {
                r.remaining.decrementAndGet();
            }
        }
        List<SearchChipsResponse.ChipRecord> stale = staleByKey.get(key);
        if (stale != null && !replaced.isEmpty()) {
            long waitMillis = factory.staleWaitMillis(table, partitionValue);
            if (waitMillis >= 0) {
                pending.staleChipId = stale.get(0).getChipId();
                pending.staleWaitMillis = waitMillis;
            }
        }
        return pending;
    }

    /**
     * Returns the replacement when its create finishes within the stale wait
     * of the pending chip, and null when the stale chip should be used: the
     * create is still running, failed or returned no chip. A create that has
     * succeeded is deleting the stale chip, so the wait runs on until it
     * returns the replacement.
     */
    private static String replacementWithin(Pending p, long waitStartNanos) {
        long leftNanos = TimeUnit.MILLISECONDS.toNanos(p.staleWaitMillis)
                - (System.nanoTime() - waitStartNanos);
        try {
            try {
                return p.creation.future.get(Math.max(0, leftNanos), TimeUnit.NANOSECONDS);
            } catch (TimeoutException e) {
                return p.creation.succeededAndDeleting() ? p.creation.future.get() : null;
            }
        } catch (ExecutionException | CancellationException e) {
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    private static long millis(long nanos) {
        return TimeUnit.NANOSECONDS.toMillis(nanos);
    }

    /**
     * Returns the chip search for the tag: a search already in flight when no
     * create or eviction for the tag has finished since it started, otherwise
     * one sent here. A resolve whose shared search fails sends its own.
     */
    private SearchTicket search(String tag, String tagKey, String tagValue) throws IOException {
        boolean allowJoin = true;
        while (true) {
            SearchCoordinator.Claim claim = searches.begin(tag, allowJoin);
            SharedSearch search = claim.search;
            if (claim.owner) {
                try {
                    SearchChipsResponse response = client.searchChips(null, null, tagKey, tagValue);
                    searches.finish(tag, search);
                    search.future.complete(response);
                    return new SearchTicket(search, response, false);
                } catch (Throwable t) {
                    searches.finish(tag, search);
                    search.future.completeExceptionally(t);
                    searches.end(tag, search);
                    throw t;
                }
            }
            try {
                return new SearchTicket(search, search.future.join(), true);
            } catch (CompletionException | CancellationException e) {
                searches.end(tag, search);
                allowJoin = false;
            }
        }
    }

    private void noteSighting(String tag, String key) {
        emptySince.remove(key);
        inflight.computeIfPresent(key, (k, creation) ->
                creation.succeeded() && searches.settled(tag, creation.completedSequence) ? null : creation);
    }

    private void noteEviction(String tag, String key, String chipId) {
        searches.evicted(tag, chipId);
        inflight.computeIfPresent(key, (k, creation) ->
                creation.succeeded() && chipId.equals(creation.future.getNow(null)) ? null : creation);
    }

    private static void putAdditional(Map<String, Map<String, String>> additionalByKey,
                                      Map<String, Map<String, String>> freshnessByKey,
                                      String table, String partitionValue, String tagKey,
                                      Map<String, String> additional) {
        if (additional == null || additional.isEmpty()) {
            return;
        }
        if (additional.containsKey(tagKey)) {
            throw new IllegalArgumentException(
                    "Additional tag key '" + tagKey + "' for table '" + table
                            + "' collides with the tenant tag key");
        }
        Map<String, String> freshness = freshnessByKey.get(table + "|" + partitionValue);
        if (freshness != null) {
            for (String key : additional.keySet()) {
                if (freshness.containsKey(key)) {
                    throw new IllegalArgumentException(
                            "Additional tag key '" + key + "' for table '" + table
                                    + "' collides with a freshness tag key");
                }
            }
        }
        additionalByKey.put(table + "|" + partitionValue, Map.copyOf(additional));
    }

    private static void putFreshness(Map<String, Map<String, String>> freshnessByKey,
                                     String table, String partitionValue, String tagKey,
                                     Map<String, String> freshness) {
        if (freshness == null || freshness.isEmpty()) {
            return;
        }
        if (freshness.containsKey(tagKey)) {
            throw new IllegalArgumentException(
                    "Freshness tag key '" + tagKey + "' for table '" + table
                            + "' collides with the tenant tag key");
        }
        freshnessByKey.put(table + "|" + partitionValue, Map.copyOf(freshness));
    }

    /**
     * Returns the create for the requested chip, or null when an empty source
     * is still remembered. If creation is already in-flight for the same key,
     * returns the existing one instead of starting a second.
     */
    private Pending getOrCreate(Walk walk, String table, String partitionValue,
                                String tagKey, String tagValue,
                                ChipFactory factory,
                                Map<String, String> freshnessTags,
                                Map<String, String> additionalTags) {

        String tag = tagKey + ":" + tagValue;
        String key = tag + "|" + table + "|" + partitionValue;

        if (emptySuppressed(key)) {
            return null;
        }

        Map<String, String> tags = new HashMap<>();
        if (additionalTags != null) {
            tags.putAll(additionalTags);
        }
        tags.put(tagKey, tagValue);
        if (freshnessTags != null) {
            tags.putAll(freshnessTags);
        }

        SeriesRef series = seriesFor(tagKey, tagValue);

        AtomicBoolean started = new AtomicBoolean();
        Creation creation;
        do {
            creation = inflight.computeIfAbsent(key, k -> {
                started.set(true);
                log.info("Creating chip for table={} partition={}", table, partitionValue);

                Creation c = new Creation();
                c.future = CompletableFuture
                        .supplyAsync(() -> {
                            long createStart = System.nanoTime();
                            boolean replaced = false;
                            try {
                                ChipSource source;
                                try {
                                    source = factory.buildSource(table, partitionValue);
                                } catch (RuntimeException e) {
                                    throw contextualize("ChipFactory.buildSource", table, partitionValue, e);
                                }
                                logBuiltSource(table, partitionValue, source);
                                try {
                                    String id = series == null
                                            ? client.createChip(source, null, tags)
                                            : client.createChip(source, null, tags, series);
                                    c.nanos = System.nanoTime() - createStart;
                                    emptySince.remove(key);
                                    if (id != null) {
                                        c.completedSequence = searches.changed(tag);
                                    }
                                    replaced = id != null;
                                    return id;
                                } catch (IOException e) {
                                    replaced = handleCreateFailure(key, table, partitionValue, e);
                                    return null;
                                } catch (RuntimeException e) {
                                    throw contextualize("createChip", table, partitionValue, e);
                                }
                            } finally {
                                if (c.nanos == 0) {
                                    c.nanos = System.nanoTime() - createStart;
                                }
                                evictReplaced(tag, c, replaced);
                            }
                        }, executor)
                        .orTimeout(timeoutMinutes, TimeUnit.MINUTES);
                return c;
            });
        } while (!started.get() && discardIfGoneOrStale(walk, key, creation));
        Creation result = creation;
        if (started.get()) {
            result.future.whenComplete((id, ex) -> {
                if (id == null || ex != null) inflight.remove(key, result);
            });
        }
        return new Pending(result, started.get(), partitionValue != null);
    }

    /**
     * Deletes the stale chips that the finished create replaces. A chip
     * listed for several partitions goes with the last of its replacements.
     */
    private void evictReplaced(String tag, Creation creation, boolean succeeded) {
        Set<String> seen = new HashSet<>();
        for (Replaced replaced : creation.close(succeeded)) {
            if (succeeded && replaced.remaining.decrementAndGet() == 0
                    && seen.add(replaced.chip.getChipId()) && replaced.claim()
                    && evictNow(tag, replaced.key, replaced.chip)) {
                creation.evicted++;
            }
        }
    }

    private boolean discardIfGoneOrStale(Walk walk, String key, Creation creation) {
        String chipId = creation.succeeded() ? creation.future.getNow(null) : null;
        if (chipId == null) {
            return false;
        }
        CompletableFuture<Boolean> running = evictions.get(chipId);
        boolean gone = walk.staleIds.contains(chipId)
                || (running != null
                ? awaitEviction(walk, running)
                : searches.evictedSince(walk.tag, walk.search, chipId));
        if (gone) {
            inflight.remove(key, creation);
        }
        return gone;
    }

    private enum State { FRESH, STALE, GONE }

    private State state(Walk walk, SearchChipsResponse.ChipRecord chip, Map<String, String> expected) {
        String chipId = chip.getChipId();
        if (walk.gone.contains(chipId)) {
            return State.GONE;
        }
        CompletableFuture<Boolean> running = evictions.get(chipId);
        if (running != null ? awaitEviction(walk, running)
                : searches.evictedSince(walk.tag, walk.search, chipId)) {
            walk.gone.add(chipId);
            return State.GONE;
        }
        return stale(expected, walk.tagsByChip.get(chipId)) ? State.STALE : State.FRESH;
    }

    private static boolean stale(Map<String, String> expected, Map<String, String> chipTags) {
        if (expected == null) {
            return false;
        }
        Map<String, String> tags = chipTags == null ? Map.of() : chipTags;
        for (var entry : expected.entrySet()) {
            if (!entry.getValue().equals(tags.get(entry.getKey()))) {
                return true;
            }
        }
        return false;
    }

    private boolean evict(Walk walk, SearchChipsResponse.ChipRecord chip, String key) {
        String chipId = chip.getChipId();
        CompletableFuture<Boolean> running = evictions.get(chipId);
        if (running != null) {
            return awaitEviction(walk, running);
        }
        if (searches.evictedSince(walk.tag, walk.search, chipId)) {
            return true;
        }
        boolean gone = evictNow(walk.tag, key, chip);
        if (gone) {
            walk.evicted++;
        }
        return gone;
    }

    private boolean evictNow(String tag, String key, SearchChipsResponse.ChipRecord chip) {
        String chipId = chip.getChipId();
        CompletableFuture<Boolean> mine = new CompletableFuture<>();
        CompletableFuture<Boolean> running = evictions.putIfAbsent(chipId, mine);
        if (running != null) {
            return running.join();
        }
        boolean gone = false;
        try {
            if (deleteStale(chip)) {
                // The eviction is recorded before waiters learn the outcome, so
                // none of them can take the chip from an older listing.
                noteEviction(tag, key, chipId);
                gone = true;
            }
            return gone;
        } finally {
            mine.complete(gone);
            evictions.remove(chipId, mine);
        }
    }

    private static boolean awaitEviction(Walk walk, CompletableFuture<Boolean> running) {
        long start = System.nanoTime();
        try {
            return running.join();
        } finally {
            walk.evictionWaitNanos += System.nanoTime() - start;
        }
    }

    /**
     * Returns true when the chip is gone: deleted here, or already deleted
     * elsewhere. Returns false when the delete failed and the re-check
     * didn't find the chip gone. The chip then stays next to its replacement
     * and a later resolve deletes it.
     */
    private boolean deleteStale(SearchChipsResponse.ChipRecord chip) {
        String chipId = chip.getChipId();
        try {
            client.deleteChip(chipId);
            log.info("Evicted stale chip {} for table={} partition={} (freshness tags changed)",
                    chipId, chip.getTableName(), chip.getPartitionValue());
            return true;
        } catch (ChipNotFoundException e) {
            log.info("Stale chip {} for table={} already deleted concurrently",
                    chipId, chip.getTableName());
            return true;
        } catch (IOException e) {
            if (goneAfterFailedDelete(chipId)) {
                log.info("Stale chip {} for table={} already deleted concurrently (delete failed, lookup confirms gone)",
                        chipId, chip.getTableName());
                return true;
            }
            log.warn("Failed to evict stale chip {} for table={}; a later resolve tries again",
                    chipId, chip.getTableName(), e);
            return false;
        }
    }

    /**
     * Looks the chip up after a failed delete, again after each re-check
     * delay while it is still listed or the lookup fails. An engine can fail
     * a delete that loses a race with another delete of the same chip, and
     * can still list the chip until the winning delete completes. Engines
     * before 1.16.0 also answer a delete of a missing chip with a 500 rather
     * than a 404.
     */
    private boolean goneAfterFailedDelete(String chipId) {
        for (int attempt = 0; ; attempt++) {
            try {
                client.getChip(chipId);
            } catch (ChipNotFoundException e) {
                return true;
            } catch (IOException e) {
                log.debug("Lookup of chip {} after a failed delete failed", chipId, e);
            }
            if (attempt >= evictRecheckDelaysMillis.length) {
                return false;
            }
            try {
                Thread.sleep(evictRecheckDelaysMillis[attempt]);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
    }

    private static IllegalStateException contextualize(String stage, String table, String partitionValue,
                                                        RuntimeException e) {
        log.error("{} threw for table={} partition={}", stage, table, partitionValue, e);
        return new IllegalStateException(
                stage + " failed for table=" + table + " partition=" + partitionValue, e);
    }

    private static void logBuiltSource(String table, String partitionValue, ChipSource source) {
        if (!log.isDebugEnabled()) {
            return;
        }
        if (source == null) {
            log.debug("ChipFactory.buildSource returned null for table={} partition={}", table, partitionValue);
            return;
        }
        ChipSource.Partition partition = source.getPartition();
        log.debug("Built chip source for table={} partition={} sourceType={} database={} sourceTable={} "
                        + "partitionBy={} partitionValues={} filePath={} s3Path={} sourceChipIds={}",
                table, partitionValue, source.getSourceType(), source.getDatabaseName(), source.getTableName(),
                partition == null ? null : partition.getPartitionBy(),
                partition == null ? null : partition.getPartitionValues(),
                source.getFilePath(), source.getS3Path(), source.getSourceChipIds());
        if (log.isTraceEnabled()) {
            log.trace("Chip source query for table={} partition={} query={} partitionQuery={}",
                    table, partitionValue, source.getQuery(),
                    partition == null ? null : partition.getPartitionQuery());
        }
    }

    /** Returns true when the source is empty, so the replacement is no chip. */
    private boolean handleCreateFailure(String key, String table, String partitionValue, IOException e) {
        if (isEmptySource(e)) {
            if (emptyRecheckMinutes > 0) {
                emptySince.put(key, clock.getAsLong());
            }
            String message = e instanceof DatalatheApiException api && api.getServerMessage() != null
                    ? api.getServerMessage() : e.getMessage();
            log.info("Chip source empty for table={} partition={} message={}",
                    table, partitionValue, message);
            return true;
        } else if (e instanceof DatalatheApiException api) {
            log.warn("Chip creation failed for table={} partition={} errorCode={} message={}",
                    table, partitionValue, api.getErrorCode(), api.getServerMessage());
        } else {
            log.error("Chip creation failed for table={} partition={}", table, partitionValue, e);
        }
        return false;
    }

    /**
     * The message match covers engines that predate the {@code EMPTY_SOURCE}
     * error code.
     */
    private static boolean isEmptySource(IOException e) {
        if (e instanceof DatalatheApiException api && "EMPTY_SOURCE".equals(api.getErrorCode())) {
            return true;
        }
        return e.getMessage() != null && e.getMessage().contains(LEGACY_EMPTY_MESSAGE);
    }

    private boolean emptySuppressed(String key) {
        if (emptyRecheckMinutes <= 0) {
            return false;
        }
        Long since = emptySince.get(key);
        if (since == null) {
            return false;
        }
        if (clock.getAsLong() - since >= TimeUnit.MINUTES.toMillis(emptyRecheckMinutes)) {
            emptySince.remove(key, since);
            return false;
        }
        return true;
    }

    /** Returns the number of currently in-flight chip creations. */
    public int inflightCount() {
        return inflight.size();
    }

    private static final class Creation {
        enum Outcome { RUNNING, SUCCEEDED, FAILED }

        CompletableFuture<String> future;
        volatile long completedSequence;
        volatile long nanos;
        volatile int evicted;
        private List<Replaced> replaced = new ArrayList<>();
        private Outcome outcome = Outcome.RUNNING;

        /** Registers a stale chip to delete when this create succeeds. */
        synchronized Outcome replaces(Replaced stale) {
            if (outcome == Outcome.RUNNING) {
                replaced.add(stale);
            }
            return outcome;
        }

        synchronized boolean succeededAndDeleting() {
            return outcome == Outcome.SUCCEEDED;
        }

        /** Whether the create found an empty source, which leaves no chip to use. */
        synchronized boolean replacedByNothing() {
            return outcome == Outcome.SUCCEEDED && future.isDone()
                    && !future.isCompletedExceptionally() && future.getNow(null) == null;
        }

        synchronized List<Replaced> close(boolean succeeded) {
            outcome = succeeded ? Outcome.SUCCEEDED : Outcome.FAILED;
            List<Replaced> registered = replaced;
            replaced = List.of();
            return registered;
        }

        boolean succeeded() {
            return future.isDone() && !future.isCompletedExceptionally();
        }
    }

    /** A stale chip and the number of wanted keys that still wait for its replacement. */
    private static final class Replaced {
        final SearchChipsResponse.ChipRecord chip;
        final String key;
        final AtomicInteger remaining = new AtomicInteger();
        private final AtomicBoolean claimed = new AtomicBoolean();

        Replaced(SearchChipsResponse.ChipRecord chip, String key) {
            this.chip = chip;
            this.key = key;
        }

        boolean claim() {
            return claimed.compareAndSet(false, true);
        }
    }

    private static final class Pending {
        final Creation creation;
        final boolean started;
        final boolean partitioned;
        String staleChipId;
        long staleWaitMillis;

        Pending(Creation creation, boolean started, boolean partitioned) {
            this.creation = creation;
            this.started = started;
            this.partitioned = partitioned;
        }
    }

    private static final class Walk {
        final String tag;
        final SharedSearch search;
        final Map<String, Map<String, String>> tagsByChip = new HashMap<>();
        final Set<String> gone = new HashSet<>();
        final Set<String> staleIds = new HashSet<>();
        int evicted;
        long evictionWaitNanos;

        Walk(String tag, SharedSearch search) {
            this.tag = tag;
            this.search = search;
        }
    }

    private static final class SharedSearch {
        final long sequence;
        final CompletableFuture<SearchChipsResponse> future = new CompletableFuture<>();

        SharedSearch(long sequence) {
            this.sequence = sequence;
        }
    }

    private static final class SearchTicket {
        final SharedSearch search;
        final SearchChipsResponse response;
        final boolean shared;

        SearchTicket(SharedSearch search, SearchChipsResponse response, boolean shared) {
            this.search = search;
            this.response = response;
            this.shared = shared;
        }
    }

    /**
     * Orders this resolver's searches against its own creates and evictions,
     * per tag. Every create or eviction takes the next sequence number and a
     * search carries the number of the last change that finished before it
     * started, so a search is known to reflect a change exactly when its
     * number is not lower than the change's.
     */
    private static final class SearchCoordinator {

        static final class Claim {
            final SharedSearch search;
            final boolean owner;

            Claim(SharedSearch search, boolean owner) {
                this.search = search;
                this.owner = owner;
            }
        }

        private static final class TagState {
            long changeSequence;
            SharedSearch current;
            final TreeMap<Long, Integer> active = new TreeMap<>();
            final Map<String, Long> evicted = new HashMap<>();

            TagState(long changeSequence) {
                this.changeSequence = changeSequence;
            }
        }

        private final Map<String, TagState> tags = new HashMap<>();
        private long sequence;

        synchronized Claim begin(String tag, boolean allowJoin) {
            TagState state = tags.get(tag);
            if (state == null) {
                state = new TagState(++sequence);
                tags.put(tag, state);
            }
            boolean owner = !allowJoin
                    || state.current == null
                    || state.current.sequence != state.changeSequence;
            if (owner) {
                state.current = new SharedSearch(state.changeSequence);
            }
            state.active.merge(state.current.sequence, 1, Integer::sum);
            return new Claim(state.current, owner);
        }

        synchronized void finish(String tag, SharedSearch search) {
            TagState state = tags.get(tag);
            if (state != null && state.current == search) {
                state.current = null;
            }
        }

        synchronized void end(String tag, SharedSearch search) {
            TagState state = tags.get(tag);
            if (state == null) {
                return;
            }
            state.active.computeIfPresent(search.sequence, (k, count) -> count == 1 ? null : count - 1);
            if (state.active.isEmpty()) {
                state.evicted.clear();
                if (state.current == null) {
                    tags.remove(tag);
                }
            } else {
                long oldest = state.active.firstKey();
                state.evicted.values().removeIf(at -> at <= oldest);
            }
        }

        synchronized long changed(String tag) {
            long at = ++sequence;
            TagState state = tags.get(tag);
            if (state != null) {
                state.changeSequence = at;
            }
            return at;
        }

        synchronized void evicted(String tag, String chipId) {
            long at = changed(tag);
            TagState state = tags.get(tag);
            if (state != null) {
                state.evicted.put(chipId, at);
            }
        }

        /** Whether the chip was evicted after the search started, which may still list it. */
        synchronized boolean evictedSince(String tag, SharedSearch search, String chipId) {
            TagState state = tags.get(tag);
            Long at = state == null ? null : state.evicted.get(chipId);
            return at != null && search.sequence < at;
        }

        /** Whether every search still in use started after the change. */
        synchronized boolean settled(String tag, long changeSequence) {
            TagState state = tags.get(tag);
            return state == null || state.active.isEmpty() || state.active.firstKey() >= changeSequence;
        }
    }
}
