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
import io.netty.buffer.Unpooled;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.dimension.DimensionType;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

/**
 * Server to client dimension sync. Replaces the BadPackets channels used on 1.21.1 with Fabric payloads.
 *
 * <h2>Ordering</h2>
 * Vanilla packets reference dimension types by raw registry id, and the client decodes packets on its network thread,
 * ahead of the client thread that handles them. A payload that changes the dimension type registry therefore has to
 * be applied when it is <em>decoded</em>, before the next packet in the stream is decoded: the client installs a
 * {@link #decodeHook} that applies the change (on the client thread, while the network thread waits) as soon as the
 * payload has been read; a client that cannot apply it in time disconnects rather than decode later packets against
 * a stale registry. The play-phase handler then only updates the level list (and applies the change itself if the
 * hook did not, see {@link DimensionPayload#applyOnce}).
 *
 * <p>The registry only ever grows (or has an entry's value replaced) while players are connected: the dimension type
 * of a removed dimension is retired, not unregistered (see {@code DynamicDimensionRegistryImpl#retireType}), so raw
 * ids that are already in flight, including those in tag update packets, never change meaning.</p>
 */
@ApiStatus.Internal
public final class S2CPackets {
    private S2CPackets() {}

    private static final StreamCodec<RegistryFriendlyByteBuf, DimensionType> TYPE_CODEC = ByteBufCodecs.fromCodecWithRegistries(DimensionType.NETWORK_CODEC);

    /**
     * Called on the network thread right after a payload has been decoded (client only; {@code null} elsewhere).
     */
    public static volatile @Nullable DecodeHook decodeHook;

    @FunctionalInterface
    public interface DecodeHook {
        void onDecoded(@NotNull DimensionPayload payload);
    }

    /**
     * A payload that changes the client's dimension type registry exactly once.
     */
    public abstract static sealed class DimensionPayload implements CustomPacketPayload permits CreateDimension, RemoveDimension, SyncDimensions {
        private final AtomicBoolean applied = new AtomicBoolean();
        private volatile @Nullable RegistryAccess decodedWith;

        /** The registries of the connection that decoded this payload (client side), or {@code null}. */
        public @Nullable RegistryAccess decodedWith() {
            return this.decodedWith;
        }

        /**
         * Applies the registry change unless it was already applied.
         *
         * @return {@code true} if this call applied it
         */
        public boolean applyOnce(@NotNull Registry<DimensionType> registry) {
            if (!this.applied.compareAndSet(false, true)) return false;
            this.applyTo(registry);
            return true;
        }

        protected abstract void applyTo(@NotNull Registry<DimensionType> registry);

        static <P extends DimensionPayload> StreamCodec<RegistryFriendlyByteBuf, P> hooked(StreamCodec<RegistryFriendlyByteBuf, P> codec) {
            return StreamCodec.of(codec::encode, buf -> {
                P payload = codec.decode(buf);
                ((DimensionPayload) payload).decodedWith = buf.registryAccess();
                DecodeHook hook = decodeHook;
                if (hook != null) hook.onDecoded(payload);
                return payload;
            });
        }
    }

    /**
     * Tells the client to register a new dimension type (with the same id as the level), or to rebind a retired one
     * with that id, and to add the level key.
     * The type is encoded with {@link DimensionType#NETWORK_CODEC} and registry-aware ops, exactly as vanilla syncs
     * the dimension type registry during configuration.
     */
    public static final class CreateDimension extends DimensionPayload {
        public static final Type<CreateDimension> TYPE = new Type<>(Constants.CREATE_DIMENSION_PACKET);
        public static final StreamCodec<RegistryFriendlyByteBuf, CreateDimension> CODEC = hooked(StreamCodec.composite(
                Identifier.STREAM_CODEC, CreateDimension::id,
                TYPE_CODEC, CreateDimension::dimensionType,
                CreateDimension::new
        ));
        private final Identifier id;
        private final DimensionType dimensionType;

        public CreateDimension(@NotNull Identifier id, @NotNull DimensionType dimensionType) {
            this.id = id;
            this.dimensionType = dimensionType;
        }

        public @NotNull Identifier id() {
            return this.id;
        }

        public @NotNull DimensionType dimensionType() {
            return this.dimensionType;
        }

        @Override
        protected void applyTo(@NotNull Registry<DimensionType> registry) {
            DimensionTypeMirror.applyCreate(registry, this.id, this.dimensionType);
        }

        @Override
        public @NotNull Type<CreateDimension> type() {
            return TYPE;
        }
    }

    /**
     * Tells the client to forget a dynamic dimension's level key. Its dimension type stays registered (retired) on both
     * sides, so raw ids do not shift.
     */
    public static final class RemoveDimension extends DimensionPayload {
        public static final Type<RemoveDimension> TYPE = new Type<>(Constants.REMOVE_DIMENSION_PACKET);
        public static final StreamCodec<RegistryFriendlyByteBuf, RemoveDimension> CODEC = hooked(StreamCodec.composite(
                Identifier.STREAM_CODEC, RemoveDimension::id,
                RemoveDimension::new
        ));
        private final Identifier id;

        public RemoveDimension(@NotNull Identifier id) {
            this.id = id;
        }

        public @NotNull Identifier id() {
            return this.id;
        }

        @Override
        protected void applyTo(@NotNull Registry<DimensionType> registry) {
            // the dimension type is retired, not removed
        }

        @Override
        public @NotNull Type<RemoveDimension> type() {
            return TYPE;
        }
    }

    /**
     * Sent to a joining player right before the login packet: the server's complete dimension type order plus the
     * definitions of the types this library registered. Reconciles anything created or removed after the
     * configuration-phase registry snapshot was taken.
     */
    public static final class SyncDimensions extends DimensionPayload {
        public static final Type<SyncDimensions> TYPE = new Type<>(Constants.SYNC_DIMENSIONS_PACKET);
        public static final StreamCodec<RegistryFriendlyByteBuf, SyncDimensions> CODEC = hooked(StreamCodec.composite(
                Identifier.STREAM_CODEC.apply(ByteBufCodecs.list()), SyncDimensions::order,
                ByteBufCodecs.map(LinkedHashMap::new, Identifier.STREAM_CODEC, TYPE_CODEC), SyncDimensions::types,
                SyncDimensions::new
        ));
        private final List<Identifier> order;
        private final Map<Identifier, DimensionType> types;

        public SyncDimensions(@NotNull List<Identifier> order, @NotNull Map<Identifier, DimensionType> types) {
            this.order = List.copyOf(order);
            this.types = new LinkedHashMap<>(types);
        }

        public @NotNull List<Identifier> order() {
            return this.order;
        }

        public @NotNull Map<Identifier, DimensionType> types() {
            return this.types;
        }

        @Override
        protected void applyTo(@NotNull Registry<DimensionType> registry) {
            DimensionTypeMirror.applySync(registry, this.order, this.types);
        }

        @Override
        public @NotNull Type<SyncDimensions> type() {
            return TYPE;
        }
    }

    public static void registerChannels() {
        PayloadTypeRegistry.clientboundPlay().register(CreateDimension.TYPE, CreateDimension.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(RemoveDimension.TYPE, RemoveDimension.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(SyncDimensions.TYPE, SyncDimensions.CODEC);
    }

    /**
     * @return whether the payload was sent (the client has the mod)
     */
    public static boolean sendCreateDimension(@NotNull ServerPlayer player, @NotNull Identifier id, @NotNull DimensionType type) {
        if (ServerPlayNetworking.canSend(player, CreateDimension.TYPE)) {
            ServerPlayNetworking.send(player, new CreateDimension(id, type));
            return true;
        }
        return false;
    }

    public static void sendRemoveDimension(@NotNull ServerPlayer player, @NotNull Identifier id) {
        if (ServerPlayNetworking.canSend(player, RemoveDimension.TYPE)) {
            ServerPlayNetworking.send(player, new RemoveDimension(id));
        }
    }

    /**
     * @return whether the payload was sent (the client has the mod)
     */
    public static boolean sendSyncDimensions(@NotNull ServerPlayer player, @NotNull List<Identifier> order, @NotNull Map<Identifier, DimensionType> types) {
        if (ServerPlayNetworking.canSend(player, SyncDimensions.TYPE)) {
            ServerPlayNetworking.send(player, new SyncDimensions(order, types));
            return true;
        }
        return false;
    }

    /**
     * @return the number of bytes {@link SyncDimensions#CODEC} encodes this payload to (the payload body, without
     * the custom payload id and framing)
     */
    public static int encodedSyncSize(@NotNull RegistryAccess access, @NotNull List<Identifier> order, @NotNull Map<Identifier, DimensionType> types) {
        RegistryFriendlyByteBuf buf = new RegistryFriendlyByteBuf(Unpooled.buffer(), access);
        try {
            SyncDimensions.CODEC.encode(buf, new SyncDimensions(order, types));
            return buf.readableBytes();
        } finally {
            buf.release();
        }
    }

    /** Dimension type registry of the given registries. */
    public static @NotNull Registry<DimensionType> dimensionTypes(@NotNull RegistryAccess access) {
        return access.lookupOrThrow(Registries.DIMENSION_TYPE);
    }
}
