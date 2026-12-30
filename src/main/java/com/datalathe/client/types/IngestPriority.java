package com.datalathe.client.types;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Queue lane of an asynchronous ingest. The engine runs a {@link #LOW} job
 * only when no {@link #NORMAL} job is queued, so mark background builds
 * {@link #LOW} to keep them from delaying builds a caller waits on. Needs
 * engine 2.2.0 or later; earlier engines ignore it.
 */
public enum IngestPriority {
    @JsonProperty("normal") NORMAL,
    @JsonProperty("low") LOW
}
