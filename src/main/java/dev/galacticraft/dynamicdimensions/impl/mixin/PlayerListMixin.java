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
package dev.galacticraft.dynamicdimensions.impl.mixin;

import dev.galacticraft.dynamicdimensions.api.DynamicDimensionRegistry;
import dev.galacticraft.dynamicdimensions.impl.Constants;
import dev.galacticraft.dynamicdimensions.impl.DynamicDimensionRegistryImpl;
import dev.galacticraft.dynamicdimensions.impl.PlayerEvacuation;
import net.minecraft.network.Connection;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.players.PlayerList;
import net.minecraft.world.level.portal.TeleportTransition;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(PlayerList.class)
public abstract class PlayerListMixin {
    @Shadow
    @Final
    private MinecraftServer server;

    /**
     * The spawn level of a joining player is chosen during the configuration phase ({@code PrepareSpawnTask}). If that
     * level is a dynamic dimension that was removed in the meantime, place the player at the world spawn instead of
     * in the closed level.
     */
    @Inject(method = "placeNewPlayer", at = @At("HEAD"))
    private void relocateFromRemovedLevel(Connection connection, ServerPlayer player, CommonListenerCookie cookie, CallbackInfo ci) {
        ServerLevel level = player.level();
        if (this.server.getLevel(level.dimension()) == level) return;
        TeleportTransition target = PlayerEvacuation.worldSpawn(this.server, player, level);
        Constants.LOGGER.warn("{} was joining into {}, which was removed while they were connecting; placing them in {}",
                player.getScoreboardName(), level.dimension().identifier(), target.newLevel().dimension().identifier());
        player.setServerLevel(target.newLevel());
        player.snapTo(target.position(), target.yRot(), target.xRot());
    }

    /**
     * Before the login packet (which references dimension types by raw id): reconcile dimension types created or
     * removed after this player's configuration-phase registry snapshot.
     */
    @Inject(method = "placeNewPlayer", at = @At(value = "INVOKE", target = "Lnet/minecraft/server/network/ServerGamePacketListenerImpl;suspendFlushing()V"))
    private void syncDynamicDimensions(Connection connection, ServerPlayer player, CommonListenerCookie cookie, CallbackInfo ci) {
        ((DynamicDimensionRegistryImpl) DynamicDimensionRegistry.from(this.server)).syncJoiningPlayer(player);
    }

    /**
     * Fabric's {@code JOIN} event runs between the sync above and the player's insertion into the player list; until
     * here the registry sends dimension changes to the joining player separately.
     */
    @Inject(method = "placeNewPlayer", at = @At("RETURN"))
    private void endJoinWindow(Connection connection, ServerPlayer player, CommonListenerCookie cookie, CallbackInfo ci) {
        ((DynamicDimensionRegistryImpl) DynamicDimensionRegistry.from(this.server)).onPlayerPlaced(player);
    }
}
