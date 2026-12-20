package mk.ripp.model;

import com.fasterxml.jackson.annotation.JsonIgnore;

import java.util.UUID;

public record RipSummary(UUID id, String fileName, long fileSize, int chunkSize, int totalChunks,
                         @JsonIgnore String ripName) {}
