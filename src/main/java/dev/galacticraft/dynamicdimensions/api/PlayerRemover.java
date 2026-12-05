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

import dev.galacticraft.dynamicdimensions.impl.PlayerEvacuation;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec3;

/**
 * Removes players from a {@link net.minecraft.world.level.Level}.
 */
@FunctionalInterface
public interface PlayerRemover {
    /**
     * Attempts to bring players to their personal spawn point, otherwise to the default (world) spawn point,
     * and as a last resort to the overworld spawn point.
     * Never consumes respawn anchor charges and never targets the level that is being removed. The world/overworld
     * fallback goes through vanilla's spawn finder, so the player is not placed inside blocks.
     */
    PlayerRemover DEFAULT = (server, player) -> {
        player.sendSystemMessage(Component.translatable("command.dynamicdimensions.delete.removed", player.level().dimension().identifier().toString()), true);
        player.teleport(PlayerEvacuation.defaultDestination(server, player));
        player.setDeltaMovement(Vec3.ZERO);
    };

    /**
     * Called when a player must be removed from the level.
     * If the player is still in the level afterwards, {@link #DEFAULT} is used for that player, then a forced move to
     * the world spawn; if the player still cannot be moved, the dimension is not removed.
     *
     * @param server The server instance
     * @param player The player to be removed
     */
    void removePlayer(MinecraftServer server, ServerPlayer player);
}
