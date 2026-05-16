package com.jimmy.indexer;

import org.jetbrains.java.decompiler.api.Decompiler;
import org.jetbrains.java.decompiler.main.extern.IFernflowerPreferences;
import org.jetbrains.java.decompiler.main.extern.IResultSaver;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.jar.Manifest;
import java.util.stream.Stream;

public class DecompilerUtility {

    public static void main(String[] args) throws IOException {
        if (args.length < 2) {
            System.out.println("Usage: DecompilerUtility <input_dir_or_jar> <output_dir>");
            return;
        }

        Path inputPath;
        Path outputPath;
        try {
            inputPath = Path.of(args[0]).toAbsolutePath().normalize();
            outputPath = Path.of(args[1]).toAbsolutePath().normalize();
        } catch (Exception e) {
            System.err.println("The file does not exist or is inaccessible: " + e.getMessage());
            e.printStackTrace();
            System.exit(1);
            return;
        }
        File input = inputPath.toFile();
        File output = outputPath.toFile();

        if (!input.exists()) {
            System.out.println("Input does not exist: " + input.getAbsolutePath());
            System.exit(1);
            return;
        }

        boolean folderCreated = output.mkdirs();

        List<File> classFiles;
        if (input.isDirectory()) {
            try (Stream<Path> walk = Files.walk(input.toPath())) {
                classFiles = walk.filter(p -> !Files.isDirectory(p) && p.toString().endsWith(".class"))
                        .map(Path::toFile)
                        .toList();
            }
        } else if (input.getName().endsWith(".jar") || input.getName().endsWith(".zip")) {
            classFiles = Collections.singletonList(input);
        } else {
            System.out.println("Input must be a directory or a jar file.");
            return;
        }

        if (classFiles.isEmpty()) {
            System.out.println("No class files found to decompile.");
            System.exit(1);
            return;
        }

        int batchSize = 100;
        for (int i = 0; i < classFiles.size(); i += batchSize) {
            int end = Math.min(i + batchSize, classFiles.size());
            List<File> batch = classFiles.subList(i, end);
            System.out.print("\rDecompiling batch " + (i / batchSize + 1) + "/" + ((classFiles.size() - 1) / batchSize + 1) + "...");

            Decompiler.Builder builder = new Decompiler.Builder();
            for (File f : batch) {
                builder.inputs(f);
            }
            builder.output(new SimpleResultSaver(output))
                    .option(IFernflowerPreferences.REMOVE_SYNTHETIC, "1")
                    .option(IFernflowerPreferences.REMOVE_BRIDGE, "1")
                    .option(IFernflowerPreferences.ASCII_STRING_CHARACTERS, "1")
                    .option(IFernflowerPreferences.THREADS, "1")
                    .build()
                    .decompile();

            System.gc();
        }
        System.out.println("Decompilation complete.");
    }

    private record SimpleResultSaver(File outputFolder) implements IResultSaver {

        @Override
        public void saveFolder(String path) {
            new File(outputFolder, path != null ? path : "").mkdirs();
        }

        @Override
        public void copyFile(String source, String path, String entryName) {
        }

        @Override
        public void saveClassFile(String path, String qualifiedName, String entryName, String content, int[] mapping) {
            if (content != null && entryName != null) {
                File target = new File(outputFolder, entryName.replace(".class", ".java"));
                target.getParentFile().mkdirs();
                try {
                    Files.writeString(target.toPath(), content);
                } catch (IOException e) {
                    System.err.println("Error writing file: " + e.getMessage());
                }
            }
        }

        @Override
        public void createArchive(String path, String archiveName, Manifest manifest) {
        }

        @Override
        public void saveDirEntry(String path, String archiveName, String entryName) {
        }

        @Override
        public void copyEntry(String source, String path, String archiveName, String entryName) {
        }

        @Override
        public void saveClassEntry(String path, String archiveName, String qualifiedName, String entryName, String content) {
            if (content != null && entryName != null) {
                String name = entryName.endsWith(".class") ? entryName.replace(".class", ".java") : entryName;
                File target = new File(outputFolder, name);
                target.getParentFile().mkdirs();
                try {
                    Files.writeString(target.toPath(), content);
                } catch (IOException e) {
                    System.err.println("Error writing file: " + e.getMessage());
                }
            }
        }

        @Override
        public void saveClassEntry(String path, String archiveName, String qualifiedName, String entryName, String content, int[] mapping) {
            saveClassEntry(path, archiveName, qualifiedName, entryName, content);
        }

        @Override
        public void closeArchive(String path, String archiveName) {
        }
    }
}
