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
package dev.galacticraft.dynamicdimensions.impl.accessor;

import org.jetbrains.annotations.ApiStatus;

/**
 * A registry that can answer holder to raw id lookups from an immutable snapshot (see
 * {@code impl.registry.SnapshotHolderIdMap}), so network threads never read the registry's mutable value to id map
 * while the server thread rebinds an entry.
 */
@ApiStatus.Internal
public interface HolderIdSnapshot {
    /** Starts answering holder lookups from a snapshot; it is refreshed whenever an entry is registered. */
    void dynamicdimensions$enableHolderIdSnapshot();

    /** Rebuilds the snapshot after the raw ids changed (no-op if it is not enabled). */
    void dynamicdimensions$refreshHolderIds();
}
