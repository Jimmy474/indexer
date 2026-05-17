package com.jimmy.indexer;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.github.javaparser.JavaParser;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.StaticJavaParser;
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
import com.github.javaparser.symbolsolver.resolution.typesolvers.*;

import java.io.File;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static com.github.javaparser.ast.Node.SYMBOL_RESOLVER_KEY;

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
        String classpath = null;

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
                case "--classpath":
                    classpath = args[++i];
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

        if(classpath == null) {
            throw new RuntimeException("Missing required argument: --classpath");
        }

        Path outputRoot = Paths.get(output);

        if (preparedDependency != null) {
            String coordinates = parseDependencyCoordinate(dependency).stream().map(DependencyCoordinate::getNotation).collect(Collectors.joining(";"));
            return new IndexerConfig(null, classpath, Paths.get(preparedDependency), coordinates, outputRoot, prettyPrint);
        } else if (dependency != null) {
            String coordinates = parseDependencyCoordinate(dependency).stream().map(DependencyCoordinate::getNotation).collect(Collectors.joining(";"));
            throw new RuntimeException("Dependency source locations are resolved by Gradle. Use: .\\gradlew.bat indexDependency -PindexerDependency=" + coordinates);
        } else {
            return new IndexerConfig(Paths.get(source), classpath,null, null, outputRoot, prettyPrint);
        }
    }

    private static void printUsage() {
        System.out.println("Usage:");
        System.out.println("  .\\gradlew.bat run --args=\"--source <path to root> --output <output dir name>\"");
        System.out.println("  .\\gradlew.bat indexDependency -PindexerOutput=<output dir name>");
        System.out.println("  .\\gradlew.bat indexDependency -PindexerDependency=<group:artifact:version> -PindexerOutput=<output dir name>");
    }

    public static List<DependencyCoordinate> parseDependencyCoordinate(String notation) {
        return Arrays.stream(notation.split(";")).map(dependency -> {
            String[] parts = dependency.split(":");
            if (parts.length != 3) {
                throw new RuntimeException("Dependency must use group:artifact:version notation, got: " + dependency);
            }
            return new DependencyCoordinate(parts[0], parts[1], parts[2]);
        }).toList();
    }

    public static void runIndexer(IndexerConfig config) throws Exception {
        Instant started = Instant.now();
        Path rootFolder = config.source() != null ? config.source().toAbsolutePath().normalize() : config.preparedDependency().toAbsolutePath().normalize();
        Path outputRoot = config.output().toAbsolutePath().normalize();
        List<Path> sourceRoots = findSourceRoots(rootFolder);
        List<Path> resourceRoots = findResourceRoots(rootFolder);

        recreateDirectory(outputRoot);

        List<Path> sourceFiles;
        try (Stream<Path> stream = sourceRoots.stream().flatMap(root -> {
            try {
                return Files.walk(root);
            } catch (IOException e) {
                return Stream.empty();
            }
        })) {
            sourceFiles = stream.filter(p -> p.toString().endsWith(".java")).distinct().sorted().toList();
        }

        List<Path> resourceFiles;
        try (Stream<Path> stream = resourceRoots.stream().flatMap(root -> {
            try {
                return Files.walk(root);
            } catch (IOException e) {
                return Stream.empty();
            }
        })) {
            resourceFiles = stream.filter(p -> !Files.isDirectory(p)).distinct().sorted().toList();
        }

        int threads = Math.clamp(Runtime.getRuntime().availableProcessors() - 1, 1, 5);
        String mode = config.source() != null ? "source" : "dependency";

        System.out.println("Found " + sourceRoots.size() + " source roots");
        System.out.println("Found " + sourceFiles.size() + " Java files");
        System.out.println("Found " + resourceRoots.size() + " resource roots");
        System.out.println("Found " + resourceFiles.size() + " resource files");
        System.out.println("Input mode: " + mode + (config.dependency() != null ? " (" + config.dependency() + ")" : ""));
        System.out.println("Using " + threads + " worker threads");

        CombinedTypeSolver sharedTypeSolver = new CombinedTypeSolver();
        if (config.classpath() != null && !config.classpath().isBlank()) {
            String[] entries = config.classpath().split(File.pathSeparator);
            List<URL> urls = new ArrayList<>();

            for (String entry : entries) {
                try {
                    urls.add(new File(entry).toURI().toURL());
                } catch (Exception e) {
                    System.err.println("Invalid classpath entry: " + entry);
                }
            }

            URLClassLoader targetClassLoader = new URLClassLoader(urls.toArray(new URL[0]), null);

            System.out.println("Adding " + urls.size() + " classpath entries via ClassLoaderTypeSolver");
            sharedTypeSolver.add(new ClassLoaderTypeSolver(targetClassLoader));
        }
        for (Path root : sourceRoots) {
            System.out.println("Adding " + root + " to JavaParserTypeSolver");
            sharedTypeSolver.add(new JavaParserTypeSolver(root));
        }
        sharedTypeSolver.add(new ReflectionTypeSolver());

        JavaSymbolSolver symbolSolver = new JavaSymbolSolver(sharedTypeSolver);
        ParserConfiguration parserConfiguration = new ParserConfiguration().setSymbolResolver(symbolSolver);
        StaticJavaParser.setConfiguration(parserConfiguration);
        StaticJavaParser.getParserConfiguration().setSymbolResolver(symbolSolver);
        ThreadLocal<JavaParser> parserFactory = ThreadLocal.withInitial(() -> new JavaParser(parserConfiguration));
        ObjectMapper mapper = createObjectMapper(config.prettyPrint());
        AtomicInteger completed = new AtomicInteger(0);
        ConcurrentLinkedQueue<ParseFailure> failures = new ConcurrentLinkedQueue<>();
        ConcurrentLinkedQueue<IndexEntry> manifestEntries = new ConcurrentLinkedQueue<>();

        try (ForkJoinPool pool = new ForkJoinPool(threads)) {
            List<Callable<Void>> tasks = sourceFiles.stream().map(file -> (Callable<Void>) () -> {
                JavaParser parser = parserFactory.get();
                try {
                    parser.parse(file).getResult().ifPresentOrElse(cu -> {
                        cu.setData(SYMBOL_RESOLVER_KEY, symbolSolver);

                        Path sourceRoot = sourceRoots.stream().filter(file::startsWith).findFirst().orElseThrow();
                        List<IndexedType> localIndexes = new ArrayList<>();

                        try {
                            new IndexVisitor(sourceRoot, outputRoot, localIndexes).visit(cu, null);
                        } catch (Throwable visitorError) {
                            System.err.println("\n[Warning] Visitor encountered partial type resolution issues in " + file.getFileName() + ": " + visitorError.getMessage());
                        }

                        if (!localIndexes.isEmpty()) {
                            for (IndexedType indexedType : localIndexes) {
                                try {
                                    Path outputPath = indexedType.outputPath();
                                    Files.createDirectories(outputPath.getParent());
                                    mapper.writeValue(outputPath.toFile(), indexedType.index());
                                    manifestEntries.add(new IndexEntry(
                                            indexedType.index().packageName(),
                                            indexedType.index().name(),
                                            indexedType.index().qualifiedName(),
                                            indexedType.index().kind()
                                    ));
                                } catch (Exception writeError) {
                                    System.err.println("\n[Error] Failed to write index JSON file for " + file.getFileName() + ": " + writeError.getMessage());
                                }
                            }
                        } else {
                            System.out.println("\n[Info] Parsed " + file.getFileName() + " successfully, but no indexed types were extracted.");
                        }

                    }, () -> failures.add(new ParseFailure(file.toString(), "No compilation unit produced")));
                } catch (Exception e) {
                    System.err.println("Failed to parse " + file + ": " + e);
                } finally {
                    int done = completed.incrementAndGet();
                    float percent = done * 100f / sourceFiles.size();
                    System.out.printf("\rProgress : %.2f%% (%d/%d)", percent, done, sourceFiles.size());
                }
                return null;
            }).toList();
            pool.invokeAll(tasks);
        }
        System.out.println();


        if (!failures.isEmpty()) {
            mapper.writeValue(outputRoot.resolve("_failures.json").toFile(), failures);
        }

        ResourceSummary resourceSummary = writeResourceIndex(outputRoot, resourceRoots, resourceFiles, mapper);
        List<IndexEntry> entries = manifestEntries.stream().sorted(Comparator.comparing(IndexEntry::qualifiedName)).toList();
        long packageCount = entries.stream().map(IndexEntry::packageName).distinct().count();
        Duration duration = Duration.between(started, Instant.now());
        IndexManifest manifest = new IndexManifest(Instant.now().toString(), config.source() != null ? "source" : "dependency", config.dependency(), duration.toMillis(), sourceFiles.size() - failures.size(), failures.size(), (int) packageCount, entries.size(), resourceSummary, entries);

        mapper.writeValue(outputRoot.resolve("manifest.json").toFile(), manifest);

        System.out.println("DONE in " + readableTime(duration));
        System.out.println("Output: " + outputRoot);
        System.out.println("Files parsed: " + manifest.filesParsed() + "/" + sourceFiles.size());
        System.out.println("Types: " + entries.size());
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
            List<Path> standardRoots = walk.filter(p -> Files.isDirectory(p) && p.getFileName().toString().equals("resources") && p.getParent() != null && p.getParent().getFileName().toString().equals("main") && p.getParent().getParent() != null && p.getParent().getParent().getFileName().toString().equals("src")).map(Path::toAbsolutePath).map(Path::normalize).sorted().toList();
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
                walk.sorted(Comparator.reverseOrder()).map(Path::toFile).forEach(File::delete);
            }
        }
        Files.createDirectories(path);
    }

    public static Path toOutputPath(String qualifiedName) {
        return Paths.get(qualifiedName.replace('.', File.separatorChar) + ".json");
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
            if (t.isClassOrInterfaceType() && t.asClassOrInterfaceType().isTypeParameter()) {
                return;
            }

            String resolved = resolveType(t);
            if (resolved != null && !resolved.isBlank()) {
                types.add(resolved);
            }
        });

        node.findAll(MethodCallExpr.class).forEach(mc -> safeResolution(() -> methods.add(mc.resolve().getQualifiedSignature())));

        node.findAll(ObjectCreationExpr.class).forEach(oc -> safeResolution(() -> methods.add(oc.resolve().getQualifiedSignature())));

        node.findAll(FieldAccessExpr.class).forEach(fa -> safeResolution(() -> fields.add(fa.resolve().getName())));

        return new ReferenceSummary(
                types.stream().sorted().toList(),
                methods.stream().sorted().toList(),
                fields.stream().sorted().toList()
        );
    }


    public static String resolveType(Type type) {
        try {
            if (type.toString().equals("var") || isLambdaInferredType(type)) {
                return "";
            }
            return type.resolve().describe();
        } catch (UnsupportedOperationException | IllegalArgumentException e) {
            return "";
        } catch (Exception e) {
            return type.toString();
        }
    }

    private static boolean isLambdaInferredType(Type type) {
        return type.getParentNode()
                .map(parent -> parent instanceof Parameter)
                .orElse(false) && type.toString().isBlank();
    }

    public static void safeResolution(Runnable callable){
        try{
            callable.run();
        }catch(UnsupportedOperationException | IllegalStateException | IllegalArgumentException e){
            System.err.println("Possibly Java Parser Error," + e);
        }
    }

    public static ResourceSummary writeResourceIndex(Path outputRoot, List<Path> resourceRoots, List<Path> resourceFiles, ObjectMapper mapper) throws IOException {
        Path resourceOutputRoot = outputRoot.resolve("_resources");

        List<ResourceEntry> entries = new ArrayList<>();
        for (Path file : resourceFiles) {
            Path root = resourceRoots.stream().filter(file::startsWith).findFirst().orElseThrow();
            Path relative = root.relativize(file);
            String sourceSet = root.getParent() != null ? root.getParent().getFileName().toString() : "_unknown";
            String module = root.getParent() != null && root.getParent().getParent() != null && root.getParent().getParent().getParent() != null ? root.getParent().getParent().getParent().getFileName().toString() : "_root";

            ResourceEntry entry = new ResourceEntry(file.getFileName().toString(), module, sourceSet, getFileExtension(file), Files.size(file), (isTextFile(file)) ? Files.readAllLines(file).size() : 0);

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
        long hours = duration.toHours();
        long minutes = duration.toMinutesPart();
        int seconds = duration.toSecondsPart();
        int millis = duration.toMillisPart();

        StringBuilder sb = new StringBuilder();
        if (hours > 0) sb.append(hours).append("h ");
        if (minutes > 0) sb.append(minutes).append("m ");
        if (seconds > 0) sb.append(seconds).append("s ");
        if (millis > 0) sb.append(millis).append("ms");

        return sb.isEmpty() ? "0ms" : sb.toString().trim();
    }
}
