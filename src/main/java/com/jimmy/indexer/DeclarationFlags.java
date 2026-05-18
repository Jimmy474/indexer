package com.jimmy.indexer;

import com.google.gson.annotations.SerializedName;

public record DeclarationFlags(
    @SerializedName("public") boolean isPublic,
    @SerializedName("private") boolean isPrivate,
    @SerializedName("protected") boolean isProtected,
    @SerializedName("static") boolean isStatic,
    @SerializedName("final") boolean isFinal,
    boolean isAbstract,
    boolean isInterface,
    boolean isEnum,
    boolean isAnnotation
) {
}
