package com.jimmy.indexer;

import java.util.List;

public record IndexManifest (
    String generatedAt,
    String inputMode,
    String dependency,
    long durationMs,
    int filesParsed,
    int filesFailed,
    int packages,
    int classes,
    ResourceSummary resources,
    List<IndexEntry> entries
){
}
