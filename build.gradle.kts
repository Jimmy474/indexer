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
    maven("https://repo.spongepowered.org/maven/")
    maven("https://repo.carm.cc/repository/maven-public/")
    maven("https://libraries.minecraft.net/")
    maven("https://maven.artifacts.atlassian.com/")
    maven { url = uri("${projectDir}/libs") }
}

val indexerEnv by configurations.creating {
    description = "Libraries needed ONLY for resolving symbols during indexing, not for compiling the indexer itself."
}

dependencies {
    implementation("fr.inria.gforge.spoon:spoon-core:11.3.1-beta-8")
    implementation("com.google.code.gson:gson:2.14.0")

    indexerEnv("net.fabricmc.fabric-api:fabric-api:0.146.1+26.1.2")
    indexerEnv("net.fabricmc:fabric-loader:0.18.4")
    indexerEnv("com.mojang:minecraft:26.1.2")
    indexerEnv("org.spongepowered:mixin:0.8.7")
    indexerEnv("org.spongepowered:spongeapi:14.0.0")
    indexerEnv("org.jetbrains:annotations:26.0.2")
    indexerEnv("com.mojang:datafixerupper:8.0.16")
    indexerEnv("com.mojang:brigadier:1.2.9")
    indexerEnv("com.mojang:authlib:3.13.56")
    indexerEnv("com.mojang:logging:1.2.7")
    indexerEnv("com.mojang:jtracy:1.0.29")
    indexerEnv("org.joml:joml:1.10.8")
    indexerEnv("io.github.llamalad7:mixinextras-fabric:0.5.4")
    indexerEnv("io.netty:netty-all:4.2.13.Final")
    indexerEnv("org.objectweb.asm:org.objectweb.asm:3.3.1.v201105211655")
    indexerEnv("org.jspecify:jspecify:1.0.0")
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(25))
    }
}

application {
    mainClass.set("com.jimmy.indexer.Main")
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
val indexerSource = providers.gradleProperty("indexerSource")

val preparedDependencySources = indexerDependency.map {
    layout.buildDirectory.dir("indexer-dependencies/${it.replace(Regex("[^A-Za-z0-9_.-]"), "_")}").get().asFile
}

data class DependencyCoordinate(val group: String, val artifact: String, val version: String) {
    val notation: String get() = "$group:$artifact:$version"
}

fun parseCoordinate(notation: String): List<DependencyCoordinate> {
    return notation.split(";").map {
        val parts = it.split(":")
        require(parts.size == 3) { "Use group:artifact:version for indexerDependency, got: $it" }
        DependencyCoordinate(parts[0], parts[1], parts[2])
    }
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
    val document = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(pom)
    val nodes = document.getElementsByTagName("dependency")
    val deps = mutableListOf<DependencyCoordinate>()

    for (i in 0 until nodes.length) {
        val children = nodes.item(i).childNodes
        var groupId = ""
        var artifactId = ""
        var version = ""

        for (j in 0 until children.length) {
            when (children.item(j).nodeName) {
                "groupId" -> groupId = children.item(j).textContent.trim()
                "artifactId" -> artifactId = children.item(j).textContent.trim()
                "version" -> version = children.item(j).textContent.trim()
            }
        }
        if (groupId.isNotBlank() && artifactId.isNotBlank() && version.isNotBlank()) {
            deps.add(DependencyCoordinate(groupId, artifactId, version))
        }
    }
    return deps.sortedBy { it.artifact }
}

fun extractSourceJarForIndexing(sourceJar: File, moduleRoot: File, onlyResources: Boolean = false) {
    ZipInputStream(Files.newInputStream(sourceJar.toPath())).use { zip ->
        generateSequence { zip.nextEntry }.forEach { entry ->
            if (entry.isDirectory) return@forEach

            val relativePath = Path.of(entry.name).normalize()
            require(!relativePath.isAbsolute && !relativePath.startsWith("..")) { "Unsafe zip entry: ${entry.name}" }

            val isJava = entry.name.endsWith(".java")
            if (onlyResources && isJava) return@forEach

            val targetRoot = moduleRoot.toPath().resolve("src").resolve("main").resolve(if (isJava) "java" else "resources")
            val target = targetRoot.resolve(relativePath).normalize()

            Files.createDirectories(target.parent)
            Files.copy(zip, target, StandardCopyOption.REPLACE_EXISTING)
        }
    }
}

tasks.register("prepareIndexerDependencySources") {
    group = "indexing"
    description = "Downloads and extracts published sources."
    dependsOn("classes")
    inputs.property("indexerDependency", indexerDependency)
    inputs.property("indexerTransitive", indexerTransitive)
    outputs.dir(preparedDependencySources)

    doLast {
        val requested = parseCoordinate(indexerDependency.get())
        val outputDir = preparedDependencySources.get().apply { delete(); mkdirs() }

        val modules = requested.flatMap { coords ->
            if (indexerTransitive.get()) {
                val pom = resolveDetachedArtifact(coords, "pom")
                listOf(coords) + (pom?.let { readDependenciesFromPom(it) } ?: emptyList())
            } else listOf(coords)
        }.distinctBy { it.notation }

        var prepared = 0
        logger.lifecycle("Preparing ${modules.size} source artifacts...")

        modules.forEach { module ->
            val sourceJar = resolveDetachedArtifact(module, "sources")

            if (sourceJar == null) {
                logger.lifecycle("Skipping ${module.notation}: No published -sources.jar found.")
                return@forEach
            }

            val moduleRoot = outputDir.resolve(module.artifact)
            extractSourceJarForIndexing(sourceJar, moduleRoot)
            prepared++
        }

        logger.lifecycle("Successfully extracted $prepared out of ${modules.size} artifacts.")
    }
}

tasks.register<JavaExec>("indexDependency") {
    group = "indexing"
    description = "Generates the Spoon library index from dependency sources."
    dependsOn("classes", "prepareIndexerDependencySources")
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("com.jimmy.indexer.Main")
    maxHeapSize = "8G"

    doFirst {
        val targetDeps = configurations.detachedConfiguration(
            *indexerDependency.get().split(";").map { dependencies.create(it.trim()) }.toTypedArray()
        ).resolve()

        val combinedClasspath = (targetDeps + indexerEnv.resolve())
            .distinctBy { it.absolutePath }
            .joinToString(File.pathSeparator) { it.absolutePath }

        args = listOf(
            "--prepared-dependency", preparedDependencySources.get().absolutePath,
            "--dependency", indexerDependency.get(),
            "--output", indexerOutput.get(),
            "--pretty", indexerPrettyPrint.get().toString(),
            "--classpath", combinedClasspath
        )
    }
}

tasks.register<JavaExec>("indexSource") {
    group = "indexing"
    description = "Generates the Spoon library index from a local source directory."
    dependsOn("classes")
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("com.jimmy.indexer.Main")
    maxHeapSize = "8G"

    doFirst {
        args = listOf(
            "--source", file(indexerSource.getOrNull() ?: error("Set -PindexerSource=<path>")).absolutePath,
            "--output", indexerOutput.get(),
            "--pretty", indexerPrettyPrint.get().toString()
        )
    }
}