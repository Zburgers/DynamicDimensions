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

import dev.galacticraft.dynamicdimensions.impl.Constants;
import dev.galacticraft.dynamicdimensions.impl.network.S2CPackets;
import io.netty.handler.codec.DecoderException;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.dimension.DimensionType;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@ApiStatus.Internal
public final class S2CPacketReceivers {
    /**
     * How long the network thread waits for the client thread to apply a registry change before disconnecting
     * (milliseconds; the system property exists for tests). Later packets may reference the change by raw id, so the
     * client must not decode them first.
     */
    private static final String APPLY_TIMEOUT_PROPERTY = "dynamicdimensions.clientApplyTimeoutMillis";
    private static final long DEFAULT_APPLY_TIMEOUT_MILLIS = 15_000;
    public static final String APPLY_TIMEOUT_MESSAGE = "dynamicdimensions.disconnect.apply_timeout";

    private S2CPacketReceivers() {}

    public static void registerReceivers() {
        S2CPackets.decodeHook = S2CPacketReceivers::applyWhileDecoding;

        // Fabric runs play payload handlers on the client thread, in order with vanilla packets.
        ClientPlayNetworking.registerGlobalReceiver(S2CPackets.CreateDimension.TYPE, (payload, context) -> {
            ClientPacketListener handler = context.client().getConnection();
            if (handler == null) return;
            applyNow(context.client(), payload, handler.registryAccess());
            handler.levels().add(ResourceKey.create(Registries.DIMENSION, payload.id()));
        });
        ClientPlayNetworking.registerGlobalReceiver(S2CPackets.RemoveDimension.TYPE, (payload, context) -> {
            ClientPacketListener handler = context.client().getConnection();
            if (handler == null) return;
            applyNow(context.client(), payload, handler.registryAccess());
            handler.levels().remove(ResourceKey.create(Registries.DIMENSION, payload.id()));
        });
        // The level list is replaced by the login packet that follows, so only the registry needs reconciling (a level
        // that is still pending creation at login is announced again with a create payload when it is added).
        ClientPlayNetworking.registerGlobalReceiver(S2CPackets.SyncDimensions.TYPE, (payload, context) -> {
            ClientPacketListener handler = context.client().getConnection();
            if (handler == null) return;
            applyNow(context.client(), payload, handler.registryAccess());
        });
    }

    /**
     * Network thread, right after the payload was decoded and before the next packet is: apply the registry change on
     * the client thread and wait for it, so packets after this one decode raw ids against the updated registry. If the
     * client thread does not apply it in time, the connection is closed with a message saying so (decoding further
     * packets could misread raw ids).
     */
    private static void applyWhileDecoding(@NotNull S2CPackets.DimensionPayload payload) {
        Minecraft client = Minecraft.getInstance();
        if (client == null || sharesServerRegistries(client)) return;
        RegistryAccess access = payload.decodedWith();
        if (access == null) return;
        Registry<DimensionType> registry = S2CPackets.dimensionTypes(access);
        if (client.isSameThread()) {
            payload.applyOnce(registry);
            return;
        }
        CompletableFuture<Void> applied = client.submit(() -> {
            payload.applyOnce(registry);
        });
        long timeoutMillis = Long.getLong(APPLY_TIMEOUT_PROPERTY, DEFAULT_APPLY_TIMEOUT_MILLIS);
        try {
            applied.get(timeoutMillis, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            applied.cancel(false);
            Constants.LOGGER.error("The client thread did not apply {} within {} ms; disconnecting", payload.type().id(), timeoutMillis);
            ClientPacketListener listener = client.getConnection();
            if (listener != null) {
                listener.getConnection().disconnect(Component.translatable(APPLY_TIMEOUT_MESSAGE, timeoutMillis / 1000.0));
            }
            throw new DecoderException("Dynamic Dimensions: the client did not apply a dimension change within " + timeoutMillis + " ms");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DecoderException("Interrupted while applying " + payload.type().id(), e);
        } catch (ExecutionException e) {
            throw new DecoderException("Failed to apply " + payload.type().id(), e.getCause());
        }
    }

    private static void applyNow(@NotNull Minecraft client, @NotNull S2CPackets.DimensionPayload payload, @NotNull RegistryAccess handlerAccess) {
        if (sharesServerRegistries(client)) return;
        RegistryAccess access = payload.decodedWith() != null ? payload.decodedWith() : handlerAccess;
        payload.applyOnce(S2CPackets.dimensionTypes(access));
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
