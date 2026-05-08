package com.jimmy.indexer;

import java.util.List;

public record ResourceSummary(List<String> roots, List<ResourceEntry> files) {
}
