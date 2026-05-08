package com.jimmy.indexer;

import java.util.List;

public record ReferenceSummary(List<String> types, List<String> methods, List<String> fields) {
}
