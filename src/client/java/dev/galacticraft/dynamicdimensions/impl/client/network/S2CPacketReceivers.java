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

package dev.galacticraft.dynamicdimensions.impl.client.network;

import dev.galacticraft.dynamicdimensions.impl.network.S2CPackets;
import dev.galacticraft.dynamicdimensions.impl.registry.RegistryUtil;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import org.jetbrains.annotations.ApiStatus;

@ApiStatus.Internal
public final class S2CPacketReceivers {
    private S2CPacketReceivers() {}

    public static void registerReceivers() {
        // Fabric runs play payload handlers on the client thread, in order with vanilla packets.
        ClientPlayNetworking.registerGlobalReceiver(S2CPackets.CreateDimension.TYPE, (payload, context) -> {
            ClientPacketListener handler = context.client().getConnection();
            if (handler == null) return;
            if (!sharesServerRegistries(context.client())) {
                RegistryUtil.registerUnfreezeExact(handler.registryAccess().lookupOrThrow(Registries.DIMENSION_TYPE), payload.id(), payload.dimensionType());
            }
            handler.levels().add(ResourceKey.create(Registries.DIMENSION, payload.id()));
        });
        ClientPlayNetworking.registerGlobalReceiver(S2CPackets.RemoveDimension.TYPE, (payload, context) -> {
            ClientPacketListener handler = context.client().getConnection();
            if (handler == null) return;
            if (!sharesServerRegistries(context.client())) {
                RegistryUtil.unregister(handler.registryAccess().lookupOrThrow(Registries.DIMENSION_TYPE), payload.id());
            }
            handler.levels().remove(ResourceKey.create(Registries.DIMENSION, payload.id()));
        });
    }

    /**
     * When this client hosts the integrated server (singleplayer / LAN host) it uses the server's registry instances
     * (see {@code ClientConfigurationPacketListenerImpl#handleConfigurationFinished}), so the server has already added
     * or removed the dimension type and the client must not do it a second time. Remote and LAN-guest clients have
     * their own copy and mirror the change.
     */
    private static boolean sharesServerRegistries(Minecraft client) {
        return client.getSingleplayerServer() != null;
    }
}
