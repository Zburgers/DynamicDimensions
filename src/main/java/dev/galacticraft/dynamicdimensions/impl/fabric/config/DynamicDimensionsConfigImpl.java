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

package dev.galacticraft.dynamicdimensions.impl.fabric.config;

import com.google.gson.FieldNamingPolicy;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import com.google.gson.annotations.Expose;
import dev.galacticraft.dynamicdimensions.impl.Constants;
import dev.galacticraft.dynamicdimensions.impl.config.DynamicDimensionsConfig;
import net.fabricmc.loader.api.FabricLoader;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.Contract;
import org.jetbrains.annotations.NotNull;

import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

@ApiStatus.Internal
public final class DynamicDimensionsConfigImpl implements DynamicDimensionsConfig {
    private static final Gson GSON = new GsonBuilder()
            .disableHtmlEscaping()
            .setPrettyPrinting()
            .setFieldNamingPolicy(FieldNamingPolicy.LOWER_CASE_WITH_UNDERSCORES)
            .create();
    public static final int MIN_PERMISSION_LEVEL = 0;
    public static final int MAX_PERMISSION_LEVEL = 4;
    @Expose
    private boolean enableCommands;
    @Expose
    private int commandPermissionLevel;

    private DynamicDimensionsConfigImpl() {
        this(false, 2);
    }

    private DynamicDimensionsConfigImpl(boolean enableCommands, int commandPermissionLevel) {
        this.enableCommands = enableCommands;
        this.commandPermissionLevel = commandPermissionLevel;
    }

    /**
     * Reads {@code config/dynamic_dimensions.json} (writing the defaults if it does not exist). Called once, at mod
     * initialisation; the file is not re-read afterwards.
     */
    public static @NotNull DynamicDimensionsConfigImpl create() {
        File file = FabricLoader.getInstance().getConfigDir().resolve("dynamic_dimensions.json").toFile();
        if (file.exists()) {
            DynamicDimensionsConfigImpl config;
            try (FileReader json = new FileReader(file, StandardCharsets.UTF_8)) {
                config = GSON.fromJson(json, DynamicDimensionsConfigImpl.class);
            } catch (IOException | JsonParseException e) {
                throw new RuntimeException("Dynamic Dimensions: failed to read configuration file " + file + ": " + e.getMessage(), e);
            }
            if (config == null) {
                throw new RuntimeException("Dynamic Dimensions: configuration file " + file + " is empty");
            }
            config.sanitize(file);
            return config;
        } else {
            DynamicDimensionsConfigImpl config = new DynamicDimensionsConfigImpl();
            try {
                Files.createDirectories(FabricLoader.getInstance().getConfigDir());
                try (FileWriter writer = new FileWriter(file, StandardCharsets.UTF_8)) {
                    GSON.toJson(config, writer);
                }
            } catch (IOException e) {
                Constants.LOGGER.error("Failed to write config file!", e);
            }
            return config;
        }
    }

    private void sanitize(File file) {
        this.commandPermissionLevel = sanitizePermissionLevel(this.commandPermissionLevel, file.toString());
    }

    /**
     * Fails closed: an out-of-range permission level becomes {@link #MAX_PERMISSION_LEVEL} (owners only) instead of
     * being clamped down to 0 (everyone) by {@code PermissionLevel.byId}.
     */
    public static int sanitizePermissionLevel(int value, @NotNull String source) {
        if (isValidPermissionLevel(value)) return value;
        Constants.LOGGER.warn("Invalid command_permission_level {} in {} (expected {}..{}); using {}",
                value, source, MIN_PERMISSION_LEVEL, MAX_PERMISSION_LEVEL, MAX_PERMISSION_LEVEL);
        return MAX_PERMISSION_LEVEL;
    }

    public static boolean isValidPermissionLevel(int value) {
        return value >= MIN_PERMISSION_LEVEL && value <= MAX_PERMISSION_LEVEL;
    }

    @Override
    public boolean enableCommands() {
        return this.enableCommands;
    }

    @Override
    public int commandPermissionLevel() {
        return this.commandPermissionLevel;
    }

    @Override
    public void enableCommands(boolean value) {
        this.enableCommands = value;
    }

    @Override
    public void commandPermissionLevel(int value) {
        if (!isValidPermissionLevel(value)) {
            throw new IllegalArgumentException("command permission level must be " + MIN_PERMISSION_LEVEL + ".." + MAX_PERMISSION_LEVEL + ", got " + value);
        }
        this.commandPermissionLevel = value;
    }

    @Contract(pure = true)
    @Override
    public @NotNull String toString() {
        return "DynamicDimensionsConfigImpl{" +
                "enableCommands=" + enableCommands +
                ", commandPermissionLevel=" + commandPermissionLevel +
                '}';
    }
}
