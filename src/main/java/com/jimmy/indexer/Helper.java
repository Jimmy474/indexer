package com.jimmy.indexer;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.github.javaparser.JavaParser;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.Modifier;
import com.github.javaparser.ast.nodeTypes.NodeWithModifiers;
import com.github.javaparser.ast.nodeTypes.NodeWithTypeParameters;
import com.github.javaparser.ast.nodeTypes.NodeWithJavadoc;
import com.github.javaparser.ast.type.Type;
import com.github.javaparser.javadoc.Javadoc;
import com.github.javaparser.symbolsolver.JavaSymbolSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.CombinedTypeSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.JavaParserTypeSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.ReflectionTypeSolver;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.Stream;

public class Helper {

    public static ObjectMapper createObjectMapper(boolean prettyPrint) {
        ObjectMapper mapper = new ObjectMapper();
        mapper.registerModule(new JavaTimeModule());
        mapper.setDefaultPropertyInclusion(JsonInclude.Include.NON_NULL);
        if (prettyPrint) {
            mapper.enable(SerializationFeature.INDENT_OUTPUT);
        }
        return mapper;
    }

    public static IndexerConfig parseIndexerConfig(String[] args) {
        String source = null;
        String dependency = null;
        String preparedDependency = null;
        String output = "library-index";
        boolean prettyPrint = false;

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--source":
                    source = args[++i];
                    break;
                case "--dependency":
                    dependency = args[++i];
                    break;
                case "--prepared-dependency":
                    preparedDependency = args[++i];
                    break;
                case "--output":
                    output = args[++i];
                    break;
                case "--pretty":
                    prettyPrint = args[++i].equals("true");
                    break;
                case "--help":
                case "-h":
                    printUsage();
                    System.exit(0);
                    break;
                default:
                    throw new RuntimeException("Unknown argument: " + args[i]);
            }
        }

        if (source != null && (dependency != null || preparedDependency != null)) {
            throw new RuntimeException("Use either --source or dependency indexing, not both.");
        }

        if (source == null && dependency == null) {
            throw new RuntimeException("Missing required argument: [--source] or [--prepared-dependency --dependency]");
        }

        Path outputRoot = Paths.get(output);

        if (preparedDependency != null) {
            DependencyCoordinate coordinate = parseDependencyCoordinate(dependency);
            return new IndexerConfig(null, Paths.get(preparedDependency), coordinate.getNotation(), outputRoot, prettyPrint);
        } else if (dependency != null) {
            DependencyCoordinate coordinate = parseDependencyCoordinate(dependency);
            throw new RuntimeException("Dependency source locations are resolved by Gradle. Use: .\\gradlew.bat indexDependency -PindexerDependency=" + coordinate.getNotation());
        } else {
            return new IndexerConfig(Paths.get(source), null, null, outputRoot, prettyPrint);
        }
    }

    private static void printUsage() {
        System.out.println("Usage:");
        System.out.println("  .\\gradlew.bat run --args=\"--source <path to root> --output <output dir name>\"");
        System.out.println("  .\\gradlew.bat indexDependency -PindexerOutput=<output dir name>");
        System.out.println("  .\\gradlew.bat indexDependency -PindexerDependency=<group:artifact:version> -PindexerOutput=<output dir name>");
    }

    public static DependencyCoordinate parseDependencyCoordinate(String notation) {
        String[] parts = notation.split(":");
        if (parts.length != 3) {
            throw new RuntimeException("Dependency must use group:artifact:version notation, got: " + notation);
        }
        return new DependencyCoordinate(parts[0], parts[1], parts[2]);
    }

    public static void runIndexer(IndexerConfig config) throws Exception {
        Instant started = Instant.now();
        Path rootFolder = config.source() != null ? config.source().toAbsolutePath().normalize() : config.preparedDependency().toAbsolutePath().normalize();
        Path outputRoot = config.output().toAbsolutePath().normalize();

        List<Path> sourceRoots = findSourceRoots(rootFolder);
        List<Path> resourceRoots = findResourceRoots(rootFolder);

        List<Path> sourceFiles = sourceRoots.stream().flatMap(root -> {
            try (Stream<Path> walk = Files.walk(root)) {
                return walk.filter(p -> p.toString().endsWith(".java")).toList().stream();
            } catch (IOException e) {
                return Stream.empty();
            }
        }).distinct().sorted().toList();

        List<Path> resourceFiles = resourceRoots.stream().flatMap(root -> {
            try (Stream<Path> walk = Files.walk(root)) {
                return walk.filter(p -> !Files.isDirectory(p)).toList().stream();
            } catch (IOException e) {
                return Stream.empty();
            }
        }).distinct().sorted().toList();

        int threads = Math.max(1, Runtime.getRuntime().availableProcessors() - 1);

        System.out.println("Found " + sourceRoots.size() + " source roots");
        System.out.println("Found " + sourceFiles.size() + " Java files");
        System.out.println("Found " + resourceRoots.size() + " resource roots");
        System.out.println("Found " + resourceFiles.size() + " resource files");
        String mode = config.source() != null ? "source" : "dependency";
        System.out.println("Input mode: " + mode + (config.dependency() != null ? " (" + config.dependency() + ")" : ""));
        System.out.println("Using " + threads + " worker threads");

        recreateDirectory(outputRoot);

        ThreadLocal<JavaParser> parserFactory = ThreadLocal.withInitial(() -> {
            CombinedTypeSolver typeSolver = new CombinedTypeSolver();
            typeSolver.add(new ReflectionTypeSolver());
            for (Path root : sourceRoots) {
                typeSolver.add(new JavaParserTypeSolver(root));
            }
            return new JavaParser(new ParserConfiguration().setSymbolResolver(new JavaSymbolSolver(typeSolver)));
        });

        AtomicInteger completed = new AtomicInteger(0);
        List<IndexedType> indexed = Collections.synchronizedList(new ArrayList<>());
        ConcurrentLinkedQueue<ParseFailure> failures = new ConcurrentLinkedQueue<>();

        try (ForkJoinPool pool = new ForkJoinPool(threads)) {
            pool.submit(() -> sourceFiles.parallelStream().forEach(file -> {
                JavaParser parser = parserFactory.get();
                List<IndexedType> localIndexes = new ArrayList<>();
                try {
                    parser.parse(file).getResult().ifPresentOrElse(cu -> {
                        Path sourceRoot = sourceRoots.stream().filter(file::startsWith).findFirst().orElseThrow();
                        new IndexVisitor(sourceRoot, outputRoot, localIndexes).visit(cu, null);
                        if (!localIndexes.isEmpty()) {
                            indexed.addAll(localIndexes);
                        }
                    }, () -> failures.add(new ParseFailure(file.toString(), "No compilation unit produced")));
                } catch (Exception e) {
                    failures.add(new ParseFailure(file.toString(), e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()));
                } finally {
                    int done = completed.incrementAndGet();
                    float percent = done * 100 / (float) sourceFiles.size();
                    System.out.printf("\rProgress : %.2f%% (%d/%d)", percent, done, sourceFiles.size());
                }
            })).get();
            pool.shutdown();
        }
        System.out.println();

        ObjectMapper mapper = createObjectMapper(config.prettyPrint());

        List<IndexedType> writePlan = disambiguateOutputPaths(indexed);
        for (IndexedType it : writePlan) {
            Files.createDirectories(it.outputPath().getParent());
            mapper.writeValue(it.outputPath().toFile(), it.index());
        }

        if (!failures.isEmpty()) {
            mapper.writeValue(outputRoot.resolve("_failures.json").toFile(), failures);
        }

        ResourceSummary resourceSummary = writeResourceIndex(outputRoot, resourceRoots, resourceFiles, mapper);

        List<IndexEntry> entries = writePlan.stream()
                .map(it -> new IndexEntry(it.index().packageName(), it.index().name(), it.index().qualifiedName(), it.index().kind()))
                .sorted(Comparator.comparing(IndexEntry::qualifiedName))
                .toList();

        long packageCount = entries.stream().map(IndexEntry::packageName).distinct().count();
        Duration duration = Duration.between(started, Instant.now());

        IndexManifest manifest = new IndexManifest(
            Instant.now().toString(),
            config.source() != null ? "source" : "dependency",
            config.dependency(),
            duration.toMillis(),
            sourceFiles.size() - failures.size(),
            failures.size(),
            (int) packageCount,
            writePlan.size(),
            resourceSummary,
            entries
        );

        mapper.writeValue(outputRoot.resolve("manifest.json").toFile(), manifest);

        System.out.println("DONE in " + readableTime(duration));
        System.out.println("Output: " + outputRoot);
        System.out.println("Files parsed: " + manifest.filesParsed() + "/" + sourceFiles.size());
        System.out.println("Types: " + writePlan.size());
        System.out.println("Resources: " + resourceSummary.files().size());
    }

    public static List<Path> findSourceRoots(Path rootFolder) throws IOException {
        if (!Files.exists(rootFolder)) {
            throw new RuntimeException("Root folder does not exist: " + rootFolder);
        }

        Set<Path> roots = new HashSet<>();
        try (Stream<Path> walk = Files.walk(rootFolder)) {
            List<Path> javaFiles = walk.filter(p -> p.toString().endsWith(".java") && !Files.isDirectory(p)).toList();
            for (Path javaFile : javaFiles) {
                List<String> lines = Files.readAllLines(javaFile);
                Optional<String> packageLine = lines.stream().filter(l -> l.trim().startsWith("package ")).findFirst();
                if (packageLine.isEmpty()) {
                    roots.add(javaFile.getParent());
                } else {
                    String packageName = packageLine.get().replace("package", "").replace(";", "").trim();
                    int depth = packageName.isEmpty() ? 0 : packageName.split("\\.").length;
                    Path current = javaFile.getParent();
                    for (int i = 0; i < depth; i++) {
                        if (current != null && !current.equals(rootFolder)) {
                            current = current.getParent();
                        }
                    }
                    roots.add(current != null ? current.normalize() : javaFile.getParent());
                }
            }
        }
        return roots.stream().sorted().toList();
    }

    public static List<Path> findResourceRoots(Path rootFolder) throws IOException {
        try (Stream<Path> walk = Files.walk(rootFolder)) {
            List<Path> standardRoots = walk.filter(p -> Files.isDirectory(p) && p.getFileName().toString().equals("resources") &&
                            p.getParent() != null && p.getParent().getFileName().toString().equals("main") &&
                            p.getParent().getParent() != null && p.getParent().getParent().getFileName().toString().equals("src"))
                    .map(Path::toAbsolutePath).map(Path::normalize).sorted().toList();
            if (!standardRoots.isEmpty()) return standardRoots;
        }
        try (Stream<Path> walk = Files.walk(rootFolder)) {
            boolean hasResources = walk.anyMatch(p -> !Files.isDirectory(p) && !p.toString().endsWith(".java"));
            if (hasResources) return Collections.singletonList(rootFolder.toAbsolutePath().normalize());
        }
        return Collections.emptyList();
    }

    public static void recreateDirectory(Path path) throws IOException {
        if (Files.exists(path)) {
            try (Stream<Path> walk = Files.walk(path)) {
                walk.sorted(Comparator.reverseOrder()).map(Path::toFile).forEach(file -> {
                    var _ = file.delete();
                });
            }
        }
        Files.createDirectories(path);
    }

    public static Path toOutputPath(String qualifiedName) {
        return Paths.get(qualifiedName.replace('.', File.separatorChar) + ".json");
    }

    private static List<IndexedType> disambiguateOutputPaths(List<IndexedType> indexed) {
        Map<Path, List<IndexedType>> byPath = indexed.stream().collect(Collectors.groupingBy(IndexedType::outputPath));
        List<IndexedType> result = new ArrayList<>();
        for (Map.Entry<Path, List<IndexedType>> entry : byPath.entrySet()) {
            List<IndexedType> types = entry.getValue();
            if (types.size() == 1) {
                result.add(types.getFirst());
            } else {
                for (int i = 0; i < types.size(); i++) {
                    IndexedType it = types.get(i);
                    String origPath = it.outputPath().toString();
                    types.set(i, new IndexedType(it.index(), Paths.get(origPath.replace(".json", "_" + i + ".json"))));
                    result.add(types.get(i));
                }
            }
        }
        return result;
    }

    public static CompilationUnitInfo getCompilationUnitInfo(CompilationUnit cu) {
        if (cu == null) return new CompilationUnitInfo();
        List<ImportInfo> imports = cu.getImports().stream().map(id -> new ImportInfo(id.getNameAsString(), id.isStatic(), id.isAsterisk())).toList();
        return new CompilationUnitInfo(imports);
    }

    public static NestingInfo getNestingInfo(TypeDeclaration<?> node) {
        String enclosing = null;
        if (node.getParentNode().isPresent() && node.getParentNode().get() instanceof TypeDeclaration) {
            enclosing = ((TypeDeclaration<?>) node.getParentNode().get()).getFullyQualifiedName().orElse(null);
        }
        boolean isLocal = (node instanceof ClassOrInterfaceDeclaration) && ((ClassOrInterfaceDeclaration) node).isLocalClassDeclaration();
        return new NestingInfo(enclosing, node.isNestedType(), isLocal, false);
    }

    public static DeclarationInfo getDeclarationInfo(NodeWithJavadoc<?> node) {
        String javadoc = node.getJavadoc().map(Javadoc::toText).orElse(null);
        DeclarationFlags flags = null;
        List<AnnotationInfo> annotations = List.of();
        if (node instanceof BodyDeclaration<?> bd) {
            flags = getDeclarationFlags(bd);
            annotations = bd.getAnnotations().stream().map(a -> new AnnotationInfo(a.getNameAsString(), a.toString())).toList();
        }
        return new DeclarationInfo(javadoc, flags, annotations);
    }

    private static DeclarationFlags getDeclarationFlags(BodyDeclaration<?> node) {
        boolean isPublic = false;
        boolean isPrivate = false;
        boolean isProtected = false;
        boolean isStatic = false;
        boolean isFinal = false;
        boolean isAbstract = false;

        if (node instanceof NodeWithModifiers<?> nwm) {
            isPublic = nwm.hasModifier(Modifier.Keyword.PUBLIC);
            isPrivate = nwm.hasModifier(Modifier.Keyword.PRIVATE);
            isProtected = nwm.hasModifier(Modifier.Keyword.PROTECTED);
            isStatic = nwm.hasModifier(Modifier.Keyword.STATIC);
            isFinal = nwm.hasModifier(Modifier.Keyword.FINAL);
            isAbstract = nwm.hasModifier(Modifier.Keyword.ABSTRACT);
        }
        boolean isInterface = node instanceof ClassOrInterfaceDeclaration && ((ClassOrInterfaceDeclaration) node).isInterface();
        boolean isEnum = node instanceof EnumDeclaration;
        boolean isAnnotation = node instanceof AnnotationDeclaration;

        return new DeclarationFlags(isPublic, isPrivate, isProtected, isStatic, isFinal, isAbstract, isInterface, isEnum, isAnnotation);
    }

    public static HierarchyInfo getHierarchyInfo(TypeDeclaration<?> node) {
        String superclass = null;
        List<String> interfaces = List.of();
        if (node instanceof ClassOrInterfaceDeclaration cid) {
            superclass = cid.getExtendedTypes().stream().findFirst().map(Helper::resolveType).orElse(null);
            interfaces = cid.getImplementedTypes().stream().map(Helper::resolveType).toList();
        } else if (node instanceof EnumDeclaration ed) {
            interfaces = ed.getImplementedTypes().stream().map(Helper::resolveType).toList();
        }
        return new HierarchyInfo(superclass, interfaces);
    }

    public static List<TypeParameterInfo> getTypeParameterInfo(TypeDeclaration<?> node) {
        if (node instanceof NodeWithTypeParameters) {
            return ((NodeWithTypeParameters<?>) node).getTypeParameters().stream().map(tp -> new TypeParameterInfo(tp.getNameAsString(), tp.getTypeBound().stream().map(Helper::resolveType).collect(Collectors.joining(" & ")))).toList();
        }
        return Collections.emptyList();
    }

    public static EnumConstantInfo getEnumConstantInfo(EnumConstantDeclaration node) {
        return new EnumConstantInfo(node.getNameAsString(), getDeclarationInfo(node));
    }

    public static List<FieldInfo> getFieldInfo(FieldDeclaration node) {
        return node.getVariables().stream().map(v -> new FieldInfo(v.getNameAsString(), resolveType(v.getType()), getDeclarationInfo(node))).toList();
    }

    public static InitializerInfo getInitializerInfo(InitializerDeclaration node) {
        return new InitializerInfo(node.isStatic(), getDeclarationInfo(node));
    }

    public static ConstructorInfo getConstructorInfo(ConstructorDeclaration node) {
        List<ParameterInfo> parameters = node.getParameters().stream().map(p -> new ParameterInfo(p.getNameAsString(), resolveType(p.getType()))).toList();
        return new ConstructorInfo(node.getNameAsString(), parameters, getDeclarationInfo(node));
    }

    public static MethodInfo getMethodInfo(MethodDeclaration node) {
        List<ParameterInfo> parameters = node.getParameters().stream().map(p -> new ParameterInfo(p.getNameAsString(), resolveType(p.getType()))).toList();
        return new MethodInfo(node.getNameAsString(), resolveType(node.getType()), parameters, getDeclarationInfo(node));
    }

    public static AnnotationMemberInfo getAnnotationMemberInfo(AnnotationMemberDeclaration node) {
        return new AnnotationMemberInfo(node.getNameAsString(), resolveType(node.getType()), node.getDefaultValue().map(Object::toString).orElse(null), getDeclarationInfo(node));
    }

    public static ReferenceSummary getReferenceSummary(TypeDeclaration<?> node) {
        Set<String> types = new HashSet<>();
        Set<String> methods = new HashSet<>();
        Set<String> fields = new HashSet<>();

        node.findAll(Type.class).forEach(t -> {
            try {
                types.add(t.resolve().describe());
            } catch (Exception ignored) {
            }
        });
        node.findAll(MethodCallExpr.class).forEach(mc -> {
            try {
                methods.add(mc.resolve().getQualifiedSignature());
            } catch (Exception ignored) {
            }
        });
        node.findAll(ObjectCreationExpr.class).forEach(oc -> {
            try {
                methods.add(oc.resolve().getQualifiedSignature());
            } catch (Exception ignored) {
            }
        });
        node.findAll(FieldAccessExpr.class).forEach(fa -> {
            try {
                fields.add(fa.resolve().getName());
            } catch (Exception ignored) {
            }
        });

        return new ReferenceSummary(
                types.stream().sorted().toList(),
                methods.stream().sorted().toList(),
                fields.stream().sorted().toList()
        );
    }

    public static String resolveType(Type type) {
        try {
            return type.resolve().describe();
        } catch (Exception e) {
            return type.asString();
        }
    }

    public static ResourceSummary writeResourceIndex(Path outputRoot, List<Path> resourceRoots, List<Path> resourceFiles, ObjectMapper mapper) throws IOException {
        Path resourceOutputRoot = outputRoot.resolve("_resources");

        List<ResourceEntry> entries = new ArrayList<>();
        for (Path file : resourceFiles) {
            Path root = resourceRoots.stream().filter(file::startsWith).findFirst().orElseThrow();
            Path relative = root.relativize(file);
            String sourceSet = root.getParent() != null ? root.getParent().getFileName().toString() : "_unknown";
            String module = root.getParent() != null && root.getParent().getParent() != null && root.getParent().getParent().getParent() != null ?
                    root.getParent().getParent().getParent().getFileName().toString() : "_root";

            ResourceEntry entry = new ResourceEntry(
                file.getFileName().toString(),
                module,
                sourceSet,
                getFileExtension(file),
                Files.size(file),
                (isTextFile(file)) ? Files.readAllLines(file).size() : 0
            );

            Path outputPath = resourceOutputRoot.resolve(module).resolve(sourceSet).resolve(relative + ".json");
            Files.createDirectories(outputPath.getParent());
            mapper.writeValue(outputPath.toFile(), entry);
            entries.add(entry);
        }
        return new ResourceSummary(resourceRoots.stream().map(Path::toString).toList(), entries);
    }

    private static String getFileExtension(Path path) {
        String name = path.getFileName().toString();
        int lastDot = name.lastIndexOf('.');
        return lastDot == -1 ? "" : name.substring(lastDot + 1);
    }

    private static boolean isTextFile(Path path) {
        String ext = getFileExtension(path).toLowerCase();
        return Arrays.asList("txt", "json", "xml", "yaml", "yml", "properties", "md").contains(ext);
    }

    static String readableTime(Duration duration) {
        long millis = duration.toMillis();
        long seconds = millis / 1000;
        long minutes = seconds / 60;
        long hours = minutes / 60;
        long days = hours / 24;
        long weeks = days / 7;
        long months = days / 30;
        long years = days / 365;

        var time = "";
        if (years > 0) time += years + "y ";
        if (months > 0) time += months + "m ";
        if (weeks > 0) time += weeks + "w ";
        if (days > 0) time += days + "d ";
        if (hours > 0) time += hours + "h ";
        if (minutes > 0) time += minutes + "m ";
        if (seconds > 0) time += seconds + "s ";
        if ((millis % 1000) > 0) time += (millis % 1000) + "ms";
        if (time.isEmpty()) time = "0s";

        return time;
    }
}
