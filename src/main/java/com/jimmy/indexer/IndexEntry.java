package com.jimmy.indexer;

public record IndexEntry(String packageName, String name, String qualifiedName, Kind kind) {
}
