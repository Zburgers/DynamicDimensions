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
import net.minecraft.util.FileUtil;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.level.storage.LevelStorageSource;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Guards the on-disk storage of dynamic dimensions.
 *
 * <p>In 26.2 every level (the overworld included) stores its data in {@code <world>/dimensions/<namespace>/<path>}
 * ({@code DimensionType#getStorageFolder}). Identifier paths may contain {@code /}, so ids can nest inside each other
 * ({@code ns:a} vs {@code ns:a/b}, or {@code ns:a/region} pointing into {@code ns:a}'s region files). Vanilla only
 * stops paths from escaping {@code dimensions/}; this class additionally makes sure a dynamic dimension owns its
 * directory exclusively before it is created, loaded or deleted.</p>
 *
 * <p>Everything is anchored to the real path of {@code <world>/dimensions} (which may itself be a link, e.g. to another
 * drive: vanilla writes through it too). Below that root no path component may be a symbolic link, a Windows junction
 * or any other reparse point, and the directory must resolve to exactly the expected real path. Deletion first walks
 * the whole tree with the same rules and the same depth limit as validation, and deletes nothing unless every entry is
 * a plain file or directory: data that cannot be proven to belong to the dimension is kept.</p>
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
    /**
     * Deepest entry below a dimension directory that is inspected, for both validation and deletion. A tree with
     * anything deeper cannot be verified, so it is refused (and never deleted).
     */
    static final int MAX_DEPTH = 32;

    private DimensionStorage() {}

    /**
     * @param storage the world storage
     * @param key the dimension whose directory is checked
     * @param otherKeys every other dimension known to the server (loaded, pending or registered); {@code key} itself is ignored
     * @return a description of the problem, or {@code null} if {@code key} may use its storage directory
     */
    public static @Nullable String findProblem(@NotNull LevelStorageSource.LevelStorageAccess storage, @NotNull ResourceKey<Level> key, @NotNull Collection<ResourceKey<Level>> otherKeys) {
        Resolved resolved = resolve(storage, key, otherKeys);
        return resolved.problem;
    }

    /**
     * Deletes exactly the storage directory of {@code key} and everything below it. Nothing is deleted unless
     * {@link #findProblem} accepts the directory and every entry below it, up to {@link #MAX_DEPTH}, is a plain file or
     * directory (no links, junctions, devices or deeper trees).
     *
     * @return {@code true} if the directory is gone afterwards
     */
    public static boolean deleteOwnedDirectory(@NotNull LevelStorageSource.LevelStorageAccess storage, @NotNull ResourceKey<Level> key, @NotNull Collection<ResourceKey<Level>> otherKeys) {
        Resolved resolved = resolve(storage, key, otherKeys);
        if (resolved.problem != null) {
            Constants.LOGGER.error("Refusing to delete the data of dimension {}: {}", key.identifier(), resolved.problem);
            return false;
        }
        Path dir = resolved.dir;
        if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) return true;
        try {
            // first prove ownership of the whole tree, then delete it with the same checks (in case it changed meanwhile)
            walk(dir, false);
            walk(dir, true);
            return true;
        } catch (IOException | RuntimeException e) {
            Constants.LOGGER.error("Refusing to delete (the rest of) the data of dimension {} at {}: {}", key.identifier(), dir, e.toString());
            return false;
        }
    }

    private record Resolved(@Nullable Path dir, @Nullable String problem) {
        static Resolved problem(String problem) {
            return new Resolved(null, problem);
        }
    }

    /**
     * Validates {@code key}'s id and storage directory and returns the directory, as a real path below the real
     * {@code dimensions} root.
     */
    private static Resolved resolve(LevelStorageSource.LevelStorageAccess storage, ResourceKey<Level> key, Collection<ResourceKey<Level>> otherKeys) {
        List<String> components = components(key.identifier());
        String idProblem = checkComponents(components);
        if (idProblem != null) return Resolved.problem(idProblem);

        Path dimensions;
        Path lexical;
        try {
            dimensions = storage.getLevelPath(LevelResource.ROOT).resolve("dimensions").toAbsolutePath().normalize();
            lexical = storage.getDimensionPath(key).toAbsolutePath().normalize();
        } catch (RuntimeException e) {
            return Resolved.problem("storage directory is invalid: " + e.getMessage());
        }
        if (!lexical.equals(resolveAll(dimensions, components))) {
            return Resolved.problem("storage directory " + lexical + " is not where it is expected inside the dimensions folder");
        }

        // 1. overlap with any other dimension the server knows about (loaded, pending creation or registered stem)
        for (ResourceKey<Level> other : otherKeys) {
            if (other.equals(key)) continue;
            List<String> otherComponents = components(other.identifier());
            if (otherComponents.equals(components)) {
                return Resolved.problem("storage directory is shared with dimension " + other.identifier());
            }
            if (startsWith(otherComponents, components)) {
                return Resolved.problem("storage directory contains the directory of dimension " + other.identifier());
            }
            if (startsWith(components, otherComponents)) {
                return Resolved.problem("storage directory is inside the directory of dimension " + other.identifier());
            }
        }

        // 2. the real root: everything below it is checked component by component
        Path root;
        try {
            root = Files.exists(dimensions) ? dimensions.toRealPath() : dimensions;
        } catch (IOException e) {
            return Resolved.problem("could not resolve the dimensions folder " + dimensions + ": " + e.getMessage());
        }
        if (Files.exists(root) && !Files.isDirectory(root)) {
            return Resolved.problem("the dimensions folder " + root + " is not a directory");
        }
        Path dir = resolveAll(root, components);

        // 3. what is actually on disk: no links, junctions or files on the way down, no dimension data above us
        Path current = root;
        boolean exists = true;
        for (int i = 0; i < components.size(); i++) {
            current = current.resolve(components.get(i));
            BasicFileAttributes attrs;
            try {
                attrs = Files.readAttributes(current, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            } catch (NoSuchFileException e) {
                exists = false;
                break;
            } catch (IOException e) {
                return Resolved.problem("could not inspect storage path component " + current + ": " + e.getMessage());
            }
            String entryProblem = checkEntry(current, attrs);
            if (entryProblem != null) return Resolved.problem(entryProblem);
            if (!attrs.isDirectory()) {
                return Resolved.problem("storage path component " + current + " is not a directory");
            }
            // components 1 .. n-2 are the directories between the namespace folder and ours
            if (i > 0 && i < components.size() - 1 && looksLikeDimensionData(current)) {
                return Resolved.problem("parent directory " + current + " contains another dimension's data");
            }
        }
        if (!exists) return new Resolved(dir, null);

        // 4. the directory must be exactly what it looks like (catches aliases the checks above cannot name)
        try {
            Path real = dir.toRealPath();
            if (!real.equals(dir)) {
                return Resolved.problem("storage directory " + dir + " resolves to " + real);
            }
        } catch (IOException e) {
            return Resolved.problem("could not resolve storage directory " + dir + ": " + e.getMessage());
        }

        // 5. ... and no other dimension's data below us, as deep as deletion would reach
        String nested = findNestedDimension(dir);
        if (nested != null) return Resolved.problem(nested);
        return new Resolved(dir, null);
    }

    private static List<String> components(Identifier id) {
        List<String> list = new ArrayList<>();
        list.add(id.getNamespace());
        for (String segment : id.getPath().split("/", -1)) list.add(segment);
        return list;
    }

    private static @Nullable String checkComponents(List<String> components) {
        for (int i = 0; i < components.size(); i++) {
            String component = components.get(i);
            String what = i == 0 ? "namespace" : "path segment";
            if (component.isEmpty() || component.equals(".") || component.equals("..")) {
                return what + " '" + component + "' is not allowed (empty, '.' and '..' are rejected)";
            }
            // a trailing '.' is dropped by Windows (an alias of the name without it), and device names are not files
            if (!FileUtil.isPathPartPortable(component)) {
                return what + " '" + component + "' is not a portable file name (trailing '.' or reserved device name)";
            }
            if (i > 0 && RESERVED_SEGMENTS.contains(component)) {
                return "path segment '" + component + "' is reserved for dimension data folders";
            }
        }
        return null;
    }

    private static boolean startsWith(List<String> list, List<String> prefix) {
        return list.size() > prefix.size() && list.subList(0, prefix.size()).equals(prefix);
    }

    private static Path resolveAll(Path base, List<String> components) {
        Path p = base;
        for (String c : components) p = p.resolve(c);
        return p;
    }

    /**
     * @return a problem if the entry is a symbolic link, a Windows junction/reparse point or anything but a plain file
     * or directory (NOFOLLOW attributes report a junction as a directory that is also "other")
     */
    private static @Nullable String checkEntry(Path path, BasicFileAttributes attrs) {
        if (attrs.isSymbolicLink()) return path + " is a symbolic link";
        if (attrs.isOther()) return path + " is a junction, reparse point or special file";
        if (!attrs.isDirectory() && !attrs.isRegularFile()) return path + " is neither a file nor a directory";
        return null;
    }

    /**
     * Walks {@code dir} without following links, refusing (by throwing) anything {@link #checkEntry} rejects or
     * anything deeper than {@link #MAX_DEPTH}; deletes every entry if {@code delete} is set.
     */
    private static void walk(Path dir, boolean delete) throws IOException {
        Files.walkFileTree(dir, EnumSet.noneOf(FileVisitOption.class), MAX_DEPTH + 1, new SimpleFileVisitor<>() {
            private void check(Path path, BasicFileAttributes attrs) throws IOException {
                if (!path.startsWith(dir)) throw new IOException(path + " is outside of " + dir);
                if (dir.relativize(path).getNameCount() > MAX_DEPTH && !path.equals(dir)) {
                    throw new IOException(path + " is deeper than " + MAX_DEPTH + " levels and cannot be verified");
                }
                String problem = checkEntry(path, attrs);
                if (problem != null) throw new IOException(problem);
            }

            @Override
            public @NotNull FileVisitResult preVisitDirectory(@NotNull Path directory, @NotNull BasicFileAttributes attrs) throws IOException {
                check(directory, attrs);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public @NotNull FileVisitResult visitFile(@NotNull Path file, @NotNull BasicFileAttributes attrs) throws IOException {
                check(file, attrs);
                if (delete) Files.delete(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public @NotNull FileVisitResult postVisitDirectory(@NotNull Path directory, @Nullable IOException exc) throws IOException {
                if (exc != null) throw exc;
                if (delete) Files.delete(directory);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static boolean isPlainDirectory(Path path) throws IOException {
        BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        return attrs.isDirectory() && !attrs.isOther() && !attrs.isSymbolicLink();
    }

    private static boolean looksLikeDimensionData(Path dir) {
        for (String name : RESERVED_SEGMENTS) {
            if (Files.isDirectory(dir.resolve(name), LinkOption.NOFOLLOW_LINKS)) return true;
        }
        return false;
    }

    /**
     * Looks for another dimension's data below {@code dir}, skipping {@code dir}'s own data folders. A tree deeper than
     * {@link #MAX_DEPTH} cannot be verified and is reported as a problem.
     */
    private static @Nullable String findNestedDimension(Path dir) {
        try (Stream<Path> children = Files.list(dir)) {
            for (Path child : (Iterable<Path>) children::iterator) {
                if (!isPlainDirectory(child)) continue; // links and junctions are not followed (deletion refuses them)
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
        try (Stream<Path> children = Files.list(dir)) {
            for (Path child : (Iterable<Path>) children::iterator) {
                if (!isPlainDirectory(child)) continue;
                if (depth + 1 > MAX_DEPTH) {
                    return "storage directory is nested deeper than " + MAX_DEPTH + " levels at " + child + " and cannot be verified";
                }
                String found = scan(child, depth + 1);
                if (found != null) return found;
            }
        }
        return null;
    }
}
