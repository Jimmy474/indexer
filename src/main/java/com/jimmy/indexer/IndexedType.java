package com.jimmy.indexer;

import java.nio.file.Path;

public record IndexedType(TypeIndex index, Path outputPath) {
}
