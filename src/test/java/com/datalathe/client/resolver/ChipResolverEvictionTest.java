package com.datalathe.client.resolver;

import static com.datalathe.client.resolver.ScriptedEngine.chip;
import static com.datalathe.client.resolver.ScriptedEngine.found;
import static com.datalathe.client.resolver.ScriptedEngine.tag;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.datalathe.client.DatalatheClient;
import com.datalathe.client.types.ChipSource;
import com.datalathe.client.types.SourceType;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ChipResolverEvictionTest {

    private static final int RESOLVES = 12;
    private static final List<String> TABLES = List.of("t1", "t2", "t3", "t4", "t5");
    private static final Map<String, String> V2 = Map.of("schema_version", "v2");

    private MockWebServer server;
    private ScriptedEngine engine;
    private ExecutorService executor;
    private ChipResolver resolver;
    private final List<Thread> threads = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        server = new MockWebServer();
        engine = new ScriptedEngine();
        server.setDispatcher(engine);
        server.start();
        DatalatheClient client = new DatalatheClient(server.url("/").toString().replaceAll("/$", ""));
        executor = Executors.newFixedThreadPool(4);
        resolver = new ChipResolver(client, executor, 1, 30);
        resolver.evictRecheckDelaysMillis = new long[] {5, 5, 5};
    }

    @AfterEach
    void tearDown() throws Exception {
        executor.shutdownNow();
        server.shutdown();
    }

    private static ChipFactory factory(boolean partitioned, Map<String, String> freshness) {
        return factory(partitioned, freshness, -1);
    }

    private static ChipFactory factory(boolean partitioned, Map<String, String> freshness, long staleWaitMillis) {
        return new ChipFactory() {
            @Override
            public long staleWaitMillis(String table, String partitionValue) {
                return staleWaitMillis;
            }

            @Override
            public boolean isPartitioned(String table) {
                return partitioned;
            }

            @Override
            public ChipSource buildSource(String table, String partitionValue) {
                ChipSource.ChipSourceBuilder source = ChipSource.builder()
                        .sourceType(SourceType.MYSQL)
                        .databaseName("db")
                        .tableName(table)
                        .query("SELECT * FROM " + table);
                if (partitionValue != null) {
                    source.partition(ChipSource.Partition.builder()
                            .partitionBy("month")
                            .partitionValues(List.of(partitionValue))
                            .build());
                }
                return source.build();
            }

            @Override
            public Map<String, String> freshnessTags(String table) {
                return freshness;
            }
        };
    }

    private static ResolvedChips resolve(ChipResolver r, Set<String> tables,
                                         Map<String, String> freshness) throws Exception {
        return r.resolveForTables(tables, List.of(), "tenant", "42", factory(false, freshness));
    }

    private static String staleListing(List<String> tables) {
        List<String> chips = new ArrayList<>();
        List<String> tags = new ArrayList<>();
        for (String table : tables) {
            String id = "old-" + table;
            chips.add(chip(id, table, null));
            tags.add(tag(id, "tenant", "42"));
            tags.add(tag(id, "schema_version", "v1"));
        }
        return found(String.join(",", chips), String.join(",", tags));
    }

    private static ResolvedChips resolveServingStale(ChipResolver r, long staleWaitMillis) throws Exception {
        return r.resolveForTables(Set.of("t1"), List.of(), "tenant", "42", factory(false, V2, staleWaitMillis));
    }

    private void awaitDeletes(int count) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (engine.deletes.size() < count) {
            assertTrue(System.nanoTime() < deadline, "deletes so far: " + engine.deletes);
            Thread.sleep(2);
        }
    }

    private FutureTask<ResolvedChips> start(Callable<ResolvedChips> call) {
        FutureTask<ResolvedChips> task = new FutureTask<>(call);
        Thread thread = new Thread(task, "resolve-" + threads.size());
        thread.setDaemon(true);
        threads.add(thread);
        thread.start();
        return task;
    }

    private void awaitParked(Thread thread) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (thread.getState() != Thread.State.WAITING) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError(thread.getName() + " never waited");
            }
            Thread.sleep(5);
        }
    }

    private static ResolvedChips get(FutureTask<ResolvedChips> task) throws Exception {
        return task.get(10, TimeUnit.SECONDS);
    }

    private List<FutureTask<ResolvedChips>> startSharedBurst() throws Exception {
        ScriptedEngine.Reply search = engine.heldSearch(staleListing(TABLES));
        List<ChipResolver> views = List.of(
                resolver,
                resolver.withCorrelationId("run-a"),
                resolver.withCorrelationId("run-b"),
                resolver.withSeries((tagKey, tagValue) -> "series-" + tagValue));
        List<FutureTask<ResolvedChips>> tasks = new ArrayList<>();
        for (int i = 0; i < RESOLVES; i++) {
            ChipResolver view = views.get(i % views.size());
            tasks.add(start(() -> resolve(view, new HashSet<>(TABLES), V2)));
            if (i == 0) {
                search.awaitArrived();
            }
        }
        for (Thread joiner : threads.subList(1, threads.size())) {
            awaitParked(joiner);
        }
        search.release();
        return tasks;
    }

    private static Set<String> replacements() {
        Set<String> ids = new TreeSet<>();
        for (String table : TABLES) {
            ids.add("new-" + table);
        }
        return ids;
    }

    @Test
    void concurrentResolvesSendOneDeletePerStaleChip() throws Exception {
        ScriptedEngine.Reply firstDelete = engine.heldDelete("old-t1");
        for (String table : TABLES) {
            engine.create(table, "new-" + table);
        }

        List<FutureTask<ResolvedChips>> tasks = startSharedBurst();
        firstDelete.awaitArrived();
        firstDelete.release();

        int evicted = 0;
        int created = 0;
        int awaited = 0;
        for (FutureTask<ResolvedChips> task : tasks) {
            ResolvedChips chips = get(task);
            assertEquals(replacements(), new TreeSet<>(chips.allChipIds()));
            evicted += chips.stats().chipsEvicted();
            created += chips.stats().chipsCreated();
            awaited += chips.stats().chipsAwaited();
        }
        assertEquals(TABLES.size(), engine.deletes.size(), engine.deletes.toString());
        assertEquals(TABLES.size(), new HashSet<>(engine.deletes).size());
        assertEquals(TABLES.size(), engine.creates.size());
        assertEquals(TABLES.size(), evicted);
        assertEquals(TABLES.size(), created);
        assertEquals(TABLES.size() * (RESOLVES - 1), awaited);
        assertEquals(1, engine.searches.size());
    }

    @Test
    void racingDeleteThatFailsBeforeTheChipDisappearsStillRebuilds() throws Exception {
        for (String table : TABLES) {
            engine.failingDelete("old-" + table);
            engine.lookup("old-" + table, 200, 500, 404);
            engine.create(table, "new-" + table);
        }

        List<FutureTask<ResolvedChips>> tasks = startSharedBurst();

        int evicted = 0;
        for (FutureTask<ResolvedChips> task : tasks) {
            ResolvedChips chips = get(task);
            assertEquals(replacements(), new TreeSet<>(chips.allChipIds()));
            evicted += chips.stats().chipsEvicted();
        }
        assertEquals(TABLES.size(), engine.deletes.size(), engine.deletes.toString());
        assertEquals(TABLES.size() * 3, engine.lookups.size());
        assertEquals(TABLES.size(), engine.creates.size());
        assertEquals(TABLES.size(), evicted);
    }

    @Test
    void resolveWithItsOwnListingWaitsForTheEvictionInFlight() throws Exception {
        String listing = staleListing(List.of("t1"));
        ScriptedEngine.Reply delete = engine.heldDelete("old-t1");
        engine.create("t1", "new-t1");

        engine.search(listing);
        FutureTask<ResolvedChips> evictor = start(() -> resolve(resolver, Set.of("t1"), V2));
        delete.awaitArrived();

        engine.search(listing);
        FutureTask<ResolvedChips> waiter = start(() -> resolve(resolver, Set.of("t1"), V2));
        awaitParked(threads.get(1));
        Thread.sleep(100);
        delete.release();

        ResolveStats evictorStats = get(evictor).stats();
        ResolveStats waiterStats = get(waiter).stats();
        assertEquals(List.of("new-t1"), get(evictor).allChipIds());
        assertEquals(List.of("new-t1"), get(waiter).allChipIds());
        assertEquals(2, engine.searches.size());
        assertEquals(List.of("old-t1"), engine.deletes);
        assertEquals(1, engine.creates.size());
        assertEquals(1, evictorStats.chipsEvicted());
        assertEquals(0, waiterStats.chipsEvicted());
        assertEquals(0, waiterStats.chipsFound());
        assertEquals(1, waiterStats.chipsCreated() + waiterStats.chipsAwaited());
        assertTrue(waiterStats.waitMillis() >= 90, waiterStats.toString());
    }

    @Test
    void finishedCreateOfAChipBeingEvictedIsNotReturned() throws Exception {
        engine.search(ScriptedEngine.NO_CHIPS);
        engine.create("t1", "old-t1");
        assertEquals(List.of("old-t1"),
                resolve(resolver, Set.of("t1"), Map.of("schema_version", "v1")).allChipIds());

        ScriptedEngine.Reply delete = engine.heldDelete("old-t1");
        engine.create("t1", "new-t1");
        engine.search(staleListing(List.of("t1")));
        FutureTask<ResolvedChips> evictor = start(() -> resolve(resolver, Set.of("t1"), V2));
        delete.awaitArrived();

        engine.search(ScriptedEngine.NO_CHIPS);
        FutureTask<ResolvedChips> other = start(() -> resolve(resolver, Set.of("t1"), V2));
        awaitParked(threads.get(1));
        delete.release();

        assertEquals(List.of("new-t1"), get(evictor).allChipIds());
        assertEquals(List.of("new-t1"), get(other).allChipIds());
        assertEquals(List.of("old-t1"), engine.deletes);
        assertEquals(2, engine.creates.size());
        assertEquals(0, get(other).stats().chipsEvicted());
    }

    @Test
    void resolveThatWaitsOnAFailingDeleteStillGetsTheReplacement() throws Exception {
        String listing = staleListing(List.of("t1"));
        ScriptedEngine.Reply delete = engine.heldFailingDelete("old-t1");
        engine.failingDelete("old-t1");
        engine.create("t1", "new-t1");

        engine.search(listing);
        FutureTask<ResolvedChips> evictor = start(() -> resolve(resolver, Set.of("t1"), V2));
        delete.awaitArrived();

        engine.search(listing);
        FutureTask<ResolvedChips> waiter = start(() -> resolve(resolver, Set.of("t1"), V2));
        awaitParked(threads.get(1));
        delete.release();

        for (FutureTask<ResolvedChips> task : List.of(evictor, waiter)) {
            ResolvedChips chips = get(task);
            assertEquals(List.of("new-t1"), chips.allChipIds());
            assertEquals(0, chips.stats().chipsEvicted());
        }
        assertEquals(List.of("old-t1", "old-t1"), engine.deletes);
        assertEquals(1, engine.creates.size());
    }

    @Test
    void chipDeletedByAnotherServerDuringTheRecheckIsReplaced() throws Exception {
        ScriptedEngine.Reply delete = engine.heldFailingDelete("old-t1");
        engine.create("t1", "new-t1");
        engine.search(staleListing(List.of("t1")));
        resolver.evictRecheckDelaysMillis = new long[] {20, 20, 20, 20, 5000};

        FutureTask<ResolvedChips> task = start(() -> resolve(resolver, Set.of("t1"), V2));
        delete.awaitArrived();
        delete.release();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (engine.lookups.isEmpty()) {
            assertTrue(System.nanoTime() < deadline, "no lookup after the failed delete");
            Thread.sleep(2);
        }
        engine.vanish("old-t1");

        ResolvedChips chips = get(task);
        assertEquals(List.of("new-t1"), chips.allChipIds());
        assertEquals(List.of("old-t1"), engine.deletes);
        assertEquals(1, chips.stats().chipsEvicted());
        assertEquals(1, chips.stats().chipsCreated());
    }

    @Test
    void chipListedForSeveralPartitionsIsDeletedAfterItsLastReplacement() throws Exception {
        engine.search(found(
                chip("old", "loans", "2026-01") + "," + chip("old", "loans", "2026-02"),
                tag("old", "tenant", "42") + "," + tag("old", "schema_version", "v1")));
        ScriptedEngine.Reply first = engine.heldCreate("loans|2026-01", "new-01");
        ScriptedEngine.Reply second = engine.heldCreate("loans|2026-02", "new-02");

        FutureTask<ResolvedChips> task = start(() -> resolver.resolveForTables(Set.of("loans"),
                List.of("2026-01", "2026-02"), "tenant", "42", factory(true, V2)));
        first.awaitArrived();
        second.awaitArrived();
        first.release();
        Thread.sleep(100);
        assertEquals(List.of(), engine.deletes);
        second.release();

        ResolvedChips chips = get(task);
        assertEquals(Set.of("new-01", "new-02"), new HashSet<>(chips.allChipIds()));
        assertEquals(List.of("old"), engine.deletes);
        assertEquals(1, chips.stats().chipsEvicted());
    }

    @Test
    void staleChipIsReturnedWhenItsReplacementIsNotReadyWithinTheWait() throws Exception {
        engine.search(staleListing(List.of("t1")));
        ScriptedEngine.Reply create = engine.heldCreate("t1", "new-t1");

        ResolvedChips early = resolveServingStale(resolver, 20);

        assertEquals(List.of("old-t1"), early.allChipIds());
        assertEquals(1, early.stats().chipsStale());
        assertEquals(0, early.stats().chipsCreated());
        assertEquals(List.of(), engine.deletes);

        create.release();
        awaitDeletes(1);
        engine.search(ScriptedEngine.NO_CHIPS);
        ResolvedChips later = resolveServingStale(resolver, 20);

        assertEquals(List.of("new-t1"), later.allChipIds());
        assertEquals(0, later.stats().chipsStale());
        assertEquals(List.of("old-t1"), engine.deletes);
        assertEquals(1, engine.creates.size());
    }

    @Test
    void waitThatEndsWhileTheStaleChipIsBeingDeletedReturnsTheReplacement() throws Exception {
        engine.search(staleListing(List.of("t1")));
        engine.create("t1", "new-t1");
        ScriptedEngine.Reply delete = engine.heldDelete("old-t1");

        FutureTask<ResolvedChips> task = start(() -> resolveServingStale(resolver, 1_000));
        delete.awaitArrived();
        Thread.sleep(1_300);
        delete.release();

        ResolvedChips chips = get(task);
        assertEquals(List.of("new-t1"), chips.allChipIds());
        assertEquals(0, chips.stats().chipsStale());
    }

    @Test
    void replacementReadyWithinTheWaitIsReturned() throws Exception {
        engine.search(staleListing(List.of("t1")));
        engine.create("t1", "new-t1");

        ResolvedChips chips = resolveServingStale(resolver, 5_000);

        assertEquals(List.of("new-t1"), chips.allChipIds());
        assertEquals(0, chips.stats().chipsStale());
        assertEquals(1, chips.stats().chipsEvicted());
        assertEquals(List.of("old-t1"), engine.deletes);
    }

    @Test
    void staleChipIsReturnedWhenItsReplacementFailsToBuild() throws Exception {
        engine.search(staleListing(List.of("t1")));

        ResolvedChips chips = resolveServingStale(resolver, 5_000);

        assertEquals(List.of("old-t1"), chips.allChipIds());
        assertEquals(1, chips.stats().chipsStale());
        assertEquals(1, engine.creates.size());
        assertEquals(List.of(), engine.deletes);
    }

    @Test
    void staleChipOfASourceThatIsNowEmptyIsDeletedAndNotReturned() throws Exception {
        engine.search(staleListing(List.of("t1")));
        engine.emptySource("t1");

        ResolvedChips chips = resolveServingStale(resolver, 5_000);

        assertEquals(List.of(), chips.allChipIds());
        assertEquals(0, chips.stats().chipsStale());
        assertEquals(List.of("old-t1"), engine.deletes);
    }

    @Test
    void chipThisResolverCreatedIsReplacedOnceItIsStale() throws Exception {
        engine.search(ScriptedEngine.NO_CHIPS);
        engine.create("t1", "old-t1");
        assertEquals(List.of("old-t1"),
                resolve(resolver, Set.of("t1"), Map.of("schema_version", "v1")).allChipIds());

        engine.create("t1", "new-t1");
        engine.search(staleListing(List.of("t1")));
        ResolvedChips chips = resolve(resolver, Set.of("t1"), V2);

        assertEquals(List.of("new-t1"), chips.allChipIds());
        assertEquals(1, chips.stats().chipsCreated());
        assertEquals(List.of("old-t1"), engine.deletes);
        assertEquals(2, engine.creates.size());
    }
}
