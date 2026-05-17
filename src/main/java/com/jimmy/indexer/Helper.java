package com.jimmy.indexer;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import spoon.Launcher;
import spoon.reflect.CtModel;
import spoon.reflect.declaration.CtType;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentLinkedQueue;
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

        recreateDirectory(outputRoot);

        List<Path> resourceRoots = findResourceRoots(rootFolder);
        List<Path> resourceFiles;
        try (Stream<Path> stream = resourceRoots.stream().flatMap(root -> {
            try { return Files.walk(root); } catch (IOException e) { return Stream.empty(); }
        })) {
            resourceFiles = stream.filter(p -> !Files.isDirectory(p)).distinct().sorted().toList();
        }

        List<File> sourceFiles = new ArrayList<>();
        try (Stream<Path> paths = Files.walk(rootFolder)) {
            paths.filter(Files::isRegularFile)
                    .filter(p -> p.toString().endsWith(".java"))
                    .forEach(p -> sourceFiles.add(p.toFile()));
        }

        int threads = Math.clamp(Runtime.getRuntime().availableProcessors() - 1, 1, 16);
        String mode = config.source() != null ? "source" : "dependency";

        System.out.println("Input mode: " + mode + (config.dependency() != null ? " (" + config.dependency() + ")" : ""));
        System.out.println("Found " + sourceFiles.size() + " total Java files.");
        System.out.println("Using " + threads + " worker threads for JSON serialization");

        Launcher launcher = new Launcher();
        launcher.getEnvironment().setNoClasspath(true);
        launcher.getEnvironment().setIgnoreSyntaxErrors(true);

        if (config.classpath() != null && !config.classpath().isBlank()) {
            launcher.getEnvironment().setSourceClasspath(config.classpath().split(File.pathSeparator));
        }

        for (File f : sourceFiles) {
            launcher.addInputResource(f.getAbsolutePath());
        }

        System.out.println("Building Spoon AST Model (Lenient Mode)...");
        launcher.buildModel();
        CtModel model = launcher.getModel();
        List<CtType<?>> allTypes = new ArrayList<>(model.getAllTypes());
        System.out.println("Model built successfully. Found " + allTypes.size() + " types. Generating JSON...");

        ObjectMapper mapper = createObjectMapper(config.prettyPrint());
        ConcurrentLinkedQueue<ParseFailure> failures = new ConcurrentLinkedQueue<>();
        ConcurrentLinkedQueue<IndexEntry> manifestEntries = new ConcurrentLinkedQueue<>();
        AtomicInteger totalCompleted = new AtomicInteger(0);

        allTypes.parallelStream().forEach(type -> {
            if (type.getQualifiedName().startsWith("org.spongepowered.include")) {
                return;
            }

            try {
                SpoonTypeIndexer indexer = new SpoonTypeIndexer();
                TypeIndex index = indexer.createIndex(type);

                Path outputPath = outputRoot.resolve(index.packageName().replace('.', File.separatorChar)).resolve(index.name() + ".json");
                Files.createDirectories(outputPath.getParent());
                mapper.writeValue(outputPath.toFile(), index);

                manifestEntries.add(new IndexEntry(index.packageName(), index.name(), index.qualifiedName(), index.kind()));

                int current = totalCompleted.incrementAndGet();
                synchronized (System.out) {
                    System.out.printf("\rProgress: %d files processed...", current);
                }
            } catch (Exception e) {
                failures.add(new ParseFailure(type.getQualifiedName(), e.getMessage()));
            }
        });
        System.out.println();

        if (!failures.isEmpty()) {
            mapper.writeValue(outputRoot.resolve("_failures.json").toFile(), failures);
        }

        ResourceSummary resourceSummary = writeResourceIndex(outputRoot, resourceRoots, resourceFiles, mapper);
        List<IndexEntry> entries = manifestEntries.stream().sorted(Comparator.comparing(IndexEntry::qualifiedName)).toList();
        long packageCount = entries.stream().map(IndexEntry::packageName).distinct().count();
        Duration duration = Duration.between(started, Instant.now());

        IndexManifest manifest = new IndexManifest(Instant.now().toString(), config.source() != null ? "source" : "dependency", config.dependency(), duration.toMillis(), entries.size(), failures.size(), (int) packageCount, entries.size(), resourceSummary, entries);

        mapper.writeValue(outputRoot.resolve("manifest.json").toFile(), manifest);

        System.out.println("\nDONE in " + readableTime(duration));
        System.out.println("Output: " + outputRoot);
        System.out.println("Types indexed successfully: " + entries.size());
        if (!failures.isEmpty()) {
            System.out.println("Failed types: " + failures.size() + " (See _failures.json)");
        }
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
