package com.jimmy.indexer;

import java.util.List;

public record CompilationUnitInfo(List<ImportInfo> imports) {
    public CompilationUnitInfo() {
        this(List.of());
    }
}
