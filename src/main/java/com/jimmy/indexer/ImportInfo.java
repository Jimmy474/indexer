package com.jimmy.indexer;

import com.google.gson.annotations.SerializedName;

public record ImportInfo(String name, @SerializedName("static") boolean isStatic, @SerializedName("asterisk") boolean isAsterisk) {
}
