package com.jimmy.indexer;

import com.fasterxml.jackson.annotation.JsonProperty;

public record DeclarationFlags(
    @JsonProperty("public") boolean isPublic,
    @JsonProperty("private") boolean isPrivate,
    @JsonProperty("protected") boolean isProtected,
    @JsonProperty("static") boolean isStatic,
    @JsonProperty("final") boolean isFinal,
    boolean isAbstract,
    boolean isInterface,
    boolean isEnum,
    boolean isAnnotation
) {
}
