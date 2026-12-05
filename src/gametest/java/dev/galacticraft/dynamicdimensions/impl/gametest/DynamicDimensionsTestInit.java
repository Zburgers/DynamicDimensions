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
package dev.galacticraft.dynamicdimensions.impl.gametest;

import dev.galacticraft.dynamicdimensions.api.event.DimensionAddedCallback;
import dev.galacticraft.dynamicdimensions.api.event.DimensionRemovedCallback;
import dev.galacticraft.dynamicdimensions.impl.Constants;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import org.jetbrains.annotations.ApiStatus;

/**
 * The debug commands are off by default ({@code enable_commands: false} in {@code config/dynamic_dimensions.json}).
 * Turn them on for the test runtime only; commands are registered later, when the server is constructed.
 * Also registers the dimension callbacks used by the tests (see {@link TestHooks}).
 */
@ApiStatus.Internal
public final class DynamicDimensionsTestInit implements ModInitializer {
    @Override
    public void onInitialize() {
        Constants.CONFIG.enableCommands(true);
        // A failing listener must not stop the listeners after it or the library's bookkeeping.
        DimensionAddedCallback.register((key, level) -> {
            if (key.identifier().equals(TestHooks.REENTER_A)) throw new IllegalStateException("deliberate test listener failure");
        });
        // Listeners may create and delete dimensions (re-entrant use of the registry).
        DimensionAddedCallback.register(TestHooks::onDimensionAdded);
        DimensionRemovedCallback.register(TestHooks::onDimensionRemoved);
        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> TestHooks.onJoin(server));
    }
}
