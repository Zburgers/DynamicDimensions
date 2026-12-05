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

package dev.galacticraft.dynamicdimensions.api;

import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.portal.TeleportTransition;
import net.minecraft.world.phys.Vec3;

/**
 * Removes players from a {@link net.minecraft.world.level.Level}.
 */
@FunctionalInterface
public interface PlayerRemover {
    /**
     * Attempts to bring players to their personal spawn point, otherwise to the default (world) spawn point,
     * and as a last resort to the overworld spawn point.
     * Never consumes respawn anchor charges and never targets the level that is being removed.
     */
    PlayerRemover DEFAULT = (server, player) -> {
        ServerLevel current = player.level();
        player.sendSystemMessage(Component.translatable("command.dynamicdimensions.delete.removed", current.dimension().identifier().toString()), true);

        // personal respawn point (bed / anchor / forced), resolved the same way vanilla respawning does
        TeleportTransition transition = player.findRespawnPositionAndUseSpawnBlock(false, TeleportTransition.DO_NOTHING);
        if (transition.newLevel() == current || transition.missingRespawnBlock()) {
            // personal spawn is inside the removed level (or its bed/anchor is gone); use the world spawn instead,
            // without vanilla's "no respawn block" message (1.21.1 behaviour)
            transition = TeleportTransition.createDefault(player, TeleportTransition.DO_NOTHING);
        }
        if (transition.newLevel() == current) {
            ServerLevel overworld = server.overworld();
            transition = new TeleportTransition(overworld, Vec3.atBottomCenterOf(overworld.getRespawnData().pos()), Vec3.ZERO,
                    overworld.getRespawnData().yaw(), overworld.getRespawnData().pitch(), TeleportTransition.DO_NOTHING);
        }
        player.teleport(transition);
        player.setDeltaMovement(Vec3.ZERO);
    };

    /**
     * Called when a player must be removed from the level.
     * May cause unexpected behaviour if the player is not actually removed from the level.
     *
     * @param server The server instance
     * @param player The player to be removed
     */
    void removePlayer(MinecraftServer server, ServerPlayer player);
}
