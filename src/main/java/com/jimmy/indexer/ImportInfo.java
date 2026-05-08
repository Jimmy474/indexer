package com.jimmy.indexer;

import com.fasterxml.jackson.annotation.JsonProperty;

public record ImportInfo(String name, @JsonProperty("static") boolean isStatic, @JsonProperty("asterisk") boolean isAsterisk) {
}
