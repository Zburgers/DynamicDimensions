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
package dev.galacticraft.dynamicdimensions.impl;

import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.portal.TeleportTransition;
import net.minecraft.world.level.storage.LevelData;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;

/**
 * Safe fallback destinations for players that must leave a dynamic dimension.
 */
@ApiStatus.Internal
public final class PlayerEvacuation {
    private PlayerEvacuation() {}

    /**
     * The world spawn, or a safe spot in the overworld if the world spawn is inside {@code excluded} (the level being
     * removed). The position goes through vanilla's spawn finder ({@link ServerPlayer#adjustSpawnLocation}), so the
     * player is never placed inside blocks or above the void.
     */
    public static @NotNull TeleportTransition worldSpawn(@NotNull MinecraftServer server, @NotNull ServerPlayer player, @NotNull ServerLevel excluded) {
        LevelData.RespawnData respawnData = server.getRespawnData();
        ServerLevel target = server.findRespawnDimension();
        if (target == excluded) target = server.overworld();
        BlockPos suggestion = respawnData.dimension() == target.dimension()
                ? respawnData.pos()
                : new BlockPos(0, target.getSeaLevel(), 0);
        BlockPos pos = player.adjustSpawnLocation(target, suggestion);
        return new TeleportTransition(target, Vec3.atBottomCenterOf(pos), Vec3.ZERO, respawnData.yaw(), respawnData.pitch(), TeleportTransition.DO_NOTHING);
    }

    /**
     * {@link dev.galacticraft.dynamicdimensions.api.PlayerRemover#DEFAULT}: the player's personal respawn point (bed,
     * anchor or forced spawn, without consuming anchor charges), else {@link #worldSpawn}.
     */
    public static @NotNull TeleportTransition defaultDestination(@NotNull MinecraftServer server, @NotNull ServerPlayer player) {
        ServerLevel current = player.level();
        TeleportTransition transition = player.findRespawnPositionAndUseSpawnBlock(false, TeleportTransition.DO_NOTHING);
        if (transition.newLevel() == current || transition.missingRespawnBlock()) {
            // the personal spawn is inside the removed level, or its bed/anchor is gone: use the world spawn instead,
            // without vanilla's "no respawn block" message (1.21.1 behaviour)
            transition = worldSpawn(server, player, current);
        }
        return transition;
    }
}
