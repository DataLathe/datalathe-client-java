package com.datalathe.client;

import com.datalathe.client.results.DatalatheStreamingResultSet;
import com.datalathe.client.types.*;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.*;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

public class DatalatheClient {
    private static final Logger logger = LogManager.getLogger(DatalatheClient.class);

    /**
     * How long an idle pooled connection is kept before it is evicted.
     *
     * <p>A load balancer or reverse proxy in front of the engine closes idle
     * connections on its own schedule, and does so without telling the client.
     * A pooled connection that outlives the proxy's idle timeout is dead but
     * still looks reusable, so the next request written to it blocks until
     * {@code readTimeout} expires: five minutes of apparent hang with nothing
     * reaching the engine.</p>
     *
     * <p>OkHttp's own default is five minutes, which collides exactly with a
     * common proxy setting. Thirty seconds sits below every default we have
     * seen (AWS load balancers ship with sixty), so the pool always discards a
     * connection before the far end does.</p>
     */
    private static final long IDLE_CONNECTION_KEEP_ALIVE_SECONDS = 30;

    /**
     * Covers the requests one engine admits at once by default (32 report
     * queries, 8 AI requests, 4 chip queries) with room for catalog calls.
     */
    private static final int MAX_IDLE_CONNECTIONS = 64;

    /**
     * Default read timeout for catalog calls: chip search, chip lookup, ingest
     * job status, connection and license status, and tag writes. The engine
     * answers these in milliseconds. A call that gets no response in this time
     * is sent once more, and a second timeout is thrown as
     * {@link java.net.SocketTimeoutException}. Stagings, reports, and AI
     * requests keep the five-minute read timeout.
     */
    public static final Duration DEFAULT_CATALOG_TIMEOUT = Duration.ofSeconds(5);

    /** Header carrying the caller's correlation ID; see {@link #withCorrelationId}. */
    public static final String CORRELATION_ID_HEADER = "X-Correlation-ID";
    private static final Pattern CORRELATION_ID_PATTERN = Pattern.compile("[A-Za-z0-9._:-]{1,128}");
    private final String baseUrl;
    private final Map<String, String> defaultHeaders;
    private final OkHttpClient client;
    private final ObjectMapper objectMapper;
    private final MediaType JSON = MediaType.parse("application/json; charset=utf-8");

    /**
     * Constructs a client without any default headers. Equivalent to
     * {@code new DatalatheClient(baseUrl, Collections.emptyMap())}.
     *
     * <p>This constructor is backward compatible with the previous
     * Lombok-generated single-arg constructor, so customer code calling
     * {@code new DatalatheClient(url)} continues to work unchanged.</p>
     *
     * @param baseUrl the datalathe engine base URL (e.g. {@code http://host:3000})
     */
    public DatalatheClient(String baseUrl) {
        this(baseUrl, Collections.emptyMap());
    }

    /**
     * Constructs a client that adds the given headers to every outbound
     * HTTP request. Headers are applied via an OkHttp {@link okhttp3.Interceptor}
     * and take effect on ALL calls this client makes, including
     * {@code get}, {@code post}, {@code put}, {@code delete}, and the
     * hand-built {@link Request.Builder} in {@link #searchChips}.
     *
     * <p>Passing {@link Collections#emptyMap()} is equivalent to the
     * single-arg constructor — no Interceptor is added when the map is
     * empty.</p>
     *
     * <p>The map is defensively copied via {@link Map#copyOf}, so
     * later mutations to the caller's map do not affect this client.</p>
     *
     * @param baseUrl        the datalathe engine base URL
     * @param defaultHeaders headers to apply to every outbound request;
     *                       pass an empty map for none
     */
    public DatalatheClient(String baseUrl, Map<String, String> defaultHeaders) {
        this(baseUrl, defaultHeaders, RetryConfig.DEFAULT);
    }

    /**
     * Constructs a client with default headers and explicit retry behavior.
     *
     * <p>By default the client transparently retries HTTP 429 responses,
     * and HTTP 503 responses whose {@code Retry-After} is at most 30
     * seconds (up to 3 retries, honoring {@code Retry-After}); pass
     * {@link RetryConfig#DISABLED} to surface them immediately, or a custom
     * {@link RetryConfig} to tune the retry count and backoff.</p>
     *
     * @param baseUrl        the datalathe engine base URL
     * @param defaultHeaders headers to apply to every outbound request;
     *                       pass an empty map for none
     * @param retryConfig    429 and 503 retry behavior; see {@link RetryConfig}
     */
    public DatalatheClient(String baseUrl, Map<String, String> defaultHeaders, RetryConfig retryConfig) {
        this(baseUrl, defaultHeaders, retryConfig, DEFAULT_CATALOG_TIMEOUT);
    }

    /**
     * Constructs a client with an explicit read timeout for catalog calls.
     *
     * @param baseUrl        the datalathe engine base URL (e.g. {@code http://host:3000})
     * @param defaultHeaders headers to send on every request (may be empty, must not be null)
     * @param retryConfig    429 and 503 retry behavior; see {@link RetryConfig}
     * @param catalogTimeout read timeout for catalog calls; see
     *                       {@link #DEFAULT_CATALOG_TIMEOUT}. {@code null}, zero, or
     *                       negative leaves them on the five-minute read timeout
     *                       with no retry.
     */
    public DatalatheClient(String baseUrl, Map<String, String> defaultHeaders, RetryConfig retryConfig,
            Duration catalogTimeout) {
        this(baseUrl, defaultHeaders, retryConfig, catalogTimeout, null);
    }

    /**
     * Constructs a client that keeps its connections in the given pool.
     *
     * <p>Use this to share one pool between clients, or to keep idle
     * connections longer than the default 30 seconds. Keep the pool's
     * keep-alive below the idle timeout of every load balancer or proxy
     * between this client and the engine; see
     * <a href="https://github.com/DataLathe/datalathe-client-java#connections-and-proxies">Connections
     * and proxies</a>.</p>
     *
     * @param baseUrl        the datalathe engine base URL (e.g. {@code http://host:3000})
     * @param defaultHeaders headers to send on every request (may be empty, must not be null)
     * @param retryConfig    429 and 503 retry behavior; see {@link RetryConfig}
     * @param catalogTimeout read timeout for catalog calls; see
     *                       {@link #DatalatheClient(String, Map, RetryConfig, Duration)}
     * @param connectionPool the pool to use as is; {@code null} for the default
     *                       pool of up to 64 idle connections, each kept for 30 seconds
     */
    public DatalatheClient(String baseUrl, Map<String, String> defaultHeaders, RetryConfig retryConfig,
            Duration catalogTimeout, ConnectionPool connectionPool) {
        this.baseUrl = baseUrl;
        this.defaultHeaders = Map.copyOf(defaultHeaders);

        OkHttpClient.Builder builder = new OkHttpClient.Builder()
                .connectionPool(connectionPool != null ? connectionPool
                        : new ConnectionPool(MAX_IDLE_CONNECTIONS, IDLE_CONNECTION_KEEP_ALIVE_SECONDS,
                                TimeUnit.SECONDS))
                .connectTimeout(30, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.MINUTES)
                .writeTimeout(30, TimeUnit.SECONDS);

        if (!this.defaultHeaders.isEmpty()) {
            builder.addInterceptor(chain -> {
                Request.Builder rb = chain.request().newBuilder();
                for (Map.Entry<String, String> e : this.defaultHeaders.entrySet()) {
                    rb.header(e.getKey(), e.getValue());
                }
                return chain.proceed(rb.build());
            });
        }

        if (retryConfig != null && retryConfig.isEnabled() && retryConfig.getMaxRetries() > 0) {
            builder.addInterceptor(new RetryInterceptor(retryConfig));
        }

        if (catalogTimeout != null && !catalogTimeout.isZero() && !catalogTimeout.isNegative()) {
            builder.addInterceptor(new QuickCallInterceptor(catalogTimeout));
        }

        this.client = builder.build();
        this.objectMapper = new ObjectMapper()
                .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    }

    /**
     * Copies {@code base} onto a different HTTP client. The copy keeps the base
     * URL, default headers and JSON mapper; the HTTP client is what carries any
     * per-request behavior such as a correlation ID. Subclasses use this from
     * their {@link #copyWith} override.
     */
    protected DatalatheClient(DatalatheClient base, OkHttpClient client) {
        this.baseUrl = base.baseUrl;
        this.defaultHeaders = base.defaultHeaders;
        this.client = client;
        this.objectMapper = base.objectMapper;
    }

    /**
     * Returns a client that sends {@code X-Correlation-ID: correlationId} on every
     * request, so the engine tags all of its logs, the ingest jobs and the chips
     * those requests create with it. The copy shares this client's connection
     * pool and is cheap to create per request:
     *
     * <pre>{@code
     * DatalatheClient c = client.withCorrelationId(MDC.get("CorrelationId"));
     * }</pre>
     *
     * <p>Valid IDs match {@code [A-Za-z0-9._:-]{1,128}} (UUIDs pass). A null or
     * blank ID returns this client unchanged; an invalid one logs a warning and
     * also returns this client unchanged, and the engine generates an ID.
     * Never throws.</p>
     *
     * <p>The copy is built by {@link #copyWith}, so a subclass that overrides
     * it keeps its own behavior in the copy.</p>
     */
    public DatalatheClient withCorrelationId(String correlationId) {
        if (correlationId == null || correlationId.isBlank()) {
            return this;
        }
        if (!CORRELATION_ID_PATTERN.matcher(correlationId).matches()) {
            logger.warn("Ignoring correlation ID that does not match {}; the engine will generate one",
                    CORRELATION_ID_PATTERN.pattern());
            return this;
        }
        OkHttpClient scoped = client.newBuilder()
                .addInterceptor(chain -> chain.proceed(chain.request().newBuilder()
                        .header(CORRELATION_ID_HEADER, correlationId)
                        .build()))
                .build();
        return copyWith(scoped);
    }

    /**
     * Builds the copy that {@link #withCorrelationId} returns. A subclass that
     * overrides client methods overrides this too and returns an instance of
     * itself through the protected copy constructor, otherwise the copy is a
     * plain {@code DatalatheClient} and the overrides are lost on it.
     *
     * @param httpClient the HTTP client the copy sends requests with
     */
    protected DatalatheClient copyWith(OkHttpClient httpClient) {
        return new DatalatheClient(this, httpClient);
    }

    OkHttpClient httpClient() {
        return client;
    }

    /**
     * Creates a chip from a source request
     *
     * @param sourceName The name of the source database
     * @param query      The SQL query to execute
     * @param tableName  The name of the table
     * @return The chip ID
     * @throws IOException if the API call fails
     */
    public String createChip(String sourceName, String query, String tableName) throws IOException {
        return createChip(sourceName, query, tableName, null);
    }

    /**
     * Creates a chip from a source request with partition configuration
     *
     * @param sourceName The name of the source database
     * @param query      The SQL query to execute
     * @param tableName  The name of the table
     * @param partition  Optional partition configuration
     * @return The chip ID
     * @throws IOException if the API call fails
     */
    public String createChip(String sourceName, String query, String tableName,
            ChipSource.Partition partition) throws IOException {
        return createChip(sourceName, query, tableName, partition, null);
    }

    /**
     * Creates a chip from a source request with partition and column replace
     * configuration
     *
     * @param sourceName    The name of the source database
     * @param query         The SQL query to execute
     * @param tableName     The name of the table
     * @param partition     Optional partition configuration
     * @param columnReplace Optional column rename map (old name -> new name)
     * @return The chip ID
     * @throws IOException if the API call fails
     */
    public String createChip(String sourceName, String query, String tableName,
            ChipSource.Partition partition,
            Map<String, String> columnReplace) throws IOException {
        return createChip(sourceName, query, tableName, partition, columnReplace, null);
    }

    /**
     * Creates a chip from a source request with partition, column replace, and S3
     * storage configuration
     *
     * @param sourceName    The name of the source database
     * @param query         The SQL query to execute
     * @param tableName     The name of the table
     * @param partition     Optional partition configuration
     * @param columnReplace Optional column rename map (old name -> new name)
     * @param storageConfig Optional S3 storage configuration (bucket, prefix, TTL)
     * @return The chip ID
     * @throws IOException if the API call fails
     */
    public String createChip(String sourceName, String query, String tableName,
            ChipSource.Partition partition,
            Map<String, String> columnReplace,
            S3StorageConfig storageConfig) throws IOException {
        CreateChipRequest request = new CreateChipRequest();
        request.setSourceType(SourceType.MYSQL);
        request.setSource(ChipSource.builder()
                .databaseName(sourceName)
                .tableName(tableName)
                .query(query)
                .partition(partition)
                .columnReplace(columnReplace)
                .build());
        request.setStorageConfig(storageConfig);
        CreateChipResponse response = post("/lathe/stage/data", request, CreateChipResponse.class);
        if (response.getError() != null) {
            throw new IOException("Failed to stage data: " + response.getError());
        }
        return response.getChipId();
    }

    /**
     * Creates a chip from a pre-built Source object.
     * The Source must have sourceType set. If storageConfig is set on the Source,
     * it will be used.
     *
     * @param source The fully configured source
     * @return The chip ID
     * @throws IOException              if the API call fails
     * @throws IllegalArgumentException if sourceType is not set on the source
     */
    public String createChip(ChipSource source) throws IOException {
        return createChip(source, null);
    }

    /**
     * Creates a chip from a pre-built Source object with an optional chip ID.
     * The Source must have sourceType set. If storageConfig is set on the Source,
     * it will be used.
     *
     * @param source The fully configured source
     * @param chipId Optional chip ID to use
     * @return The chip ID
     * @throws IOException              if the API call fails
     * @throws IllegalArgumentException if sourceType is not set on the source
     */
    public String createChip(ChipSource source, String chipId) throws IOException {
        return createChip(source, chipId, null);
    }

    /**
     * Creates a chip from a pre-built Source object with optional chip ID and tags.
     * Tags are applied atomically with chip creation.
     *
     * @param source The fully configured source
     * @param chipId Optional chip ID to use
     * @param tags   Optional tags to apply atomically with creation
     * @return The chip ID
     * @throws IOException              if the API call fails
     * @throws IllegalArgumentException if sourceType is not set on the source
     */
    public String createChip(ChipSource source, String chipId, Map<String, String> tags) throws IOException {
        return createChip(source, chipId, tags, null);
    }

    /**
     * Creates a chip and, when {@code series} is set, publishes it into that
     * series. The engine needs a chip manager for a series publish.
     *
     * <p>A subclass that overrides the three-argument {@code createChip} to
     * observe creates must override this method too: {@link
     * com.datalathe.client.resolver.ChipResolver} calls it directly when a
     * series is configured.</p>
     *
     * @param source The fully configured source
     * @param chipId Optional chip ID to use
     * @param tags   Optional tags to apply atomically with creation
     * @param series Optional series to publish the chip into
     * @return The chip ID
     * @throws IOException              if the API call fails
     * @throws IllegalArgumentException if sourceType is not set on the source
     */
    public String createChip(ChipSource source, String chipId, Map<String, String> tags,
                             SeriesRef series) throws IOException {
        if (source.getSourceType() == null) {
            throw new IllegalArgumentException("sourceType must be set on the Source");
        }
        CreateChipRequest request = new CreateChipRequest();
        request.setSourceType(source.getSourceType());
        request.setSource(source);
        request.setChipId(chipId);
        request.setStorageConfig(source.getStorageConfig());
        request.setTags(tags);
        request.setFailIfEmpty(source.getFailIfEmpty());
        request.setSeries(series);
        CreateChipResponse response = post("/lathe/stage/data", request, CreateChipResponse.class);
        if (response.getError() != null) {
            throw new IOException("Failed to stage data: " + response.getError());
        }
        return response.getChipId();
    }

    /**
     * Creates chips from a list of pre-built Source objects.
     * Each Source must have sourceType set. If storageConfig is set on a Source, it
     * will be used.
     *
     * @param sources List of fully configured sources
     * @return List of chip IDs
     * @throws IOException              if any API call fails
     * @throws IllegalArgumentException if sourceType is not set on any source
     */
    public List<String> createChips(List<ChipSource> sources) throws IOException {
        return createChips(sources, null);
    }

    /**
     * Creates chips from a list of pre-built Source objects with an optional shared
     * chip ID.
     * Each Source must have sourceType set. If storageConfig is set on a Source, it
     * will be used.
     *
     * @param sources List of fully configured sources
     * @param chipId  Optional chip ID to use for all sources
     * @return List of chip IDs
     * @throws IOException              if any API call fails
     * @throws IllegalArgumentException if sourceType is not set on any source
     */
    public List<String> createChips(List<ChipSource> sources, String chipId) throws IOException {
        List<String> chipIds = new ArrayList<>();
        for (ChipSource source : sources) {
            if (source.getSourceType() == null) {
                throw new IllegalArgumentException("sourceType must be set on each Source");
            }
            CreateChipRequest request = new CreateChipRequest();
            request.setSourceType(source.getSourceType());
            request.setSource(source);
            request.setChipId(chipId);
            request.setStorageConfig(source.getStorageConfig());
            request.setFailIfEmpty(source.getFailIfEmpty());
            CreateChipResponse response = post("/lathe/stage/data", request, CreateChipResponse.class);
            if (response.getError() != null) {
                throw new IOException("Failed to stage data: " + response.getError());
            }
            chipIds.add(response.getChipId());
        }
        return chipIds;
    }

    /**
     * Creates a chip from a file source (CSV, Parquet, etc.)
     *
     * @param filePath  Path to the file on the server
     * @param tableName Optional table name for the chip
     * @return The chip ID
     * @throws IOException if the API call fails
     */
    public String createChipFromFile(String filePath, String tableName) throws IOException {
        return createChipFromFile(filePath, tableName, null);
    }

    /**
     * Creates a chip from a file source with partition configuration
     *
     * @param filePath  Path to the file on the server
     * @param tableName Optional table name for the chip
     * @param partition Optional partition configuration
     * @return The chip ID
     * @throws IOException if the API call fails
     */
    public String createChipFromFile(String filePath, String tableName,
            ChipSource.Partition partition) throws IOException {
        return createChipFromFile(filePath, tableName, partition, null);
    }

    /**
     * Creates a chip from a file source with partition and column replace
     * configuration
     *
     * @param filePath      Path to the file on the server
     * @param tableName     Optional table name for the chip
     * @param partition     Optional partition configuration
     * @param columnReplace Optional column rename map (old name -> new name)
     * @return The chip ID
     * @throws IOException if the API call fails
     */
    public String createChipFromFile(String filePath, String tableName,
            ChipSource.Partition partition,
            Map<String, String> columnReplace) throws IOException {
        return createChipFromFile(filePath, tableName, partition, columnReplace, null);
    }

    /**
     * Creates a chip from a file source with partition, column replace, and S3
     * storage configuration
     *
     * @param filePath      Path to the file on the server
     * @param tableName     Optional table name for the chip
     * @param partition     Optional partition configuration
     * @param columnReplace Optional column rename map (old name -> new name)
     * @param storageConfig Optional S3 storage configuration (bucket, prefix, TTL)
     * @return The chip ID
     * @throws IOException if the API call fails
     */
    public String createChipFromFile(String filePath, String tableName,
            ChipSource.Partition partition,
            Map<String, String> columnReplace,
            S3StorageConfig storageConfig) throws IOException {
        CreateChipRequest request = new CreateChipRequest();
        request.setSourceType(SourceType.FILE);
        request.setSource(ChipSource.builder()
                .filePath(filePath)
                .tableName(tableName)
                .partition(partition)
                .columnReplace(columnReplace)
                .build());
        request.setStorageConfig(storageConfig);
        CreateChipResponse response = post("/lathe/stage/data", request, CreateChipResponse.class);
        if (response.getError() != null) {
            throw new IOException("Failed to stage file: " + response.getError());
        }
        return response.getChipId();
    }

    /**
     * Creates a new chip from an S3 object (CSV, Parquet, etc.).
     *
     * @param s3Path    S3 URI (e.g. s3://bucket/path/file.csv)
     * @param tableName Optional table name for the chip
     * @return The chip ID
     * @throws IOException if the API call fails
     */
    public String createChipFromS3(String s3Path, String tableName) throws IOException {
        return createChipFromS3(s3Path, tableName, null, null, null);
    }

    /**
     * Creates a new chip from an S3 object with full options.
     *
     * @param s3Path        S3 URI (e.g. s3://bucket/path/file.csv)
     * @param tableName     Optional table name for the chip
     * @param columnReplace Optional column renaming map
     * @param storageConfig Optional S3 storage configuration for the created chip
     * @return The chip ID
     * @throws IOException if the API call fails
     */
    public String createChipFromS3(String s3Path, String tableName,
            Map<String, String> columnReplace,
            S3StorageConfig storageConfig) throws IOException {
        return createChipFromS3(s3Path, tableName, null, columnReplace, storageConfig);
    }

    /**
     * Creates a new chip from an S3 object, optionally partitioned by a column.
     *
     * @param s3Path        S3 URI (e.g. s3://bucket/path/file.csv)
     * @param tableName     Optional table name for the chip
     * @param partition     Optional partition configuration — splits the object
     *                      into one sub-chip per distinct value of a column
     * @param columnReplace Optional column renaming map
     * @param storageConfig Optional S3 storage configuration for the created chip
     * @return The chip ID
     * @throws IOException if the API call fails
     */
    public String createChipFromS3(String s3Path, String tableName,
            ChipSource.Partition partition,
            Map<String, String> columnReplace,
            S3StorageConfig storageConfig) throws IOException {
        CreateChipRequest request = new CreateChipRequest();
        request.setSourceType(SourceType.S3);
        request.setSource(ChipSource.builder()
                .s3Path(s3Path)
                .tableName(tableName)
                .partition(partition)
                .columnReplace(columnReplace)
                .build());
        request.setStorageConfig(storageConfig);
        CreateChipResponse response = post("/lathe/stage/data", request, CreateChipResponse.class);
        if (response.getError() != null) {
            throw new IOException("Failed to create chip from S3: " + response.getError());
        }
        return response.getChipId();
    }

    /**
     * Creates a new chip from existing chip(s) as the data source.
     *
     * @param sourceChipIds The chip ID(s) to use as source data
     * @param query         Optional SQL query to transform the data (runs against
     *                      source chip tables)
     * @param tableName     Optional table name for the new chip
     * @return The chip ID
     * @throws IOException if the API call fails
     */
    public String createChipFromChip(List<String> sourceChipIds, String query, String tableName) throws IOException {
        return createChipFromChip(sourceChipIds, query, tableName, null);
    }

    /**
     * Creates a new chip from existing chip(s) with S3 storage configuration.
     *
     * @param sourceChipIds The chip ID(s) to use as source data
     * @param query         Optional SQL query to transform the data (runs against
     *                      source chip tables)
     * @param tableName     Optional table name for the new chip
     * @param storageConfig Optional S3 storage configuration (bucket, prefix, TTL)
     * @return The chip ID
     * @throws IOException if the API call fails
     */
    public String createChipFromChip(List<String> sourceChipIds, String query, String tableName,
            S3StorageConfig storageConfig) throws IOException {
        CreateChipRequest request = new CreateChipRequest();
        request.setSourceType(SourceType.CHIP);
        request.setSource(ChipSource.builder()
                .sourceChipIds(sourceChipIds)
                .query(query)
                .tableName(tableName)
                .build());
        request.setStorageConfig(storageConfig);
        CreateChipResponse response = post("/lathe/stage/data", request, CreateChipResponse.class);
        if (response.getError() != null) {
            throw new IOException("Failed to create chip from chip: " + response.getError());
        }
        return response.getChipId();
    }

    // --- Async ingest ---

    /**
     * Submits a chip-creating ingest to run asynchronously. Returns as soon
     * as the engine accepts the job; use {@link #waitForIngest} or
     * {@link #getIngestJob} to track progress.
     *
     * @param source The fully configured source
     * @return A handle with the job ID and the chip ID being created
     * @throws IOException              if the API call fails (400 when the
     *                                  engine has no chip-manager configured,
     *                                  429 when the job queue is full)
     * @throws IllegalArgumentException if sourceType is not set on the source
     */
    public IngestJobHandle createChipAsync(ChipSource source) throws IOException {
        return createChipAsync(source, null);
    }

    /**
     * Submits an asynchronous chip-creating ingest with an optional chip ID.
     *
     * @param source The fully configured source
     * @param chipId Optional chip ID to use
     * @return A handle with the job ID and the chip ID being created
     * @throws IOException              if the API call fails
     * @throws IllegalArgumentException if sourceType is not set on the source
     */
    public IngestJobHandle createChipAsync(ChipSource source, String chipId) throws IOException {
        return createChipAsync(source, chipId, null);
    }

    /**
     * Submits an asynchronous chip-creating ingest with optional chip ID and
     * tags. Tags are applied atomically with chip creation.
     *
     * @param source The fully configured source
     * @param chipId Optional chip ID to use
     * @param tags   Optional tags to apply atomically with creation
     * @return A handle with the job ID and the chip ID being created
     * @throws IOException              if the API call fails
     * @throws IllegalArgumentException if sourceType is not set on the source
     */
    public IngestJobHandle createChipAsync(ChipSource source, String chipId, Map<String, String> tags)
            throws IOException {
        return createChipAsync(source, chipId, tags, null);
    }

    /**
     * Submits an asynchronous chip-creating ingest and, when {@code series} is
     * set, publishes the chip into that series. With {@link SeriesRef#held},
     * the chip stays out of the series until {@link #publishToSeries}.
     *
     * @param source The fully configured source
     * @param chipId Optional chip ID to use
     * @param tags   Optional tags to apply atomically with creation
     * @param series Optional series to publish the chip into
     * @return A handle with the job ID and the chip ID being created
     * @throws IOException              if the API call fails
     * @throws IllegalArgumentException if sourceType is not set on the source
     */
    public IngestJobHandle createChipAsync(ChipSource source, String chipId, Map<String, String> tags,
                                           SeriesRef series) throws IOException {
        return createChipAsync(source, chipId, tags, series, null);
    }

    /**
     * Submits an asynchronous chip-creating ingest in the given queue lane.
     * Use {@link IngestPriority#LOW} for background builds that nobody waits
     * on, so builds a caller is waiting for run first.
     *
     * @param source   The fully configured source
     * @param chipId   Optional chip ID to use
     * @param tags     Optional tags to apply atomically with creation
     * @param series   Optional series to publish the chip into
     * @param priority Optional queue lane; {@code null} means normal
     * @return A handle with the job ID and the chip ID being created
     * @throws IOException              if the API call fails
     * @throws IllegalArgumentException if sourceType is not set on the source
     */
    public IngestJobHandle createChipAsync(ChipSource source, String chipId, Map<String, String> tags,
                                           SeriesRef series, IngestPriority priority) throws IOException {
        if (source.getSourceType() == null) {
            throw new IllegalArgumentException("sourceType must be set on the Source");
        }
        CreateChipRequest request = new CreateChipRequest();
        request.setSourceType(source.getSourceType());
        request.setSource(source);
        request.setChipId(chipId);
        request.setStorageConfig(source.getStorageConfig());
        request.setTags(tags);
        request.setFailIfEmpty(source.getFailIfEmpty());
        request.setSeries(series);
        request.setPriority(priority);
        request.setAsync(true);
        return post("/lathe/stage/data", request, IngestJobHandle.class);
    }

    /**
     * Publishes a chip that was created with {@link SeriesRef#held} into its
     * series. Safe to repeat: a chip that is already published returns the
     * outcome {@code already_published}.
     *
     * @param chipId The held chip
     * @return The series, the version, and the outcome
     * @throws IOException if the API call fails, including a chip without a
     *                     held version and a schema that the series refuses
     */
    public SeriesPublishResult publishToSeries(String chipId) throws IOException {
        return post(
                "/lathe/chips/" + URLEncoder.encode(chipId, StandardCharsets.UTF_8) + "/series/publish",
                Map.of(),
                SeriesPublishResult.class);
    }

    /**
     * Fetches the current status of an asynchronous ingest job.
     *
     * @param jobId The job ID returned by {@link #createChipAsync}
     * @return The job status record
     * @throws IOException if the API call fails
     */
    public IngestJob getIngestJob(String jobId) throws IOException {
        return getQuick("/lathe/jobs/" + URLEncoder.encode(jobId, StandardCharsets.UTF_8), IngestJob.class);
    }

    /**
     * Lists all asynchronous ingest jobs.
     */
    public List<IngestJob> listIngestJobs() throws IOException {
        return listIngestJobs(null);
    }

    /**
     * Lists asynchronous ingest jobs, optionally filtered by status.
     *
     * @param status Optional status filter — one of {@code queued},
     *               {@code running}, {@code succeeded}, {@code failed},
     *               {@code cancelled}
     * @return The matching jobs
     * @throws IOException if the API call fails
     */
    public List<IngestJob> listIngestJobs(String status) throws IOException {
        String path = "/lathe/jobs";
        if (status != null) {
            path += "?status=" + URLEncoder.encode(status, StandardCharsets.UTF_8);
        }
        return Arrays.asList(get(path, IngestJob[].class));
    }

    /**
     * Resumes a failed ingest job from its last committed chunk.
     *
     * @param jobId The job ID to resume
     * @return A handle with the job ID and chip ID
     * @throws IOException if the API call fails (409 when the job is still
     *                     running, 422 when it is not resumable)
     */
    public IngestJobHandle resumeIngestJob(String jobId) throws IOException {
        return post("/lathe/jobs/" + URLEncoder.encode(jobId, StandardCharsets.UTF_8) + "/resume",
                new HashMap<>(), IngestJobHandle.class);
    }

    /**
     * Polls an asynchronous ingest job until it reaches a terminal state. A
     * failed job that an engine can still continue ({@link IngestJob#getResumable})
     * isn't terminal: the wait goes on until the job succeeds, fails for good,
     * or the timeout elapses.
     *
     * @param jobId        The job ID returned by {@link #createChipAsync}
     * @param pollInterval How long to wait between status checks
     * @param timeout      Maximum total time to wait
     * @return The final job record when the job succeeds
     * @throws IngestFailedException if the job ends {@code failed} with no
     *                               resume possible, or {@code cancelled};
     *                               carries the job's error
     * @throws IOException           if polling fails or the timeout elapses
     * @throws InterruptedException  if the polling thread is interrupted
     */
    public IngestJob waitForIngest(String jobId, Duration pollInterval, Duration timeout)
            throws IOException, InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (true) {
            IngestJob job = getIngestJob(jobId);
            IngestJobStatus status = job.getStatus();
            if (status == IngestJobStatus.SUCCEEDED) {
                return job;
            }
            boolean resumable = status == IngestJobStatus.FAILED && Boolean.TRUE.equals(job.getResumable());
            if (status != null && status.isTerminal() && !resumable) {
                throw new IngestFailedException(jobId, status, job.getError());
            }
            if (System.nanoTime() >= deadline) {
                throw new IOException("Timed out waiting for ingest job " + jobId + " after " + timeout);
            }
            Thread.sleep(pollInterval.toMillis());
        }
    }

    /**
     * Deletes a chip and its associated data (local files and S3 objects).
     *
     * @param chipId The ID of the chip to delete
     * @throws IOException if the API call fails
     */
    public void deleteChip(String chipId) throws IOException {
        httpDelete("/lathe/chips/" + URLEncoder.encode(chipId, StandardCharsets.UTF_8));
    }

    // --- Connection management ---

    /**
     * Lists all database connections (passwords excluded).
     */
    public List<ConnectionInfo> listConnections() throws IOException {
        return Arrays.asList(get("/lathe/connections", ConnectionInfo[].class));
    }

    /**
     * Creates or updates a database connection.
     */
    public ConnectionInfo upsertConnection(String alias, String host, String port, String database, String user,
            String password) throws IOException {
        Map<String, String> body = new HashMap<>();
        body.put("host", host);
        body.put("port", port);
        body.put("database", database);
        body.put("user", user);
        body.put("password", password);

        return put("/lathe/connections/" + URLEncoder.encode(alias, StandardCharsets.UTF_8), body,
                ConnectionInfo.class);
    }

    /**
     * Deletes a database connection.
     */
    public void deleteConnection(String alias) throws IOException {
        httpDelete("/lathe/connections/" + URLEncoder.encode(alias, StandardCharsets.UTF_8));
    }

    /**
     * Tests a database connection by attempting a MySQL attach in the engine.
     */
    public ConnectionInfo testConnection(String alias) throws IOException {
        return post("/lathe/connections/" + URLEncoder.encode(alias, StandardCharsets.UTF_8) + "/test",
                new HashMap<>(), ConnectionInfo.class);
    }

    // --- Database inspection ---

    /**
     * Returns the list of databases available in the engine.
     */
    public List<DatabaseInfo> getDatabases() throws IOException {
        return Arrays.asList(get("/lathe/stage/databases", DatabaseInfo[].class));
    }

    /**
     * Returns the schema (tables and columns) for a given database.
     */
    public List<DatabaseColumn> getDatabaseSchema(String databaseName) throws IOException {
        return Arrays.asList(get("/lathe/stage/schema/" + URLEncoder.encode(databaseName, StandardCharsets.UTF_8),
                DatabaseColumn[].class));
    }

    // --- Chip listing ---

    /**
     * Returns all chips and their metadata.
     */
    public SearchChipsResponse listChips() throws IOException {
        return listChips(null, null);
    }

    /**
     * Returns a page of chips and their metadata.
     *
     * @param limit  Maximum number of chips to return, or null for no limit
     * @param offset Number of chips to skip, or null to start from the beginning
     * @return The page of chips; {@code totalCount} carries the unpaged total
     * @throws IOException if the API call fails
     */
    public SearchChipsResponse listChips(Integer limit, Integer offset) throws IOException {
        List<String> params = new ArrayList<>();
        if (limit != null) {
            params.add("limit=" + limit);
        }
        if (offset != null) {
            params.add("offset=" + offset);
        }
        String path = "/lathe/chips" + (params.isEmpty() ? "" : "?" + String.join("&", params));
        return get(path, SearchChipsResponse.class);
    }

    /**
     * Fetches a single chip (with sub-chips, metadata, and tags) by ID.
     *
     * @param chipId The chip ID to fetch.
     * @return The chip's sub-chips, metadata, and tags.
     * @throws ChipNotFoundException when the chip does not exist.
     * @throws IOException for other API failures.
     */
    public SearchChipsResponse getChip(String chipId) throws IOException {
        return getQuick("/lathe/chips/" + URLEncoder.encode(chipId, StandardCharsets.UTF_8),
                SearchChipsResponse.class);
    }

    /**
     * Gets a database connection by alias (password excluded).
     */
    public ConnectionInfo getConnection(String alias) throws IOException {
        return getQuick("/lathe/connections/" + URLEncoder.encode(alias, StandardCharsets.UTF_8),
                ConnectionInfo.class);
    }

    // --- License management ---

    /**
     * Gets the current license status.
     */
    public LicenseStatus getLicense() throws IOException {
        return getQuick("/lathe/license", LicenseStatus.class);
    }

    /**
     * Installs or updates the license key.
     */
    public LicenseStatus putLicense(String licenseKey) throws IOException {
        Map<String, String> body = new HashMap<>();
        body.put("license_key", licenseKey);
        return put("/lathe/license", body, LicenseStatus.class);
    }

    /**
     * Searches for chips by table name and/or partition value.
     *
     * @param tableName      Optional table name filter
     * @param partitionValue Optional partition value filter
     * @return The search response containing matched chips and metadata
     * @throws IOException if the API call fails
     */
    public SearchChipsResponse searchChips(String tableName, String partitionValue) throws IOException {
        return searchChips(tableName, partitionValue, null, null);
    }

    /**
     * Searches for chips by table name, partition value, and/or tag.
     *
     * @param tableName      Optional table name filter
     * @param partitionValue Optional partition value filter
     * @param tagKey         Tag key to filter by (requires tagValue)
     * @param tagValue       Tag value to filter by (requires tagKey)
     * @return The search response containing matched chips, metadata, and tags
     * @throws IOException if the API call fails
     */
    public SearchChipsResponse searchChips(String tableName, String partitionValue,
            String tagKey, String tagValue) throws IOException {
        return searchChips(tableName, partitionValue, tagKey, tagValue, null);
    }

    /**
     * Searches for chips by table name, partition value, tag, and/or the
     * correlation ID of the request that created them.
     *
     * @param tableName      Optional table name filter
     * @param partitionValue Optional partition value filter
     * @param tagKey         Tag key to filter by (requires tagValue)
     * @param tagValue       Tag value to filter by (requires tagKey)
     * @param correlationId  Optional correlation ID filter; see {@link #withCorrelationId}
     * @return The search response containing matched chips, metadata, and tags
     * @throws IOException if the API call fails
     */
    public SearchChipsResponse searchChips(String tableName, String partitionValue,
            String tagKey, String tagValue, String correlationId) throws IOException {
        String tag = (tagKey != null && tagValue != null) ? tagKey + ":" + tagValue : null;

        StringBuilder url = new StringBuilder(baseUrl).append("/lathe/chips/search");
        List<String> params = new ArrayList<>();
        if (tableName != null) {
            params.add("table_name=" + URLEncoder.encode(tableName, StandardCharsets.UTF_8));
        }
        if (partitionValue != null) {
            params.add("partition_value=" + URLEncoder.encode(partitionValue, StandardCharsets.UTF_8));
        }
        if (tag != null) {
            params.add("tag=" + URLEncoder.encode(tag, StandardCharsets.UTF_8));
        }
        if (correlationId != null) {
            params.add("correlation_id=" + URLEncoder.encode(correlationId, StandardCharsets.UTF_8));
        }
        if (!params.isEmpty()) {
            url.append("?").append(String.join("&", params));
        }

        Request httpRequest = QuickCallInterceptor.mark(new Request.Builder())
                .url(url.toString())
                .get()
                .build();

        logger.debug("Searching chips: {}", httpRequest.url());

        try (Response response = client.newCall(httpRequest).execute()) {
            String responseBody = response.body() != null ? response.body().string() : "";
            if (!response.isSuccessful()) {
                throw new IOException("Failed to search chips: " + response.code() + " " + responseBody);
            }
            return parseBody("GET", url.toString(), response.code(), responseBody, SearchChipsResponse.class);
        }
    }

    /**
     * Runs a single read-only SQL statement against the chips' raw catalogs
     * (engine 1.11+). Unlike report queries there is no view layer: the
     * statement sees every table inside the attached chips via
     * {@code <sub_chip_id>.main.<table>} (hyphens become underscores; an id
     * that doesn't start with a letter gets an {@code s_} prefix), including
     * staging leftovers.
     * Results are truncated at the engine's {@code max_result_rows} cap
     * ({@code truncated} flag).
     *
     * @param chipIds The chip IDs to query
     * @param query   The SQL statement to execute
     * @return The result columns, rows, and truncation flag
     * @throws ChipNotFoundException if a referenced chip is not available
     * @throws IOException           if the API call fails
     */
    public ChipQueryResult queryChips(List<String> chipIds, String query) throws IOException {
        return post("/lathe/chips/query", new ChipQueryRequest(chipIds, query), ChipQueryResult.class);
    }

    /**
     * Adds or updates tags on a chip. Existing keys have their values replaced.
     *
     * @param chipId The chip ID to tag
     * @param tags   Key-value pairs to set
     * @throws IOException if the API call fails
     */
    public void addChipTags(String chipId, Map<String, String> tags) throws IOException {
        Map<String, Object> body = new HashMap<>();
        body.put("tags", tags);

        Request httpRequest = QuickCallInterceptor.mark(new Request.Builder())
                .url(baseUrl + "/lathe/chips/" + URLEncoder.encode(chipId, StandardCharsets.UTF_8) + "/tags")
                .post(RequestBody.create(objectMapper.writeValueAsString(body), JSON))
                .build();

        logger.debug("Adding tags to chip: {}", chipId);

        try (Response response = client.newCall(httpRequest).execute()) {
            if (!response.isSuccessful()) {
                throw new IOException("Failed to add chip tags: " + response.code() + " " + response.body().string());
            }
        }
    }

    /**
     * Removes a tag from a chip by key.
     *
     * @param chipId The chip ID
     * @param key    The tag key to remove
     * @throws IOException if the API call fails
     */
    public void deleteChipTag(String chipId, String key) throws IOException {
        httpDelete("/lathe/chips/" + URLEncoder.encode(chipId, StandardCharsets.UTF_8)
                + "/tags/" + URLEncoder.encode(key, StandardCharsets.UTF_8));
    }

    /**
     * Extracts the list of table names referenced in a SQL query.
     *
     * @param query The SQL query to analyze
     * @return List of table names
     * @throws IOException if the API call fails
     */
    public List<String> extractTables(String query) throws IOException {
        ExtractTablesRequest request = new ExtractTablesRequest(query, null);
        ExtractTablesResponse response = post("/lathe/query/tables", request, ExtractTablesResponse.class);
        if (response.getError() != null) {
            throw new IOException("Failed to extract tables: " + response.getError());
        }
        return response.getTables();
    }

    /**
     * Extracts the list of table names referenced in a SQL query.
     * Optionally transforms the query from MySQL/MariaDB syntax to the engine's SQL dialect.
     *
     * @param query     The SQL query to analyze
     * @param transform When true, also returns the query transformed to the engine's SQL dialect
     *                  syntax
     * @return The response containing table names and optionally the transformed
     *         query
     * @throws IOException if the API call fails
     */
    public ExtractTablesResponse extractTablesWithTransform(String query, boolean transform)
            throws IOException {
        ExtractTablesRequest request = new ExtractTablesRequest(query, transform);
        ExtractTablesResponse response = post("/lathe/query/tables", request, ExtractTablesResponse.class);
        if (response.getError() != null) {
            throw new IOException("Failed to extract tables: " + response.getError());
        }
        return response;
    }

    /**
     * Executes queries against a list of chip IDs
     *
     * @param chipIds List of chip IDs to query
     * @param queries List of SQL queries to execute
     * @return Map of query index to Result
     * @throws IOException if the API call fails
     */
    public Map<Integer, GenerateReportResponse.Result> generateReport(List<String> chipIds,
            List<String> queries) throws IOException {
        return generateReport(chipIds, queries, null, null).getResults();
    }

    /**
     * Executes queries against a list of chip IDs with transform query support
     *
     * @param chipIds                List of chip IDs to query
     * @param queries                List of SQL queries to execute
     * @param transformQuery         If true, translate MariaDB-syntax queries
     *                               for the engine
     * @param returnTransformedQuery If true, include the transformed query in
     *                               results
     * @return GenerateReportResult containing results map and timing metadata
     * @throws IOException             if the API call fails
     * @throws DatalatheQueryException if a query fails at execution time
     */
    public GenerateReportResult generateReport(List<String> chipIds, List<String> queries,
            Boolean transformQuery, Boolean returnTransformedQuery) throws IOException {
        return generateReport(chipIds, queries, transformQuery, returnTransformedQuery, true);
    }

    /**
     * Executes queries against a list of chip IDs, with control over
     * query-error escalation.
     *
     * @param chipIds                List of chip IDs to query
     * @param queries                List of SQL queries to execute
     * @param transformQuery         If true, translate MariaDB-syntax queries
     *                               for the engine
     * @param returnTransformedQuery If true, include the transformed query in
     *                               results
     * @param raiseOnQueryError      If true, throw {@link DatalatheQueryException}
     *                               when a query fails at execution time; if
     *                               false, the failure stays on the entry's
     *                               {@code error} field
     * @return GenerateReportResult containing results map and timing metadata
     * @throws IOException             if the API call fails
     * @throws DatalatheQueryException if a query fails and raiseOnQueryError is true
     */
    public GenerateReportResult generateReport(List<String> chipIds, List<String> queries,
            Boolean transformQuery, Boolean returnTransformedQuery, boolean raiseOnQueryError)
            throws IOException {
        GenerateReportRequest request = new GenerateReportRequest();
        request.setSourceType(SourceType.CHIP);
        request.setQueryRequest(new GenerateReportRequest.Queries(queries));
        request.setChipIds(chipIds);
        request.setTransformQuery(transformQuery);
        request.setReturnTransformedQuery(returnTransformedQuery);

        GenerateReportResponse response = post("/lathe/report", request, GenerateReportResponse.class);

        Map<Integer, GenerateReportResponse.Result> results = new HashMap<>();
        if (response.getResult() != null) {
            for (Map.Entry<String, GenerateReportResponse.Result> entry : response
                    .getResult().entrySet()) {
                int idx = Integer.parseInt(entry.getKey());
                GenerateReportResponse.Result result = entry.getValue();
                results.put(idx, result);
            }
        }

        if (raiseOnQueryError) {
            Map<Integer, String> queryErrors = new HashMap<>();
            for (Map.Entry<Integer, GenerateReportResponse.Result> entry : results.entrySet()) {
                if (entry.getValue().getError() != null) {
                    queryErrors.put(entry.getKey(), entry.getValue().getError());
                }
            }
            if (!queryErrors.isEmpty()) {
                throw new DatalatheQueryException(queryErrors);
            }
        }

        return new GenerateReportResult(results, response.getTiming());
    }

    /**
     * Executes a single query against a list of chip IDs and streams the result
     * rows back incrementally over an NDJSON response, rather than buffering the
     * whole result in memory.
     *
     * <p>The returned {@link DatalatheStreamingResultSet} is forward-only
     * ({@link java.sql.ResultSet#TYPE_FORWARD_ONLY}); iterate it with
     * {@code while (rs.next()) { ... }}. It owns the live HTTP connection, so it
     * must be closed when done — use try-with-resources. Unlike the buffered
     * path, the server applies no {@code max_result_rows} cap to streamed
     * responses, so a partial download is the caller's memory concern.</p>
     *
     * <p>Only a single query is supported; the engine rejects multi-query
     * streaming with a 400, so this method rejects it client-side with an
     * {@link IllegalArgumentException}.</p>
     *
     * @param chipIds List of chip IDs to query
     * @param query   The single SQL query to execute
     * @return a forward-only streaming result set over the query's rows
     * @throws IOException              if the request fails before the first
     *                                  frame (4xx/5xx, including chip-not-found)
     * @throws IllegalArgumentException if more than one query is supplied
     */
    public DatalatheStreamingResultSet generateReportStream(List<String> chipIds, String query)
            throws IOException {
        return generateReportStream(chipIds, query, null, null);
    }

    /**
     * Streaming counterpart to {@link #generateReport}, with transform-query
     * support.
     *
     * @param chipIds                List of chip IDs to query
     * @param query                  The single SQL query to execute
     * @param transformQuery         If true, translate MariaDB-syntax queries
     *                               for the engine
     * @param returnTransformedQuery If true, the schema frame carries the
     *                               transformed query
     *                               ({@link DatalatheStreamingResultSet#getTransformedQuery()})
     * @return a forward-only streaming result set over the query's rows
     * @throws IOException              if the request fails before the first frame
     * @throws IllegalArgumentException if more than one query is supplied
     */
    public DatalatheStreamingResultSet generateReportStream(List<String> chipIds, String query,
            Boolean transformQuery, Boolean returnTransformedQuery) throws IOException {
        if (query == null) {
            throw new IllegalArgumentException("query must not be null");
        }

        GenerateReportRequest request = new GenerateReportRequest();
        request.setSourceType(SourceType.CHIP);
        request.setQueryRequest(new GenerateReportRequest.Queries(List.of(query)));
        request.setChipIds(chipIds);
        request.setTransformQuery(transformQuery);
        request.setReturnTransformedQuery(returnTransformedQuery);
        request.setStream(true);

        Request httpRequest = new Request.Builder()
                .url(baseUrl + "/lathe/report")
                .header("Accept", "application/x-ndjson")
                .post(RequestBody.create(objectMapper.writeValueAsString(request), JSON))
                .build();

        Response response = client.newCall(httpRequest).execute();
        if (!response.isSuccessful()) {
            String responseBody;
            try (Response r = response) {
                responseBody = r.body() != null ? r.body().string() : "";
            }
            throwForFailure("POST", "/lathe/report", response.code(), responseBody);
        }

        try {
            return new DatalatheStreamingResultSet(response);
        } catch (java.sql.SQLException e) {
            response.close();
            throw new IOException("Failed to open streaming report", e);
        }
    }

    /**
     * Convenience overload of {@link #generateReportStream(List, String)} that
     * rejects a multi-query list client-side, mirroring the engine's 400 for
     * streaming with more than one query.
     *
     * @param chipIds List of chip IDs to query
     * @param queries The queries; must contain exactly one entry
     * @return a forward-only streaming result set over the query's rows
     * @throws IOException              if the request fails before the first frame
     * @throws IllegalArgumentException if {@code queries} is not exactly one query
     */
    public DatalatheStreamingResultSet generateReportStream(List<String> chipIds, List<String> queries)
            throws IOException {
        if (queries == null || queries.size() != 1) {
            throw new IllegalArgumentException(
                    "Streaming reports support exactly one query; got "
                            + (queries == null ? 0 : queries.size()));
        }
        return generateReportStream(chipIds, queries.get(0), null, null);
    }

    // --- AI Credential methods ---

    /**
     * Creates a new AI credential. For bedrock (which requires a region) use
     * {@link #createAiCredential(CreateAiCredentialRequest)}.
     *
     * @param name         Display name for the credential
     * @param provider     AI provider — one of {@code "anthropic"}, {@code "openai"}, {@code "bedrock"}
     * @param apiKey       API key for the provider
     * @param defaultModel Required. Model to use when a request omits an override.
     * @return The created credential
     * @throws IOException if the API call fails
     */
    public AiCredential createAiCredential(String name, String provider, String apiKey,
            String defaultModel) throws IOException {
        return createAiCredential(CreateAiCredentialRequest.builder()
                .name(name)
                .provider(provider)
                .apiKey(apiKey)
                .defaultModel(defaultModel)
                .build());
    }

    /**
     * Creates a new AI credential from a pre-built request. Use this overload
     * when registering a {@code bedrock} credential that needs a region.
     *
     * @param request The credential creation request
     * @return The created credential
     * @throws IOException if the API call fails
     */
    public AiCredential createAiCredential(CreateAiCredentialRequest request) throws IOException {
        return post("/lathe/ai/credentials", request, AiCredential.class);
    }

    /**
     * Lists all AI credentials (API keys excluded).
     */
    public List<AiCredential> listAiCredentials() throws IOException {
        return Arrays.asList(get("/lathe/ai/credentials", AiCredential[].class));
    }

    /**
     * Deletes an AI credential.
     */
    public void deleteAiCredential(String credentialId) throws IOException {
        httpDelete("/lathe/ai/credentials/" + URLEncoder.encode(credentialId, StandardCharsets.UTF_8));
    }

    // --- AI Context methods ---

    /**
     * Creates a new AI context for natural language queries.
     *
     * @param name                   Display name for the context
     * @param credentialId           Unused (kept for backwards compatibility)
     * @param chipIds                Chip IDs to include in the context
     * @param columnDescriptions     Column descriptions keyed by table name then
     *                               column name
     * @param dataRelationshipPrompt Description of how the data tables relate to
     *                               each other
     * @return The created context
     * @throws IOException if the API call fails
     */
    public AiContext createAiContext(String name, String credentialId, List<String> chipIds,
            Map<String, Map<String, String>> columnDescriptions, String dataRelationshipPrompt) throws IOException {
        CreateAiContextRequest request = CreateAiContextRequest.builder()
                .name(name)
                .chipIds(chipIds)
                .columnDescriptions(columnDescriptions)
                .dataRelationshipPrompt(dataRelationshipPrompt)
                .build();
        return post("/lathe/ai/contexts", request, AiContext.class);
    }

    /**
     * Lists all AI contexts.
     */
    public List<AiContext> listAiContexts() throws IOException {
        return Arrays.asList(get("/lathe/ai/contexts", AiContext[].class));
    }

    /**
     * Gets an AI context by ID.
     */
    public AiContext getAiContext(String contextId) throws IOException {
        return get("/lathe/ai/contexts/" + URLEncoder.encode(contextId, StandardCharsets.UTF_8),
                AiContext.class);
    }

    /**
     * Updates an AI context. Only non-null fields in the request are applied.
     *
     * @param contextId The context ID to update
     * @param updates   The fields to update
     * @return The updated context
     * @throws IOException if the API call fails
     */
    public AiContext updateAiContext(String contextId, UpdateAiContextRequest updates)
            throws IOException {
        return put("/lathe/ai/contexts/" + URLEncoder.encode(contextId, StandardCharsets.UTF_8), updates,
                AiContext.class);
    }

    /**
     * Deletes an AI context.
     */
    public void deleteAiContext(String contextId) throws IOException {
        httpDelete("/lathe/ai/contexts/" + URLEncoder.encode(contextId, StandardCharsets.UTF_8));
    }

    // --- AI Query methods ---

    /**
     * Executes a natural language query against an AI context.
     *
     * @param contextId    The AI context to query
     * @param credentialId The AI credential to use
     * @param question     The natural language question
     * @return The query response with data, SQL, and optional visualization
     * @throws IOException if the API call fails
     */
    public AiQueryResponse aiQuery(String contextId, String credentialId, String question)
            throws IOException {
        return aiQuery(contextId, credentialId, question, null, null);
    }

    /**
     * Executes a natural language query with conversation history and model
     * override.
     *
     * @param contextId           The AI context to query
     * @param credentialId        The AI credential to use
     * @param question            The natural language question
     * @param conversationHistory Optional prior conversation turns for context
     * @param model               Optional model override
     * @return The query response with data, SQL, and optional visualization
     * @throws IOException if the API call fails
     */
    public AiQueryResponse aiQuery(String contextId, String credentialId, String question,
            List<ConversationTurn> conversationHistory, String model) throws IOException {
        AiQueryRequest request = AiQueryRequest.builder()
                .contextId(contextId)
                .credentialId(credentialId)
                .userQuestion(question)
                .conversationHistory(conversationHistory)
                .model(model)
                .build();
        return post("/lathe/ai/query", request, AiQueryResponse.class);
    }

    /**
     * Executes a natural language query using a pre-built request.
     * Use this for session-based queries or when the credential is bound to the context.
     *
     * @param request The query request
     * @return The query response (includes sessionId for follow-up queries)
     * @throws IOException if the API call fails
     */
    public AiQueryResponse aiQuery(AiQueryRequest request) throws IOException {
        return post("/lathe/ai/query", request, AiQueryResponse.class);
    }

    /**
     * Use this when the model needs to explore the chip data with read-only
     * tools before answering; use {@link #aiQuery(AiQueryRequest)} for
     * direct text-to-SQL.
     *
     * @throws ChipNotFoundException if a referenced chip is no longer available
     */
    public AgentResponse aiAgent(AgentRequest request) throws IOException {
        return post("/lathe/ai/agent", request, AgentResponse.class);
    }

    /**
     * Creates a client-side conversation helper that tracks history locally.
     *
     * @param contextId    The AI context to query
     * @param credentialId The AI credential to use
     * @return An AiConversation that manages conversation turns
     */
    public AiConversation aiConversation(String contextId, String credentialId) {
        return new AiConversation(this, contextId, credentialId);
    }

    /**
     * Deletes a server-managed AI session.
     *
     * @param sessionId The session to delete
     * @throws IOException if the API call fails
     */
    public void deleteAiSession(String sessionId) throws IOException {
        httpDelete("/lathe/ai/sessions/" + URLEncoder.encode(sessionId, StandardCharsets.UTF_8));
    }

    // --- HTTP helpers ---

    private <T> T get(String path, Class<T> responseType) throws IOException {
        return get(new Request.Builder(), path, responseType);
    }

    private <T> T getQuick(String path, Class<T> responseType) throws IOException {
        return get(QuickCallInterceptor.mark(new Request.Builder()), path, responseType);
    }

    private <T> T get(Request.Builder builder, String path, Class<T> responseType) throws IOException {
        Request httpRequest = builder
                .url(baseUrl + path)
                .get()
                .build();

        try (Response response = client.newCall(httpRequest).execute()) {
            String responseBody = response.body() != null ? response.body().string() : "";
            if (!response.isSuccessful()) {
                throwForFailure("GET", path, response.code(), responseBody);
            }
            return parseBody("GET", path, response.code(), responseBody, responseType);
        }
    }

    private <T> T post(String path, Object body, Class<T> responseType) throws IOException {
        Request httpRequest = new Request.Builder()
                .url(baseUrl + path)
                .post(RequestBody.create(objectMapper.writeValueAsString(body), JSON))
                .build();

        logger.debug("POST {}: {}", path, objectMapper.writeValueAsString(body));

        try (Response response = client.newCall(httpRequest).execute()) {
            String responseBody = response.body() != null ? response.body().string() : "";
            if (!response.isSuccessful()) {
                throwForFailure("POST", path, response.code(), responseBody);
            }
            return parseBody("POST", path, response.code(), responseBody, responseType);
        }
    }

    private <T> T put(String path, Object body, Class<T> responseType) throws IOException {
        Request httpRequest = new Request.Builder()
                .url(baseUrl + path)
                .put(RequestBody.create(objectMapper.writeValueAsString(body), JSON))
                .build();

        try (Response response = client.newCall(httpRequest).execute()) {
            String responseBody = response.body() != null ? response.body().string() : "";
            if (!response.isSuccessful()) {
                throwForFailure("PUT", path, response.code(), responseBody);
            }
            return parseBody("PUT", path, response.code(), responseBody, responseType);
        }
    }

    private void httpDelete(String path) throws IOException {
        Request httpRequest = new Request.Builder()
                .url(baseUrl + path)
                .delete()
                .build();

        try (Response response = client.newCall(httpRequest).execute()) {
            if (!response.isSuccessful()) {
                String responseBody = response.body() != null ? response.body().string() : "";
                throwForFailure("DELETE", path, response.code(), responseBody);
            }
        }
    }

    private <T> T parseBody(String method, String path, int status, String body, Class<T> responseType)
            throws IOException {
        if (body == null || body.trim().isEmpty()) {
            throw new IOException(method + " " + path + " returned " + status
                    + " with an empty response body");
        }
        try {
            return objectMapper.readValue(body, responseType);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IOException(method + " " + path + " returned " + status
                    + " with a non-JSON response body: " + body, e);
        }
    }

    /**
     * Inspects a failed HTTP response and throws the most specific exception
     * available. Falls through to a generic IOException for unrecognized errors.
     */
    private void throwForFailure(String method, String path, int statusCode, String body)
            throws IOException {
        String message = method + " " + path + " failed: " + statusCode + " " + body;
        if (body != null && !body.isEmpty()) {
            try {
                JsonNode node = objectMapper.readTree(body);
                String errorCode = textOrNull(node.get("error_code"));
                if (statusCode == 404 && "chip_not_found".equals(errorCode)) {
                    String chipId = textOrNull(node.get("chip_id"));
                    String error = textOrNull(node.get("error"));
                    throw new ChipNotFoundException(chipId,
                            error != null ? error : "Chip not available");
                }
                String serverMessage = textOrNull(node.get("message"));
                if (node.isObject() && (errorCode != null || serverMessage != null)) {
                    throw new DatalatheApiException(message, statusCode, errorCode, serverMessage);
                }
            } catch (com.fasterxml.jackson.core.JsonProcessingException ignored) {
                // Body wasn't JSON — fall through to the generic IOException.
            }
        }
        throw new IOException(message);
    }

    private static String textOrNull(JsonNode node) {
        return node == null || node.isNull() ? null : node.asText();
    }
}
