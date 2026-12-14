package com.datalathe.client.types;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Map;

@Data
@NoArgsConstructor
@AllArgsConstructor
public class CreateChipRequest {
    @JsonProperty("source_type")
    private SourceType sourceType;

    @JsonProperty("source_request")
    private ChipSource source;

    @JsonProperty("chip_id")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String chipId;

    @JsonProperty("storage_config")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private S3StorageConfig storageConfig;

    @JsonProperty("tags")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Map<String, String> tags;

    @JsonProperty("async")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Boolean async;

    @JsonProperty("fail_if_empty")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Boolean failIfEmpty;

    @JsonProperty("series")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private SeriesRef series;

    @JsonProperty("priority")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private IngestPriority priority;

    public CreateChipRequest(SourceType sourceType, ChipSource source) {
        this.sourceType = sourceType;
        this.source = source;
    }
}
