package com.jimmy.indexer;

public record DependencyCoordinate(String group, String artifact, String version) {
    public String getNotation() {
        return group + ":" + artifact + ":" + version;
    }
}
