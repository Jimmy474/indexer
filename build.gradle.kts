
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
    maven {
        url = uri("${projectDir}/libs")
    }
}

val indexerEnv by configurations.creating {
    description = "Libraries needed ONLY for resolving symbols during indexing, not for compiling the indexer itself."
}

dependencies {
    implementation("fr.inria.gforge.spoon:spoon-core:11.3.1-beta-8")
    implementation("tools.jackson.core:jackson-databind:3.1.3")
    implementation("com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.21.3")
    implementation("org.vineflower:vineflower:1.12.0")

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

tasks.test {
    useJUnitPlatform()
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

fun extractSourceJarForIndexing(sourceJar: File, moduleRoot: File, onlyResources: Boolean = false) {
    ZipInputStream(Files.newInputStream(sourceJar.toPath())).use { zip ->
        generateSequence { zip.nextEntry }.forEach { entry ->
            if (entry.isDirectory) {
                return@forEach
            }

            val relativePath = Path.of(entry.name).normalize()

            require(!relativePath.isAbsolute && !relativePath.startsWith("..")) {
                "Unsafe zip entry in $sourceJar: ${entry.name}"
            }

            val isJava = entry.name.endsWith(".java")
            if (onlyResources && isJava) {
                return@forEach
            }

            val targetRoot = if (isJava) {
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
    dependsOn("classes")
    inputs.property("indexerDependency", indexerDependency)
    inputs.property("indexerTransitive", indexerTransitive)
    outputs.dir(preparedDependencySources)

    doLast {
        val requested = parseCoordinate(indexerDependency.get())
        val isTransitive = indexerTransitive.get()
        val outputDir = preparedDependencySources.get()

        delete(outputDir)
        outputDir.mkdirs()

        val modules = requested.flatMap { coords ->
            if (isTransitive) {
                val pom = resolveDetachedArtifact(coords, "pom")
                val dependencies = pom?.let { readDependenciesFromPom(it) }.orEmpty()
                (listOf(coords) + dependencies).distinctBy { it.notation }
            } else {
                listOf(coords)
            }
        }.distinctBy { it.notation }

        var prepared = 0

        logger.lifecycle("Preparing ${modules.size} source artifacts for ${requested.joinToString{it.notation}}...")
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
                if (requested.any { it.notation == module.notation }) {
                    error("Could not resolve sources or main artifact for ${module.notation}")
                }

                logger.lifecycle("Skipping ${module.notation}: no artifacts resolved")
                return@forEach
            }

            val moduleRoot = outputDir.resolve(module.artifact)
            if (usingFallback) {
                logger.lifecycle("Decompiling ${module.notation} (sources not found)")
                val inputJar = sourceJar.absolutePath
                val outputSrc = moduleRoot.resolve("src").resolve("main").resolve("java").absolutePath
                val cp = sourceSets.main.get().runtimeClasspath.asPath
                
                val process = ProcessBuilder("java", "-cp", cp, "com.jimmy.indexer.DecompilerUtility", inputJar, outputSrc)
                    .redirectErrorStream(true)
                    .start()
                
                val output = process.inputStream.bufferedReader().readText()
                val exitCode = process.waitFor()
                if (exitCode != 0) {
                    logger.lifecycle("Decompilation Output:\n$output")
                    error("Decompilation failed for ${module.notation} with exit code $exitCode")
                }
                
                extractSourceJarForIndexing(sourceJar, moduleRoot, onlyResources = true)
            } else {
                extractSourceJarForIndexing(sourceJar, moduleRoot)
            }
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
        val gavList = indexerDependency.get().split(";")
        val dependencyObjects = gavList.map { dependencies.create(it.trim()) }.toTypedArray()
        val targetDeps = configurations.detachedConfiguration(*dependencyObjects).resolve()
        val environmentDeps = indexerEnv.resolve()
        val combinedClasspath = (targetDeps + environmentDeps)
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
