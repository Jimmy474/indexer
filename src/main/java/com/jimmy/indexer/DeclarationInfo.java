package com.jimmy.indexer;

import java.util.List;

public record DeclarationInfo(String javadoc, DeclarationFlags flags, List<AnnotationInfo> annotations) {
}
