package com.jimmy.indexer;

import java.nio.file.Path;

public record IndexerConfig(Path source, Path preparedDependency, String dependency, Path output, boolean prettyPrint) {
}
