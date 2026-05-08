package com.jimmy.indexer;

import java.util.List;

public record TypeIndex(
        int schemaVersion,
        String packageName,
        String name,
        String qualifiedName,
        Kind kind,
        SourceInfo source,
        CompilationUnitInfo compilationUnit,
        NestingInfo nesting,
        DeclarationInfo declaration,
        HierarchyInfo hierarchy,
        List<TypeParameterInfo> typeParameters,
        List<ParameterInfo> recordComponents,
        List<EnumConstantInfo> enumConstants,
        List<FieldInfo> fields,
        List<InitializerInfo> initializers,
        List<ConstructorInfo> constructors,
        List<MethodInfo> methods,
        List<AnnotationMemberInfo> annotationMembers,
        List<String> nestedTypes,
        ReferenceSummary references
) {
}
