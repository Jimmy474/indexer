package com.jimmy.indexer;

import java.util.List;

public record MethodInfo(String name, String returnType, List<ParameterInfo> parameters, DeclarationInfo declaration) {
}
