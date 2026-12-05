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

package dev.galacticraft.dynamicdimensions.impl.command;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.exceptions.DynamicCommandExceptionType;
import com.mojang.brigadier.exceptions.SimpleCommandExceptionType;
import com.mojang.brigadier.tree.LiteralCommandNode;
import dev.galacticraft.dynamicdimensions.api.DynamicDimensionRegistry;
import dev.galacticraft.dynamicdimensions.impl.Constants;
import dev.galacticraft.dynamicdimensions.impl.DynamicDimensionRegistryImpl;
import net.minecraft.commands.CommandBuildContext;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.CompoundTagArgument;
import net.minecraft.commands.arguments.DimensionArgument;
import net.minecraft.commands.arguments.IdentifierArgument;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.RegistryOps;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.permissions.Permission;
import net.minecraft.server.permissions.PermissionCheck;
import net.minecraft.server.permissions.PermissionLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.dimension.BuiltinDimensionTypes;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.levelgen.FlatLevelSource;
import net.minecraft.world.level.levelgen.flat.FlatLevelGeneratorSettings;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;

import java.util.function.Predicate;


/**
 * Commands for creating, unloading, and deleting dynamic dimensions
 */
@ApiStatus.Internal
public final class DynamicDimensionsCommands {
    private static final DynamicCommandExceptionType CANNOT_CREATE = new DynamicCommandExceptionType(reason ->
            Component.translatableWithFallback("command.dynamicdimensions.create.error", "Cannot create a dimension with this id!")
                    .append(" (" + reason + ")"));
    private static final SimpleCommandExceptionType CANNOT_DELETE = new SimpleCommandExceptionType(
            Component.translatableWithFallback("command.dynamicdimensions.delete.error", "Cannot destroy this dimension!"));
    private static final SimpleCommandExceptionType REMOVAL_FAILED = new SimpleCommandExceptionType(
            Component.translatableWithFallback("command.dynamicdimensions.delete.failed", "Removing the dimension failed; see the server log."));

    private DynamicDimensionsCommands() {}

    /**
     * The permission required by {@code /dynamicdimension} and its alias {@code /dyndim} (a Brigadier redirect does not
     * check the target's requirement, so both roots carry it).
     * {@code command_permission_level} is validated to 0..4 when the config is loaded.
     */
    public static @NotNull Predicate<CommandSourceStack> permission() {
        return Commands.hasPermission(new PermissionCheck.Require(new Permission.HasCommandLevel(PermissionLevel.byId(Constants.CONFIG.commandPermissionLevel()))));
    }

    /**
     * Registers debug commands. Called whenever the server builds its command dispatcher (server start and
     * {@code /reload}), so {@code enable_commands} and {@code command_permission_level} are read at that point.
     *
     * @param dispatcher the server command dispatcher
     * @param registryAccess registry lookup for dynamic registries
     * @param environment the command environment
     */
    public static void register(@NotNull CommandDispatcher<CommandSourceStack> dispatcher, CommandBuildContext registryAccess, Commands.CommandSelection environment) {
        if (!Constants.CONFIG.enableCommands()) return;
        Predicate<CommandSourceStack> permission = permission();
        LiteralCommandNode<CommandSourceStack> root = dispatcher.register(Commands.literal("dynamicdimension")
                .requires(permission)
                .then(Commands.literal("create")
                        .then(Commands.argument("id", IdentifierArgument.id())
                                .then(Commands.argument("chunk_generator", CompoundTagArgument.compoundTag())
                                        .then(Commands.argument("dimension_type", CompoundTagArgument.compoundTag())
                                                .executes(ctx -> createFromNbt(ctx, true))))
                                .executes(ctx -> createDefault(ctx, true))))
                .then(Commands.literal("load")
                        .then(Commands.argument("id", IdentifierArgument.id())
                                .then(Commands.argument("chunk_generator", CompoundTagArgument.compoundTag())
                                        .then(Commands.argument("dimension_type", CompoundTagArgument.compoundTag())
                                                .executes(ctx -> createFromNbt(ctx, false))))
                                .executes(ctx -> createDefault(ctx, false))))
                .then(Commands.literal("unload")
                        .then(Commands.argument("id", DimensionArgument.dimension())
                                .executes(ctx -> remove(ctx, false))))
                .then(Commands.literal("delete")
                        .then(Commands.argument("id", DimensionArgument.dimension())
                                .executes(ctx -> remove(ctx, true)))));
        dispatcher.register(Commands.literal("dyndim").requires(permission).redirect(root));
    }

    private static int createFromNbt(CommandContext<CommandSourceStack> ctx, boolean create) throws CommandSyntaxException {
        RegistryOps<Tag> ops = ctx.getSource().registryAccess().createSerializationContext(NbtOps.INSTANCE);
        ChunkGenerator generator = ChunkGenerator.CODEC.decode(ops, CompoundTagArgument.getCompoundTag(ctx, "chunk_generator")).getOrThrow().getFirst();
        DimensionType type = DimensionType.DIRECT_CODEC.decode(ops, CompoundTagArgument.getCompoundTag(ctx, "dimension_type")).getOrThrow().getFirst();
        return create(ctx, generator, type, create);
    }

    private static int createDefault(CommandContext<CommandSourceStack> ctx, boolean create) throws CommandSyntaxException {
        RegistryAccess access = ctx.getSource().registryAccess();
        ChunkGenerator generator = new FlatLevelSource(FlatLevelGeneratorSettings.getDefault(access.lookupOrThrow(Registries.BIOME), access.lookupOrThrow(Registries.STRUCTURE_SET), access.lookupOrThrow(Registries.PLACED_FEATURE)));
        return create(ctx, generator, copyOverworldType(access), create);
    }

    private static int create(CommandContext<CommandSourceStack> ctx, ChunkGenerator generator, DimensionType type, boolean create) throws CommandSyntaxException {
        Identifier id = IdentifierArgument.getId(ctx, "id");
        DynamicDimensionRegistryImpl registry = (DynamicDimensionRegistryImpl) DynamicDimensionRegistry.from(ctx.getSource().getServer());
        String problem = registry.findCreateProblem(id, type);
        if (problem != null) throw CANNOT_CREATE.create(problem);
        ServerLevel level = create ? registry.createDynamicDimension(id, generator, type) : registry.loadDynamicDimension(id, generator, type);
        if (level == null) throw CANNOT_CREATE.create("see the server log");
        ctx.getSource().sendSuccess(() -> Component.translatableWithFallback(create ? "command.dynamicdimensions.create.success" : "command.dynamicdimensions.load.success",
                create ? "Created dimension %s" : "Loaded dimension %s", id.toString()), true);
        return 1;
    }

    private static int remove(CommandContext<CommandSourceStack> ctx, boolean delete) throws CommandSyntaxException {
        ResourceKey<Level> key = DimensionArgument.getDimension(ctx, "id").dimension();
        DynamicDimensionRegistryImpl registry = (DynamicDimensionRegistryImpl) DynamicDimensionRegistry.from(ctx.getSource().getServer());
        if (!registry.canDeleteDimension(key)) throw CANNOT_DELETE.create();
        boolean ok = delete ? registry.deleteDynamicDimension(key.identifier(), null) : registry.unloadDynamicDimension(key.identifier(), null);
        if (!ok) throw REMOVAL_FAILED.create();
        boolean queued = registry.isRemovalPending(key);
        ctx.getSource().sendSuccess(() -> Component.translatableWithFallback(
                queued ? "command.dynamicdimensions.remove.queued" : (delete ? "command.dynamicdimensions.delete.success" : "command.dynamicdimensions.unload.success"),
                queued ? "Dimension %s will be removed at the start of the next tick" : (delete ? "Deleted dimension %s" : "Unloaded dimension %s"),
                key.identifier().toString()), true);
        return 1;
    }

    /**
     * A new (non-identical) copy of the overworld dimension type. The registry rejects registering the same instance twice.
     */
    @ApiStatus.Internal
    public static @NotNull DimensionType copyOverworldType(@NotNull RegistryAccess access) {
        DimensionType o = access.lookupOrThrow(Registries.DIMENSION_TYPE).getOrThrow(BuiltinDimensionTypes.OVERWORLD).value();
        return new DimensionType(o.hasFixedTime(), o.hasSkyLight(), o.hasCeiling(), o.hasEnderDragonFight(), o.coordinateScale(),
                o.minY(), o.height(), o.logicalHeight(), o.infiniburn(), o.ambientLight(), o.monsterSettings(), o.skybox(),
                o.cardinalLightType(), o.attributes(), o.timelines(), o.defaultClock());
    }
}
