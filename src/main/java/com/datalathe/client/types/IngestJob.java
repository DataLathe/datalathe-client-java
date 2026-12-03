package com.datalathe.client.types;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Status record for an asynchronous ingest job. All fields except
 * {@code jobId} and {@code status} may be null.
 */
@Data
@NoArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class IngestJob {
    @JsonProperty("job_id")
    private String jobId;

    @JsonProperty("chip_id")
    private String chipId;

    @JsonProperty("status")
    private IngestJobStatus status;

    @JsonProperty("rows_ingested")
    private Long rowsIngested;

    @JsonProperty("chunks_done")
    private Integer chunksDone;

    @JsonProperty("chunks_total")
    private Integer chunksTotal;

    @JsonProperty("error")
    private String error;

    @JsonProperty("created_at")
    private Long createdAt;

    @JsonProperty("updated_at")
    private Long updatedAt;

    @JsonProperty("correlation_id")
    private String correlationId;

    /**
     * Why a failed job failed, for example {@code SHUTDOWN_BEFORE_START},
     * {@code SHUTDOWN_BEFORE_FINISH}, {@code HEARTBEAT_LOST},
     * {@code RECLAIM_TIMEOUT}, {@code REQUEST_UNREADABLE} or
     * {@code CHIP_BUILD_IN_PROGRESS}. Null when the engine recorded none.
     */
    @JsonProperty("error_code")
    private String errorCode;

    /**
     * True when a failed job has committed work that an engine can continue.
     * Such a job returns to {@code running} when an engine claims it.
     */
    @JsonProperty("resumable")
    private Boolean resumable;

    /** Automatic resumes since the job last committed a chunk. */
    @JsonProperty("resume_attempts")
    private Integer resumeAttempts;

    /**
     * True when the engine that held the job gave it up at shutdown or lost
     * its heartbeat, and another engine has yet to take it.
     */
    @JsonProperty("handed_back")
    private Boolean handedBack;
}
