
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory

plugins {
    java
    application
}

group = "com.jimmy"
version = "1.0-SNAPSHOT"

repositories {
    mavenCentral()
    maven("https://maven.fabricmc.net/")
    maven {
        url = uri("${projectDir}/libs")
    }
}

dependencies {
    implementation("com.github.javaparser:javaparser-symbol-solver-core:3.28.0")
    implementation("tools.jackson.core:jackson-databind:3.1.3")
    implementation("com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.21.3")
    implementation("net.fabricmc.fabric-api:fabric-api:0.146.1+26.1.2")
    implementation("com.mojang:minecraft:26.1.2")
    implementation("org.vineflower:vineflower:1.12.0")
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(25))
    }
}

application {
    mainClass.set("com.jimmy.indexer.Main")
}

tasks.test {
    useJUnitPlatform()
}

data class DependencyCoordinate(val group: String, val artifact: String, val version: String) {
    val notation: String get() = "$group:$artifact:$version"
}

fun parseCoordinate(notation: String): DependencyCoordinate {
    val parts = notation.split(":")

    require(parts.size == 3) { "Use group:artifact:version for indexerDependency, got: $notation" }

    return DependencyCoordinate(parts[0], parts[1], parts[2])
}

fun safeDependencyName(notation: String): String {
    return notation.replace(Regex("[^A-Za-z0-9_.-]"), "_")
}

fun resolveTransitiveDependencies(
    coordinate: DependencyCoordinate
): List<DependencyCoordinate> {

    val configuration = configurations.detachedConfiguration(dependencies.create(coordinate.notation))
    val resolved = configuration.resolvedConfiguration.firstLevelModuleDependencies
    return resolved.flatMap { dependency ->
        dependency.allModuleArtifacts.map {
            DependencyCoordinate(it.moduleVersion.id.group, it.name, it.moduleVersion.id.version)
        }
    }.distinctBy { it.notation }
}

fun resolveDetachedArtifact(coordinate: DependencyCoordinate, suffix: String): File? {
    val dependencyNotation = when (suffix) {
        "sources" -> "${coordinate.group}:${coordinate.artifact}:${coordinate.version}:sources@jar"
        "pom" -> "${coordinate.group}:${coordinate.artifact}:${coordinate.version}@pom"
        "jar" -> "${coordinate.group}:${coordinate.artifact}:${coordinate.version}@jar"
        else -> error("Unsupported artifact suffix: $suffix")
    }
    val configuration = configurations.detachedConfiguration(dependencies.create(dependencyNotation))
    configuration.isTransitive = false

    return runCatching { configuration.resolve().singleOrNull() }.getOrNull()
}

fun readDependenciesFromPom(pom: File): List<DependencyCoordinate> {
    val document = DocumentBuilderFactory.newInstance()
        .newDocumentBuilder()
        .parse(pom)
    val nodes = document.getElementsByTagName("dependency")
    val dependencies = mutableListOf<DependencyCoordinate>()

    for (i in 0 until nodes.length) {
        val dependency = nodes.item(i)
        val children = dependency.childNodes
        var groupId = ""
        var artifactId = ""
        var version = ""

        for (j in 0 until children.length) {
            val child = children.item(j)
            when (child.nodeName) {
                "groupId" -> groupId = child.textContent.trim()
                "artifactId" -> artifactId = child.textContent.trim()
                "version" -> version = child.textContent.trim()
            }
        }

        if (groupId.isNotBlank() && artifactId.isNotBlank() && version.isNotBlank()) {
            dependencies.add(DependencyCoordinate(groupId, artifactId, version))
        }
    }

    return dependencies.sortedBy { it.artifact }
}

fun extractSourceJarForIndexing(sourceJar: File, moduleRoot: File) {
    ZipInputStream(Files.newInputStream(sourceJar.toPath())).use { zip ->
        generateSequence { zip.nextEntry }.forEach { entry ->
            if (entry.isDirectory) {
                return@forEach
            }

            val relativePath = Path.of(entry.name).normalize()

            require(!relativePath.isAbsolute && !relativePath.startsWith("..")) {
                "Unsafe zip entry in $sourceJar: ${entry.name}"
            }

            val targetRoot = if (entry.name.endsWith(".java")) {
                moduleRoot.toPath().resolve("src").resolve("main").resolve("java")
            } else {
                moduleRoot.toPath().resolve("src").resolve("main").resolve("resources")
            }
            val target = targetRoot.resolve(relativePath).normalize()

            require(target.startsWith(targetRoot.normalize())) {
                "Unsafe zip target in $sourceJar: ${entry.name}"
            }

            Files.createDirectories(target.parent)
            Files.copy(zip, target, StandardCopyOption.REPLACE_EXISTING)
        }
    }
}

val declaredDependency = providers.provider {
    configurations.getByName("implementation").dependencies
        .firstOrNull { it.group != null && it.version != null }
        ?.let { "${it.group}:${it.name}:${it.version}" }
        ?: error("No dependency is declared. Set -PindexerDependency=<group:artifact:version>.")
}
val indexerDependency = providers.gradleProperty("indexerDependency").orElse(declaredDependency)
val indexerOutput = providers.gradleProperty("indexerOutput").orElse("library-index")
val indexerTransitive = providers.gradleProperty("indexerTransitive").map { it.toBoolean() }.orElse(false)
val indexerPrettyPrint = providers.gradleProperty("pretty").map { it.toBoolean() }.orElse(false)
val preparedDependencySources = indexerDependency.map {
    layout.buildDirectory.dir("indexer-dependencies/${safeDependencyName(it)}").get().asFile
}

tasks.register("prepareIndexerDependencySources") {
    description = "prepare sources for indexing a dependency"
    inputs.property("indexerDependency", indexerDependency)
    inputs.property("indexerTransitive", indexerTransitive)
    outputs.dir(preparedDependencySources)

    doLast {
        val requested = parseCoordinate(indexerDependency.get())
        val isTransitive = indexerTransitive.get()
        val outputDir = preparedDependencySources.get()

        delete(outputDir)
        outputDir.mkdirs()

        val modules = if (isTransitive) {
            val pom = resolveDetachedArtifact(requested, "pom")
            val dependencies = pom?.let { readDependenciesFromPom(it) }.orEmpty()
            (listOf(requested) + dependencies).distinctBy { it.notation }
        } else {
            listOf(requested)
        }

        var prepared = 0

        modules.forEach { module ->
            var sourceJar = resolveDetachedArtifact(module, "sources")
            var usingFallback = false

            if (sourceJar == null) {
                sourceJar = resolveDetachedArtifact(module, "jar")
                if (sourceJar != null) {
                    usingFallback = true
                }
            }

            if (sourceJar == null) {
                if (module.notation == requested.notation) {
                    error("Could not resolve sources or main artifact for ${module.notation}")
                }

                logger.lifecycle("Skipping ${module.notation}: no artifacts resolved")
                return@forEach
            }

            if (usingFallback) {
                logger.lifecycle("Using main JAR as fallback for ${module.notation} (sources not found)")
            }

            extractSourceJarForIndexing(sourceJar, outputDir.resolve(module.artifact))
            prepared++
        }

        logger.lifecycle("Prepared $prepared/${modules.size} source artifacts at $outputDir")
    }
}

tasks.register<JavaExec>("indexDependency") {
    group = "indexing"
    description = "Resolve dependency sources with Gradle, extract them, and generate the library index."
    dependsOn("classes", "prepareIndexerDependencySources")
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("com.jimmy.indexer.Main")

    doFirst {
        args = listOf(
            "--prepared-dependency", preparedDependencySources.get().absolutePath,
            "--dependency", indexerDependency.get(),
            "--output", indexerOutput.get(),
            "--pretty", indexerPrettyPrint.get().toString()
        )
    }
}

val indexerDecompileInput = providers.gradleProperty("indexerDecompileInput")
val indexerDecompileOutput = providers.gradleProperty("indexerDecompileOutput")

tasks.register<JavaExec>("decompile") {
    group = "indexing"
    description = "Decompile a JAR or directory of class files."
    dependsOn("classes")
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("com.jimmy.indexer.DecompilerUtility")

    doFirst {
        val input = indexerDecompileInput.getOrNull() ?: error("Set -PindexerDecompileInput=<path>")
        val output = indexerDecompileOutput.getOrNull() ?: error("Set -PindexerDecompileOutput=<path>")
        args = listOf(input, output)
    }
}

val indexerSource = providers.gradleProperty("indexerSource")

tasks.register<JavaExec>("indexSource") {
    group = "indexing"
    description = "Index a local source directory."
    dependsOn("classes")
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("com.jimmy.indexer.Main")

    doFirst {
        val sourcePath = indexerSource.getOrNull() ?: error("Set -PindexerSource=<path to source>")
        args = listOf(
            "--source", file(sourcePath).absolutePath,
            "--output", indexerOutput.get()
        )
    }
}
