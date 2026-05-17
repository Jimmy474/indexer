package com.jimmy.indexer;

import spoon.reflect.code.CtExpression;
import spoon.reflect.code.CtTypeAccess;
import spoon.reflect.cu.SourcePosition;
import spoon.reflect.declaration.*;
import spoon.reflect.reference.*;
import spoon.reflect.visitor.CtScanner;
import spoon.reflect.code.CtInvocation;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

public class SpoonTypeIndexer {

    public TypeIndex createIndex(CtType<?> type) {
        String packageName = type.getPackage() != null ? type.getPackage().getQualifiedName() : "";
        String simpleName = type.getSimpleName();
        String fqn = type.getQualifiedName();
        Kind kind = extractKind(type);

        SourceInfo sourceInfo = extractSourceInfo(type);
        CompilationUnitInfo cui = new CompilationUnitInfo(extractImports(type));
        NestingInfo nestingInfo = extractNestingInfo(type);
        DeclarationInfo declarationInfo = extractDeclarationInfo(type);

        String superclass = (type instanceof CtClass<?> ctClass && ctClass.getSuperclass() != null) ? ctClass.getSuperclass().getQualifiedName() : null;
        List<String> interfaces = type.getSuperInterfaces().stream().map(CtTypeReference::getQualifiedName).toList();
        HierarchyInfo hierarchyInfo = new HierarchyInfo(superclass, interfaces);

        List<TypeParameterInfo> typeParameterInfos = extractTypeParameters(type);
        List<ParameterInfo> recordComponents = extractRecordParameters(type);
        List<EnumConstantInfo> enumConstantInfos = extractEnumConstants(type);


        List<FieldInfo> fields = extractFields(type);
        List<MethodInfo> methods = extractMethods(type);
        List<ConstructorInfo> constructors = extractConstructors(type);
        List<AnnotationMemberInfo> annotationMembers = extractAnnotationMembers(type);
        List<String> nestedTypes = extractNestedTypes(type);

        ReferenceSummary referenceSummary = scanForReferences(type);

        return new TypeIndex(
                1,
                packageName,
                simpleName,
                fqn,
                kind,
                sourceInfo,
                cui,
                nestingInfo,
                declarationInfo,
                hierarchyInfo,
                typeParameterInfos,
                recordComponents,
                enumConstantInfos,
                fields,
                false,
                constructors,
                methods,
                annotationMembers,
                nestedTypes,
                referenceSummary
        );
    }

    private List<String> extractNestedTypes(CtType<?> type) {
        return type.getNestedTypes().stream()
                .map(CtTypeInformation::getQualifiedName)
                .toList();
    }

    private List<AnnotationMemberInfo> extractAnnotationMembers(CtType<?> type) {
        if (!(type instanceof CtAnnotationType<?> annotationType)) {
            return List.of();
        }

        return annotationType.getAnnotationMethods().stream().map(method -> {
            String name = method.getSimpleName();
            String returnType = method.getType().getQualifiedName();

            String defaultValue = method.getDefaultExpression() != null
                    ? method.getDefaultExpression().toString()
                    : null;

            DeclarationInfo declInfo = new DeclarationInfo(
                    method.getDocComment(),
                    new DeclarationFlags(method.isPublic(), method.isPrivate(), method.isProtected(), method.isStatic(), method.isFinal(), method.isAbstract(), false, false, false),
                    method.getAnnotations().stream().map(this::extractAnnotationInfo).toList()
            );

            return new AnnotationMemberInfo(name, returnType, defaultValue, declInfo);
        }).toList();
    }

    private List<EnumConstantInfo> extractEnumConstants(CtType<?> type) {
        if (!(type instanceof CtEnum<?> enumType)) {
            return List.of();
        }

        return enumType.getEnumValues().stream().map(enumValue -> {
            String name = enumValue.getSimpleName();
            DeclarationInfo declInfo = new DeclarationInfo(
                    enumValue.getDocComment(),
                    new DeclarationFlags(enumValue.isPublic(), enumValue.isPrivate(), enumValue.isProtected(), enumValue.isStatic(), enumValue.isFinal(), enumValue.isAbstract(), false, true, false),
                    enumValue.getAnnotations().stream().map(this::extractAnnotationInfo).toList()
            );

            return new EnumConstantInfo(name, declInfo);
        }).toList();
    }

    private List<ParameterInfo> extractRecordParameters(CtType<?> type) {
        if (!(type instanceof CtRecord record)) {
            return List.of();
        }

        return record.getRecordComponents().stream().map(comp ->
                new ParameterInfo(comp.getSimpleName(), comp.getType().getQualifiedName())
        ).toList();
    }

    private SourceInfo extractSourceInfo(CtType<?> type) {
        try {
            SourcePosition pos = type.getPosition();

            if (pos == null || !pos.isValidPosition() || pos.getCompilationUnit() == null) {
                return new SourceInfo("unknown", "unknown");
            }

            File file = pos.getCompilationUnit().getFile();
            if (file == null) {
                return new SourceInfo("unknown", "unknown");
            }

            String path = file.getAbsolutePath().replace('\\', '/');
            String sourceSet = path.contains("/src/test/") ? "test" : "main";
            String module = "unknown";
            int srcIndex = path.indexOf("/src/");
            if (srcIndex > 0) {
                String[] parts = path.substring(0, srcIndex).split("/");
                module = parts[parts.length - 1];
            }

            return new SourceInfo(module, sourceSet);

        } catch (Exception e) {
            return new SourceInfo("unknown", "unknown");
        }
    }

    private List<TypeParameterInfo> extractTypeParameters(CtType<?> type) {
        return type.getFormalCtTypeParameters().stream().map(param -> {
            String name = param.getSimpleName();
            String bound = param.getSuperclass() != null ? param.getSuperclass().getQualifiedName() : "";
            return new TypeParameterInfo(name, bound);
        }).toList();
    }

    private NestingInfo extractNestingInfo(CtType<?> type) {
        return new NestingInfo(
                (!type.isTopLevel() && type.getDeclaringType() != null && type.getDeclaringType() != type) ? type.getDeclaringType().getQualifiedName() : null,
                !type.isTopLevel(),
                type.isLocalType(),
                type.isAnonymous()
        );
    }

    private Kind extractKind(CtType<?> type) {
        if (type.isEnum()) return Kind.ENUM;
        if (type.isInterface()) return Kind.INTERFACE;
        if (type.isAnnotationType()) return Kind.ANNOTATION;
        if (type instanceof CtRecord) return Kind.RECORD;
        return Kind.CLASS;
    }

    private List<FieldInfo> extractFields(CtType<?> type) {
        return type.getFields().stream().map(field -> new FieldInfo(
                field.getSimpleName(),
                field.getType().getQualifiedName(),
                new DeclarationInfo(
                        field.getDocComment(),
                        new DeclarationFlags(field.isPublic(), field.isPrivate(), field.isProtected(), field.isStatic(), field.isFinal(), field.isAbstract(), false, false, false),
                        field.getAnnotations().stream().map(this::extractAnnotationInfo).toList()
                )
        )).toList();
    }

    private List<MethodInfo> extractMethods(CtType<?> type) {
        return type.getMethods().stream().map(method -> new MethodInfo(
                method.getSimpleName(),
                method.getType().getQualifiedName(),
                method.getParameters().stream().map(this::extractParameter).toList(),
                new DeclarationInfo(
                        method.getDocComment(),
                        new DeclarationFlags(method.isPublic(), method.isPrivate(), method.isProtected(), method.isStatic(), method.isFinal(), method.isAbstract(), false, false, false),
                        method.getAnnotations().stream().map(this::extractAnnotationInfo).toList()
                )
        )).toList();
    }

    private List<ConstructorInfo> extractConstructors(CtType<?> type) {
        if (!(type instanceof CtClass<?> ctClass)) return List.of();

        return ctClass.getConstructors().stream().map(ctor -> new ConstructorInfo(
                type.getSimpleName(),
                ctor.getParameters().stream().map(this::extractParameter).toList(),
                new DeclarationInfo(
                        ctor.getDocComment(),
                        new DeclarationFlags(ctor.isPublic(), ctor.isPrivate(), ctor.isProtected(), ctor.isStatic(), ctor.isFinal(), ctor.isAbstract(), false, false, false),
                        ctor.getAnnotations().stream().map(this::extractAnnotationInfo).toList()
                )
        )).toList();
    }

    private DeclarationInfo extractDeclarationInfo(CtType<?> element) {
        return new DeclarationInfo(
                element.getDocComment(),
                new DeclarationFlags(
                        element.isPublic(),
                        element.isPrivate(),
                        element.isProtected(),
                        element.isStatic(),
                        element.isFinal(),
                        element.isAbstract(),
                        element.isInterface(),
                        element.isEnum(),
                        element.isAnnotationType()
                ),
                element.getAnnotations().stream().map(this::extractAnnotationInfo).toList()
        );
    }

    private AnnotationInfo extractAnnotationInfo(CtAnnotation<?> annotation) {
        Map<String, String> values = annotation.getAllValues().entrySet().stream().collect(Collectors.toMap(Map.Entry::getKey, e -> {
            var value = e.getValue();
            return value != null ? value.toString() : "";
        }));
        return new AnnotationInfo(annotation.getName(), values);
    }

    private ParameterInfo extractParameter(CtParameter<?> parameter) {
        return new ParameterInfo(parameter.getSimpleName(), parameter.getType().getQualifiedName());
    }

    private List<ImportInfo> extractImports(CtType<?> type) {
        if (!type.isTopLevel() || type.getPosition() == null || !type.getPosition().isValidPosition()) {
            return List.of();
        }

        CtCompilationUnit cu = type.getPosition().getCompilationUnit();

        return cu.getImports().stream()
                .map(this::mapToImportInfo)
                .toList();
    }

    private ImportInfo mapToImportInfo(CtImport ctImport) {
        CtImportKind kind = ctImport.getImportKind();
        boolean isStatic = false;
        boolean isAsterisk = false;
        String name = "";

        switch (kind) {
            case TYPE:
                name = ctImport.getReference().toString();
                break;

            case ALL_TYPES:
                name = ctImport.getReference().toString();
                isAsterisk = true;
                break;

            case METHOD:
            case FIELD:
                name = ctImport.getReference().toString();
                isStatic = true;
                break;

            case ALL_STATIC_MEMBERS:
                name = ctImport.getReference().toString();
                isStatic = true;
                isAsterisk = true;
                break;

            case UNRESOLVED:
                String raw = ctImport.toString().trim();

                if (raw.startsWith("import ")) {
                    raw = raw.substring(7).trim();
                }
                if (raw.startsWith("static ")) {
                    isStatic = true;
                    raw = raw.substring(7).trim();
                }
                if (raw.endsWith(";")) {
                    raw = raw.substring(0, raw.length() - 1);
                }
                if (raw.endsWith(".*")) {
                    isAsterisk = true;
                    name = raw.substring(0, raw.length() - 2);
                } else {
                    name = raw;
                }
                break;
        }

        return new ImportInfo(name, isStatic, isAsterisk);
    }

    private ReferenceSummary scanForReferences(CtType<?> type) {
        List<String> typesFqn = new ArrayList<>();
        List<String> methodCallsFqn = new ArrayList<>();
        List<String> fieldAccessesFqn = new ArrayList<>();


        type.accept(new CtScanner() {

            @Override
            public <T> void visitCtInvocation(CtInvocation<T> invocation) {
                super.visitCtInvocation(invocation);

                CtExecutableReference<T> executable = invocation.getExecutable();
                if (executable != null && executable.getDeclaringType() != null) {
                    String fqn = executable.getDeclaringType().getQualifiedName() + "#" + executable.getSimpleName();
                    methodCallsFqn.add(fqn);
                }
            }

            @Override
            public <T> void visitCtField(CtField<T> fieldAccess) {
                super.visitCtField(fieldAccess);

                CtFieldReference<T> fieldRef = fieldAccess.getReference();
                if (fieldRef != null && fieldRef.getDeclaringType() != null) {
                    String fqn = fieldRef.getDeclaringType().getQualifiedName() + "#" + fieldRef.getSimpleName();
                    fieldAccessesFqn.add(fqn);
                }
            }

            @Override
            public <T> void visitCtTypeAccess(CtTypeAccess<T> typeAccess) {
                super.visitCtTypeAccess(typeAccess);

                CtTypeReference<T> type = typeAccess.getAccessedType();
                if (type != null) {
                    typesFqn.add(type.getQualifiedName());
                }
            }
        });

        return new ReferenceSummary(
                typesFqn.stream().distinct().toList(),
                methodCallsFqn.stream().distinct().toList(),
                fieldAccessesFqn.stream().distinct().toList()
        );
    }
}