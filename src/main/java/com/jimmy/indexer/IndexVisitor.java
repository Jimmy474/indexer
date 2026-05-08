package com.jimmy.indexer;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.nodeTypes.NodeWithName;
import com.github.javaparser.ast.visitor.VoidVisitorAdapter;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

public class IndexVisitor extends VoidVisitorAdapter<Void> {
    private final Path sourceRoot;
    private final Path outputRoot;
    private final List<IndexedType> output;

    public IndexVisitor(Path sourceRoot, Path outputRoot, List<IndexedType> output) {
        this.sourceRoot = sourceRoot;
        this.outputRoot = outputRoot;
        this.output = output;
    }

    @Override
    public void visit(ClassOrInterfaceDeclaration node, Void arg) {
        output.add(indexedType(node, node.isInterface() ? Kind.INTERFACE : Kind.CLASS));
        super.visit(node, arg);
    }

    @Override
    public void visit(EnumDeclaration node, Void arg) {
        output.add(indexedType(node, Kind.ENUM));
        super.visit(node, arg);
    }

    @Override
    public void visit(RecordDeclaration node, Void arg) {
        output.add(indexedType(node, Kind.RECORD));
        super.visit(node, arg);
    }

    @Override
    public void visit(AnnotationDeclaration node, Void arg) {
        output.add(indexedType(node, Kind.ANNOTATION));
        super.visit(node, arg);
    }

    private IndexedType indexedType(TypeDeclaration<?> node, Kind kind) {
        String packageName = node.findCompilationUnit()
                .flatMap(CompilationUnit::getPackageDeclaration)
                .map(NodeWithName::getNameAsString)
                .orElse("");
        
        String name = node.getNameAsString();
        String qualifiedName = node.getFullyQualifiedName().orElse(
                packageName.isEmpty() ? name : packageName + "." + name
        );

        String module = null;
        if (sourceRoot.getParent() != null && sourceRoot.getParent().getParent() != null && sourceRoot.getParent().getParent().getParent() != null) {
            module = sourceRoot.getParent().getParent().getParent().getFileName().toString();
        }
        String sourceSet = sourceRoot.getParent() != null ? sourceRoot.getParent().getFileName().toString() : null;

        TypeIndex index = new TypeIndex(
            2,
                packageName,
                name,
                qualifiedName,
                kind,
                new SourceInfo(module, sourceSet),
                Helper.getCompilationUnitInfo(node.findCompilationUnit().orElse(null)),
                Helper.getNestingInfo(node),
                Helper.getDeclarationInfo(node),
                Helper.getHierarchyInfo(node),
                Helper.getTypeParameterInfo(node),
                (node instanceof RecordDeclaration record) ?
                    record.getParameters().stream().map(p -> new ParameterInfo(p.getNameAsString(), Helper.resolveType(p.getType()))).toList() : new ArrayList<>(),
                (node instanceof EnumDeclaration enumNode) ?
                        enumNode.getEntries().stream().map(Helper::getEnumConstantInfo).toList() : new ArrayList<>(),
                node.getMembers().stream()
                        .filter(m -> m instanceof FieldDeclaration)
                        .map(m -> (FieldDeclaration) m)
                        .flatMap(f -> Helper.getFieldInfo(f).stream())
                        .toList(),

                node.getMembers().stream()
                        .filter(m -> m instanceof InitializerDeclaration)
                        .map(m -> (InitializerDeclaration) m)
                        .map(Helper::getInitializerInfo)
                        .toList(),

                node.getMembers().stream()
                        .filter(m -> m instanceof ConstructorDeclaration)
                        .map(m -> (ConstructorDeclaration) m)
                        .map(Helper::getConstructorInfo)
                        .toList(),

                node.getMembers().stream()
                        .filter(m -> m instanceof MethodDeclaration)
                        .map(m -> (MethodDeclaration) m)
                        .map(Helper::getMethodInfo)
                        .toList(),

                node.getMembers().stream()
                        .filter(m -> m instanceof AnnotationMemberDeclaration)
                        .map(m -> (AnnotationMemberDeclaration) m)
                        .map(Helper::getAnnotationMemberInfo)
                        .toList(),

                node.getMembers().stream()
                        .filter(m -> m instanceof TypeDeclaration)
                        .map(m -> (TypeDeclaration<?>) m)
                        .map(n -> n.getFullyQualifiedName().orElse(n.getNameAsString()))
                        .toList(),

                Helper.getReferenceSummary(node)

        );

        return new IndexedType(index, outputRoot.resolve(Helper.toOutputPath(qualifiedName)));
    }
}
