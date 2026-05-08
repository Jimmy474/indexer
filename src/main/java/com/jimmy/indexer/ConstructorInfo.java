package com.jimmy.indexer;

import java.util.List;

public record ConstructorInfo(String name, List<ParameterInfo> parameters, DeclarationInfo declaration) {
}
