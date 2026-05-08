package com.jimmy.indexer;

public record ResourceEntry (
    String name,
    String module,
    String sourceSet,
    String kind,
    long sizeBytes,
    int lineCount
){
}