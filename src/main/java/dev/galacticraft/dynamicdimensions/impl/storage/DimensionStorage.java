/*
 * Copyright (c) 2021-2026 Team Galacticraft
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */
package dev.galacticraft.dynamicdimensions.impl.storage;

import dev.galacticraft.dynamicdimensions.impl.Constants;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.LevelStorageSource;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Collection;
import java.util.EnumSet;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Guards the on-disk storage of dynamic dimensions.
 *
 * <p>In 26.2 every level (the overworld included) stores its data in {@code <world>/dimensions/<namespace>/<path>}
 * ({@code DimensionType#getStorageFolder}). Identifier paths may contain {@code /}, so ids can nest inside each other
 * ({@code ns:a} vs {@code ns:a/b}, or {@code ns:a/region} pointing into {@code ns:a}'s region files). Vanilla only
 * stops paths from escaping {@code dimensions/}; this class additionally makes sure a dynamic dimension owns its
 * directory exclusively before it is created, loaded or deleted, and that deletion never follows symlinks or leaves
 * that exact directory.</p>
 */
@ApiStatus.Internal
public final class DimensionStorage {
    /**
     * Sub-folders vanilla writes into a dimension directory (region: ChunkMap, poi: ChunkMap/SectionStorage,
     * entities: ServerLevel/EntityStorage, data: ServerChunkCache/SavedDataStorage). A directory containing any of them
     * holds a dimension's data. An id may not use them as a path segment, so they can never be part of another
     * dimension's directory path.
     */
    public static final Set<String> RESERVED_SEGMENTS = Set.of("region", "entities", "poi", "data");
    private static final int MAX_SCAN_DEPTH = 32;

    private DimensionStorage() {}

    /**
     * @param storage the world storage
     * @param key the dimension whose directory is checked
     * @param otherKeys every other dimension known to the server (loaded, pending or registered); {@code key} itself is ignored
     * @return a description of the problem, or {@code null} if {@code key} may use its storage directory
     */
    public static @Nullable String findProblem(@NotNull LevelStorageSource.LevelStorageAccess storage, @NotNull ResourceKey<Level> key, @NotNull Collection<ResourceKey<Level>> otherKeys) {
        Identifier id = key.identifier();
        if (id.getNamespace().equals(".")) {
            return "namespace '.' is not allowed for a dynamic dimension";
        }
        String[] segments = id.getPath().split("/", -1);
        for (String segment : segments) {
            if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) {
                return "path segment '" + segment + "' is not allowed (empty, '.' and '..' segments are rejected)";
            }
            if (RESERVED_SEGMENTS.contains(segment)) {
                return "path segment '" + segment + "' is reserved for dimension data folders";
            }
        }

        Path dir;
        try {
            dir = storage.getDimensionPath(key).toAbsolutePath().normalize();
        } catch (RuntimeException e) {
            return "storage directory is invalid: " + e.getMessage();
        }
        Path namespaceDir = ancestor(dir, segments.length);
        Path root = namespaceDir.getParent();
        if (root == null || !dir.startsWith(root) || dir.equals(root) || dir.getNameCount() != root.getNameCount() + 1 + segments.length) {
            return "storage directory " + dir + " is not inside the dimensions folder";
        }

        // 1. overlap with any other dimension the server knows about (loaded, pending creation or registered stem)
        for (ResourceKey<Level> other : otherKeys) {
            if (other.equals(key)) continue;
            Path otherDir;
            try {
                otherDir = storage.getDimensionPath(other).toAbsolutePath().normalize();
            } catch (RuntimeException e) {
                continue;
            }
            if (otherDir.equals(dir)) {
                return "storage directory is shared with dimension " + other.identifier();
            }
            if (otherDir.startsWith(dir)) {
                return "storage directory contains the directory of dimension " + other.identifier();
            }
            if (dir.startsWith(otherDir)) {
                return "storage directory is inside the directory of dimension " + other.identifier();
            }
        }

        // 2. what is actually on disk: no symlinks on the way down, no dimension data above us
        Path current = namespaceDir;
        for (int i = 0; i <= segments.length; i++) {
            if (i > 0) current = current.resolve(segments[i - 1]);
            if (Files.isSymbolicLink(current)) {
                return "storage path component " + current + " is a symbolic link";
            }
            if (!Files.exists(current, LinkOption.NOFOLLOW_LINKS)) break;
            if (!Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)) {
                return "storage path component " + current + " is not a directory";
            }
            if (i > 0 && i < segments.length && looksLikeDimensionData(current)) {
                return "parent directory " + current + " contains another dimension's data";
            }
        }

        // 3. ... and no other dimension's data below us
        if (Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            String nested = findNestedDimension(dir);
            if (nested != null) return nested;
        }
        return null;
    }

    /**
     * Deletes exactly {@code storage.getDimensionPath(key)} and everything below it, without following symbolic links
     * (a link is removed, never its target). The caller must have validated the directory with {@link #findProblem}.
     *
     * @return {@code true} if the directory is gone afterwards
     */
    public static boolean deleteOwnedDirectory(@NotNull LevelStorageSource.LevelStorageAccess storage, @NotNull ResourceKey<Level> key, @NotNull Collection<ResourceKey<Level>> otherKeys) {
        String problem = findProblem(storage, key, otherKeys);
        if (problem != null) {
            Constants.LOGGER.error("Refusing to delete the data of dimension {}: {}", key.identifier(), problem);
            return false;
        }
        Path dir = storage.getDimensionPath(key).toAbsolutePath().normalize();
        if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) return true;
        try {
            // walkFileTree without FOLLOW_LINKS reports links as files, so Files.delete removes the link itself
            Files.walkFileTree(dir, EnumSet.noneOf(java.nio.file.FileVisitOption.class), Integer.MAX_VALUE, new SimpleFileVisitor<>() {
                @Override
                public @NotNull FileVisitResult visitFile(@NotNull Path file, @NotNull BasicFileAttributes attrs) throws IOException {
                    ensureInside(dir, file);
                    Files.delete(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public @NotNull FileVisitResult postVisitDirectory(@NotNull Path directory, @Nullable IOException exc) throws IOException {
                    if (exc != null) throw exc;
                    ensureInside(dir, directory);
                    Files.delete(directory);
                    return FileVisitResult.CONTINUE;
                }
            });
            return true;
        } catch (IOException | RuntimeException e) {
            Constants.LOGGER.error("Failed to delete the data of dimension {} at {}", key.identifier(), dir, e);
            return false;
        }
    }

    private static void ensureInside(Path dir, Path path) throws IOException {
        if (!path.toAbsolutePath().normalize().startsWith(dir)) {
            throw new IOException("Refusing to delete " + path + " outside of " + dir);
        }
    }

    private static Path ancestor(Path path, int levels) {
        Path p = path;
        for (int i = 0; i < levels && p != null; i++) p = p.getParent();
        return p;
    }

    private static boolean looksLikeDimensionData(Path dir) {
        for (String name : RESERVED_SEGMENTS) {
            if (Files.isDirectory(dir.resolve(name), LinkOption.NOFOLLOW_LINKS)) return true;
        }
        return false;
    }

    /**
     * Looks for another dimension's data below {@code dir}, skipping {@code dir}'s own data folders.
     */
    private static @Nullable String findNestedDimension(Path dir) {
        try (Stream<Path> children = Files.list(dir)) {
            for (Path child : (Iterable<Path>) children::iterator) {
                if (!Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)) continue;
                if (RESERVED_SEGMENTS.contains(child.getFileName().toString())) continue; // our own data
                String found = scan(child, 1);
                if (found != null) return found;
            }
        } catch (IOException e) {
            return "could not inspect storage directory " + dir + ": " + e.getMessage();
        }
        return null;
    }

    private static @Nullable String scan(Path dir, int depth) throws IOException {
        if (looksLikeDimensionData(dir)) {
            return "storage directory contains another dimension's data at " + dir;
        }
        if (depth >= MAX_SCAN_DEPTH) return null;
        try (Stream<Path> children = Files.list(dir)) {
            for (Path child : (Iterable<Path>) children::iterator) {
                if (!Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)) continue;
                String found = scan(child, depth + 1);
                if (found != null) return found;
            }
        }
        return null;
    }
}
