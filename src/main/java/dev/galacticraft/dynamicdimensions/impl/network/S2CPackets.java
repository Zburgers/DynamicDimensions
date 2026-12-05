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

package dev.galacticraft.dynamicdimensions.impl.network;

import dev.galacticraft.dynamicdimensions.impl.Constants;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.dimension.DimensionType;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;

/**
 * Server to client dimension sync. Replaces the BadPackets channels used on 1.21.1 with Fabric payloads.
 */
@ApiStatus.Internal
public final class S2CPackets {
    private S2CPackets() {}

    /**
     * Tells the client to register a new dimension type (with the same id as the level) and level key.
     * The type is encoded with {@link DimensionType#NETWORK_CODEC} and registry-aware ops, exactly as vanilla syncs
     * the dimension type registry during configuration.
     */
    public record CreateDimension(@NotNull Identifier id, @NotNull DimensionType dimensionType) implements CustomPacketPayload {
        public static final Type<CreateDimension> TYPE = new Type<>(Constants.CREATE_DIMENSION_PACKET);
        public static final StreamCodec<RegistryFriendlyByteBuf, CreateDimension> CODEC = StreamCodec.composite(
                Identifier.STREAM_CODEC, CreateDimension::id,
                ByteBufCodecs.fromCodecWithRegistries(DimensionType.NETWORK_CODEC), CreateDimension::dimensionType,
                CreateDimension::new
        );

        @Override
        public @NotNull Type<CreateDimension> type() {
            return TYPE;
        }
    }

    /**
     * Tells the client to forget a dynamic dimension (level key and dimension type).
     */
    public record RemoveDimension(@NotNull Identifier id) implements CustomPacketPayload {
        public static final Type<RemoveDimension> TYPE = new Type<>(Constants.REMOVE_DIMENSION_PACKET);
        public static final StreamCodec<RegistryFriendlyByteBuf, RemoveDimension> CODEC = StreamCodec.composite(
                Identifier.STREAM_CODEC, RemoveDimension::id,
                RemoveDimension::new
        );

        @Override
        public @NotNull Type<RemoveDimension> type() {
            return TYPE;
        }
    }

    public static void registerChannels() {
        PayloadTypeRegistry.clientboundPlay().register(CreateDimension.TYPE, CreateDimension.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(RemoveDimension.TYPE, RemoveDimension.CODEC);
    }

    public static void sendCreateDimension(@NotNull ServerPlayer player, @NotNull Identifier id, @NotNull DimensionType type) {
        if (ServerPlayNetworking.canSend(player, CreateDimension.TYPE)) {
            ServerPlayNetworking.send(player, new CreateDimension(id, type));
        }
    }

    public static void sendRemoveDimension(@NotNull ServerPlayer player, @NotNull Identifier id) {
        if (ServerPlayNetworking.canSend(player, RemoveDimension.TYPE)) {
            ServerPlayNetworking.send(player, new RemoveDimension(id));
        }
    }
}
