package com.jimmy.indexer;

public record NestingInfo(String enclosingType, boolean isNested, boolean isLocal, boolean isAnonymous) {
}
