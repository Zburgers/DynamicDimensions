# DynamicDimensions: port to Minecraft 26.2 (Fabric)

Branch `fabric-26.2`, ported from upstream `minecraft/1.21` (`cb83d22`, version `0.10.0`, Minecraft 1.21.1,
common/fabric/neoforge). The result is **Fabric only**, for Minecraft 26.2.

| | |
|---|---|
| Maven coordinates | `dev.galacticraft:dynamicdimensions-fabric:0.10.0+26.2` (same artifact id as upstream's Fabric artifact) |
| Mod id | `dynamicdimensions` (unchanged) |
| Packages | `dev.galacticraft.dynamicdimensions.api.*` (unchanged) |
| Minecraft | 26.2 |
| Fabric Loader | 0.19.3 |
| Fabric API | 0.156.0+26.2 |
| Loom | `net.fabricmc.fabric-loom` 1.17.20, non-remapping (Mojang names, no mappings layer) |
| Gradle | wrapper 9.5.1 |
| Java | 25 |

## Build layout: single module

Upstream had three Gradle projects (`common`, `fabric`, `neoforge`). NeoForge is out of scope, and with only one
loader left, `common` would just be an extra project that `fabric` re-includes. The port therefore **collapses everything
into a single Loom project**:

- `src/main`: API, server logic, mixins, Fabric entrypoint and config. This is the old `common` + `fabric` main.
- `src/client`: client-only code. These are the payload receivers and the client entrypoint. Loom's
  `splitEnvironmentSourceSets()` enforces that the server never references client classes. The lang file also lives
  here, because only the client renders the actionbar message.
- `src/gametest`: server and client GameTests in a separate test mod (`dynamicdimensions-test`, with its own test-only
  mixin config `dynamicdimensions-test.mixins.json`). It is not part of the published jar.

The `PlatformHelper` service indirection (`impl.platform`) is kept with its single Fabric implementation. This keeps
the code shape close to upstream and makes future merges easier. The Groovy build (`build.gradle`) replaces the Kotlin
DSL multi-project scripts.

## Feature map

| Feature | How it was ported | Tested by |
|---|---|---|
| `DynamicDimensionRegistry.from(server)` | `MinecraftServerMixin` creates the registry in `<init>` and exposes it through `DynamicDimensionProvider` | every test |
| `createDynamicDimension` (deletes old data) | The request is validated first (id, storage directory, type instance; see "Storage safety"). New `LevelStem` + `DimensionType` entries are then registered at runtime (`RegistryUtil.registerUnfreeze`, rewritten for 26.2's `MappedRegistry`). The level is built like vanilla's non-overworld branch of `createLevels`: `DerivedLevelData`, saved tickets re-activated, world border listener, spawn flags. If construction throws, the registrations are rolled back. | `createPopulateAndDeleteDimension`, `recreateDynamicDimension`, `startupLoaderValidatesAndRollsBack`, all client scenarios |
| `loadDynamicDimension` (keeps data) | Same as create, but the level directory is not deleted | `reloadDynamicDimension`, `commandsManageDimensions`, client restart scenario |
| `unloadDynamicDimension` | See "Removal procedure" below | `unloadDynamicDimension`, `reloadDynamicDimension` |
| `deleteDynamicDimension` | Unload, then delete exactly the dimension's own directory (never following symlinks) | `createPopulateAndDeleteDimension`, `removedDimensionsDelete`, `storageConflictsAreRefused`, client scenarios |
| Deferred add/remove while levels tick | Work is queued and applied at the single `tickChildren` HEAD hook, so the level map is never modified during iteration. Operations requested from inside an operation (for example from a `DimensionAddedCallback`) are queued and run afterwards, in FIFO order. | create/delete during GameTests (run inside the level tick), `callbacksMayReenterTheRegistry`, client `nestedCreation` |
| Server-thread only | Every mutating API call and the startup loader throw `IllegalStateException` when called off the server thread | `offThreadCallsAreRejected` |
| `PlayerRemover` / `PlayerRemover.DEFAULT` | `DEFAULT` sends the "Dimension … was removed." actionbar message and uses vanilla respawn resolution (`findRespawnPositionAndUseSpawnBlock(false, …)`). If that resolves into the removed level or the bed/anchor is missing, it uses the world spawn (the overworld if the world spawn is in the removed level), run through vanilla's safe spawn search (`adjustSpawnLocation`). | `playersAreEvacuatedOnDelete`, `evacuationFallsBackForBadRemovers`; client scenarios (real player, singleplayer and dedicated; the screenshots show the message) |
| Registry consistency after removal | Raw ids are re-packed, holders unbound, removed entries stripped from tags, and the removed holder's own tag set cleared | `registryStaysConsistentAfterMiddleRemoval` (binds a tag to the middle entry and checks it is gone); every client step compares the client and server `DIMENSION_TYPE` registries id-for-id |
| Client sync: dimension created while connected | Fabric play payload `dynamicdimensions:create_dimension`, with the type encoded using vanilla `DimensionType.NETWORK_CODEC` and registry ops. Applied when the payload is **decoded** (see "Network ordering"). | client singleplayer and dedicated scenarios |
| Client sync: dimension removed while connected | Payload `dynamicdimensions:remove_dimension`, applied at decode time, sent only after older packets were encoded | client `middleRemovalThenTeleport` (removes a middle entry and teleports into a later one in the same server task) |
| Client sync: joining after a dimension exists | Vanilla configuration-phase registry sync (the dimension type is in the server's synced registry) | dedicated scenario, `client_ds_early` (created before `connect()`) |
| Client sync: changes during configuration/login | `PlayerListMixin` sends `dynamicdimensions:sync_dimensions` (the full ordered type registry plus the definitions of library-owned types) right before the login packet; the client reconciles its registry (`DimensionTypeMirror`). Levels added after the login packet was built are re-announced with a create payload. | client `changesDuringConfiguration`, `dimensionTypeMirrorReconciles` |
| Spawn level removed during configuration | `PrepareSpawnTaskMixin` notices that the chosen spawn level is no longer loaded and restarts the spawn search at the world spawn (vanilla's fallback for a missing dimension). `PlayerListMixin` relocates at `placeNewPlayer` HEAD as a backstop. | client `spawnLevelRemovedDuringConfiguration` (mutation-checked: with the mixin disabled the client test fails with "Timeout loading world") |
| `DynamicDimensionLoadCallback` (consumers re-create dimensions on start) | Invoked at `MinecraftServer.prepareLevels` RETURN. The startup loader validates before doing any work and throws on rejection (its contract returns a non-null level); a construction failure is rolled back and rethrown. | `startupLoaderValidatesAndRollsBack`; client restart scenario: log out inside the dimension, reopen the world, and the player is back inside with the blocks intact |
| Not persisting the dimension list (upstream contract; see README) | 26.2 writes world-gen settings from the snapshot loaded at startup, so runtime stems never reach `level.dat`. Upstream's `PrimaryLevelDataMixin` is no longer needed. | client restart scenario, third start without the callback: the dimension is gone and the player is placed in the overworld |
| `DimensionAddedCallback` / `DimensionRemovedCallback` | Same events, also bridged to Fabric `ServerLevelEvents.LOAD/UNLOAD`. A throwing listener does not corrupt the registry state. | invoked on every create/remove; `callbacksMayReenterTheRegistry` |
| `DynamicDimensionProperties` | Stored, retrieved and cleared per level. A rejected or failed request never overwrites or clears the properties of the dimension that already owns the id. | `propertiesSurviveRejectedRequests` |
| `/dynamicdimension` and `/dyndim` (`create`, `load`, `unload`, `delete`; optional generator and type NBT) | Brigadier with the 26.2 permission API. **Both roots carry the permission requirement** (a Brigadier redirect does not check its target's requirement). Off by default, as upstream (`config/dynamic_dimensions.json`). | `commandsManageDimensions`, `lowPermissionSourceIsDenied` |
| Invalid requests refused | Overworld/vanilla ids, ids that are already registered or pending, quarantined ids, overlapping storage directories and reused `DimensionType` instances all return `null`/`false` (commands report the reason) | `invalidRequestsAreRefused`, `storageConflictsAreRefused` |

### Storage safety

In 26.2 every level stores its data in `<world>/dimensions/<namespace>/<path>`, and identifier paths may contain `/`.
Ids can therefore nest (`ns:a` and `ns:a/b`), and `ns:a/region` would point into `ns:a`'s region files. Vanilla only
stops paths from escaping `dimensions/`. `impl.storage.DimensionStorage` refuses a create, load or delete when:

- a path segment is empty, `.`, `..`, or one of vanilla's data folder names (`region`, `entities`, `poi`, `data`);
- the directory equals, contains, or is inside the directory of any other dimension the server knows (loaded,
  pending, or a registered stem);
- a path component is a symbolic link or not a directory;
- a parent directory, or anything below the directory (scanned up to 32 levels), already holds another dimension's data.

Deletion removes exactly the validated directory with a file walker that never follows symbolic links (a link is
removed, not its target) and checks every path stays inside the directory.

### Removal procedure

Removal mirrors the per-level part of vanilla `stopServer`. Every step that can fail aborts while the level is intact:

1. **Evacuate.** Run the requested `PlayerRemover`; a throwing remover is logged. Anyone still left is moved with
   `PlayerRemover.DEFAULT`, then by force to the world spawn. If a player still cannot be moved out, the dimension stays
   loaded.
2. **Flush.** Deactivate tickets and flush the chunk system (tick, drain the chunk-source mailbox, run main-thread
   tasks through `managedBlock`), bounded to 10 s. On timeout the tickets are reactivated and the dimension stays loaded.
3. **Save.** On failure the dimension stays loaded and nothing is unregistered or deleted.
4. **Close.** `DimensionRemovedCallback` fires, the level is dropped and closed. If closing fails, the dimension is
   **quarantined**: its registry entries and files are kept, and the id cannot be reused until the server restarts.
5. **Unregister.** The level stem and dimension type are unregistered, clients are told, and the files are deleted if
   requested.

### Network ordering

Vanilla packets reference dimension types by raw registry id. The client decodes packets on the network thread, ahead
of the client thread that handles them, and removing a middle entry shifts the raw ids of every later entry.

- **Server.** Before a dimension type is unregistered, the server waits (at most 2 s) until every connection's event
  loop has encoded the packets queued so far. Then it removes the entry and sends the removal payload. Every packet
  before the payload uses the old ids and every packet after it the new ones.
- **Server.** The create payload is sent before any callback can register something else, so clients see
  registrations in server order.
- **Client.** A decode hook applies the registry change on the client thread while the network thread waits, before the
  next packet is decoded. The play-phase handler then only updates the level list (and applies the change itself if
  the hook could not, after a 5 s timeout). Each payload is applied exactly once.

### Mixins (re-derived from the 26.2 sources)

`dynamicdimensions.mixins.json` (`required: true`, `defaultRequire: 1`):

- `MinecraftServerMixin`: `<init>` RETURN, `prepareLevels` RETURN, `tickChildren` HEAD / RETURN, `stopServer` HEAD.
- `MinecraftServerAccessor`: `storageSource`, `executor`, `levels`.
- `MappedRegistryAccessor`: `frozenTags`, `unregisteredIntrusiveHolders`, `byId`, `toId`, `byLocation`, `byKey`,
  `byValue`, `registrationInfos`, `frozen`, `registryLifecycle`, `componentLookup`.
- `PlayerListMixin`: `placeNewPlayer` HEAD (backstop relocation) and before `suspendFlushing` (join-time type sync).
- `PrepareSpawnTaskMixin`: `tick`, `keepAlive` and `spawnPlayer` HEAD (restart the spawn search if the chosen level
  was removed).

The access widener opens `Holder.Reference#bindValue/bindTags`, `HolderSet.Named#bind`, `Connection#channel` (the
network barrier), and the `PrepareSpawnTask` state classes, their constructor and `spawnLevel` fields.

All runs (GameTest, client GameTest, server) use `-Dmixin.debug.verify=true -Dmixin.debug.countInjections=true`.
No injection fails or applies zero times. The logs contain no `InjectionError` or count mismatch.

Removed because their targets are gone or no longer needed in 26.2:

- `PrimaryLevelDataMixin`, `PrimaryLevelDataAccessor`
- `ChunkMapAccessor`, `DistanceManagerAccessor`, `ServerChunkCacheAccessor` (the view distance now comes from the
  `PlayerList` in the `ServerChunkCache` constructor)
- `HolderSetNamedAccessor` (replaced by the access widener)
- `ReloadableServerResourcesAccessor`
- the Sable compat mixins

## API changes for consumers

1. **`ResourceLocation` → `Identifier`** in every API signature. Vanilla renamed the class; there is no other
   signature change.
   - Affected: `DynamicDimensionRegistry` (all `id` parameters) and `DynamicDimensionLoadCallback.DynamicDimensionLoader`.
   - Package names, class names, method names, parameter order and return types are unchanged.
2. **`PlayerRemover.DEFAULT` behaviour.** It still sends the "removed" actionbar message and teleports the player out.
   The destination is resolved through vanilla `findRespawnPositionAndUseSpawnBlock(false, …)`, so a bed or anchor
   respawn point works like vanilla and anchor charge is not consumed. If that point is inside the removed dimension
   or missing, the player goes to the world spawn (the overworld if the world spawn is inside the removed dimension),
   placed by vanilla's safe spawn search. Upstream used `getRespawnPosition` with no bed or anchor validation.
3. **Custom `PlayerRemover`s are checked.** A remover that throws or leaves a player behind no longer leaves the player
   in a closed level: `DEFAULT` and then a forced move to the world spawn follow, and the removal is aborted if anyone
   is still inside.
4. **Threading.** Mutating API calls must be made on the server thread; other threads get an `IllegalStateException`.
   Use `server.execute(...)`. (1.21.1 did not check, and an off-thread call corrupted the level map.)
5. **Startup loader.** The loader passed to `DynamicDimensionLoadCallback` throws `IllegalStateException` for an id it
   rejects (vanilla id, duplicate, storage conflict, reused type) before registering anything. It also rethrows a
   construction failure after rolling back. The loader contract returns a non-null level, so it cannot return `null`.
6. **Networking uses Fabric payloads instead of BadPackets.**
   - The payloads are `dynamicdimensions:create_dimension`, `dynamicdimensions:remove_dimension` and
     `dynamicdimensions:sync_dimensions`.
   - The `S2CPackets.CreateDimension` record component was renamed to `dimensionType`.
   - The type is encoded with `DimensionType.NETWORK_CODEC`.
   - This is internal (`impl`) and only matters to mods that send these packets themselves.
   - BadPackets is no longer a dependency.
7. **The Sable physics compat is removed.** There is no 26.2 Sable. `DynamicDimensionProperties` are still stored and
   returned by `get/set/clearDimensionProperties`, but this library does not act on them.
8. **On a singleplayer or LAN host, the client receiver no longer registers or unregisters the dimension type.**
   - The integrated-server client shares the server's registry instances (`handleConfigurationFinished`), so the server
     has already done it.
   - Remote clients and LAN guests still mirror the change.
   - This is visible only if you inspect the client registry from a payload handler.
9. **Commands and config.**
   - `config/dynamic_dimensions.json` is read **once**, at mod initialisation. Editing the file needs a restart.
   - `enable_commands` and `command_permission_level` are read when the command dispatcher is built (server start and
     `/reload`). A value changed through the config API therefore takes effect at the next start or `/reload`.
   - `command_permission_level` must be 0..4. An out-of-range value in the file is replaced by 4 (owners only) with a
     warning, instead of being clamped to 0 (everyone) by `PermissionLevel.byId`. The config setter throws
     `IllegalArgumentException` for an out-of-range value.
   - Both `/dynamicdimension` and `/dyndim` require the permission.
   - The default is unchanged: commands off.
10. **Unload and delete can now fail and keep the dimension.** A flush that takes longer than 10 s, a save failure or a
    player that cannot be moved out aborts the removal (`false`, the dimension stays loaded, nothing is deleted). A
    close failure quarantines the id until restart.
11. **`DimensionRemovedCallback` timing.** It fires after the level has been saved, right before it is closed (1.21.1:
    before saving). The level is still fully usable inside the callback.
12. **The lang file moved to client resources** (`assets/dynamicdimensions/lang/en_us.json`). The existing keys are unchanged;
    success messages and `command.dynamicdimensions.delete.failed` were added (with English fallbacks on the server).
13. **Added internal helpers**, not API: `DynamicDimensionRegistryImpl#dynamicDimensions()`, `#startupLoader()`,
    `#isQuarantined()`, `#findCreateProblem()`, `DynamicDimensionsCommands.copyOverworldType(RegistryAccess)` and
    `RegistryUtil.registerUnfreezeExact`. The `RegistryUtil.registerUnfreeze` and `unregister` signatures are unchanged.
14. **Artifact and POM.**
    - One artifact, `dynamicdimensions-fabric`. There are no longer `-common` or `-neoforge` artifacts.
    - Loom is non-remapping, so consumers use `implementation`, not `modImplementation`.
    - The POM declares `fabric-loader` and full `fabric-api` 0.156.0+26.2 with **runtime** scope. The four Fabric API
      modules the library compiles against (`fabric-api-base`, `fabric-command-api-v2`, `fabric-lifecycle-events-v1`,
      `fabric-networking-api-v1`) are `compileOnly`, because they are part of `fabric-api` and nothing Fabric-specific
      appears in the public API. A consumer that compiles against Fabric API declares it itself.

The `DimensionType` reuse rule is not new: a type *instance* that is already registered under another id is rejected
with an ERROR log and `null`. Pass a fresh instance.

## Deviations from upstream

- Fabric only; NeoForge has been removed. The project is a single module (see above).
- Sable compat has been dropped (point 7 above).
- `PrimaryLevelDataMixin` was removed. Its job, keeping dynamic stems out of `level.dat`, is already done by vanilla in
  26.2. The restart test shows that stems do not come back without the callback.
- The unload procedure was rewritten to follow 26.2's `stopServer` (see "Removal procedure"). The old accessor-based
  distance-manager purge has no equivalent in 26.2.
- Storage validation, the network barrier, the join-time sync and the configuration-phase spawn fix are new; 1.21.1
  had none of them.
- Upstream's GameTests (`Assertions`, NeoForge structure files) were replaced. There is a new server suite (18 tests)
  and a new client GameTest suite that uses Fabric's GameTest APIs.
- The CI workflows were updated for a single module and Java 25. The `spotlessCheck` step was dropped because the
  single-module build has no Spotless. License headers were kept by hand.

## Review fix pass

An independent review blocked the first version of this port. Every finding was checked against the code and the 26.2
sources. All were confirmed and fixed or mitigated; none was rejected.

| # | Finding | Status | What changed | Covered by |
|---|---|---|---|---|
| 1 | Storage directories can overlap; delete is a recursive delete of whatever the path points at | Fixed | `DimensionStorage` validation on create/load/delete; symlink-safe, bounded delete of exactly the owned directory | `storageConflictsAreRefused` (nested ids, reserved segments, `..`, a symlink, data above and below) |
| 2 | `/dyndim` redirect bypasses the permission requirement | Fixed | Both roots carry `permission()` | `lowPermissionSourceIsDenied` (a source one level below the configured level is denied on both roots and all four subcommands; an owner is allowed) |
| 3a | Netty decodes raw ids before the client applies the change | Fixed | Decode-time apply hook on the client | client `middleRemovalThenTeleport` |
| 3b | A middle removal shifts raw ids of in-flight packets | Fixed | Network barrier before unregistering; removal payload sent after it | client `middleRemovalThenTeleport` (asserts the later entry's raw id shifted by −1 and the client renders the right level) |
| 3c | A callback registering another dimension reverses the payload order | Fixed | Create payload sent before callbacks; nested operations queued FIFO | `callbacksMayReenterTheRegistry`, client `nestedCreation` |
| 4 | Create/remove during configuration/login is missed | Fixed | Join-time `sync_dimensions` payload, re-sent create payload, `PrepareSpawnTaskMixin` spawn restart, `PlayerListMixin` backstop | client `changesDuringConfiguration`, `spawnLevelRemovedDuringConfiguration` (mutation-checked), `dimensionTypeMirrorReconciles` |
| 5 | Unload drain unbounded; save/close failure still unregisters and deletes | Fixed (flush bounded); mitigated (vanilla IO waits) | Flush bounded to 10 s with abort; save failure aborts; close failure quarantines | `unloadDynamicDimension`, `reloadDynamicDimension`; the failure branches are not forced by a test (see gaps) |
| 6 | Startup loader does not validate; a failure leaves registrations behind | Fixed | Validate first, throw on rejection, roll back on construction failure | `startupLoaderValidatesAndRollsBack` |
| 7 | No thread checks; two `tickChildren` HEAD injections; reentrancy | Fixed | `requireServerThread` on every mutating call; one HEAD hook; `opDepth` queue | `offThreadCallsAreRejected` (7 calls), `callbacksMayReenterTheRegistry` |
| 8a | A custom `PlayerRemover` can leave players behind | Fixed | Fallback chain, abort if anyone remains | `evacuationFallsBackForBadRemovers` (a throwing and a do-nothing remover) |
| 8b | The `DEFAULT` fallback can place players unsafely | Fixed | World spawn through `adjustSpawnLocation` | `evacuationFallsBackForBadRemovers` (`noCollision`, above `minY`), client rejoin scenario |
| 9a | Properties are erased when a request is rejected | Fixed | Validate before touching properties; restore on failure (also in the API's default loader method) | `propertiesSurviveRejectedRequests` |
| 9b | Removed holders keep their tags | Fixed | `unregister` clears the holder's tag set | `registryStaysConsistentAfterMiddleRemoval` |
| 10 | Config never re-read (docs claimed otherwise); a negative level clamps to 0; no range check | Fixed | Docs corrected (read once); invalid level becomes 4; setter validates | `configRejectsInvalidPermissionLevels` |
| 11a | Docs claim POM compile scope; POM has four redundant Fabric API modules | Fixed | Modules are `compileOnly`; docs describe the actual POM | jar/POM audit below |
| 11b | Docs say 10 GameTests but there are 9 | Fixed | The runner's count includes vanilla's built-in `minecraft:always_pass`; docs now give both numbers | `runGameTest` log |
| 11c | Middle-removal test does not check tags | Fixed | The test binds a tag to the middle holder | `registryStaysConsistentAfterMiddleRemoval` |
| 11d | Client test lacks a middle removal over the network | Fixed | New dedicated-server scenario | client `middleRemovalThenTeleport` |

## Tests

### Server GameTests (`src/gametest/.../DynamicDimensionsGametest.java`): 18/18 pass

The runner reports "All 19 required tests passed": the 19th is vanilla's built-in `minecraft:always_pass` instance.

| Test | Proves |
|---|---|
| `createPopulateAndDeleteDimension` | Runtime creation; the flat generator output is correct; blocks are placed; a pig is teleported in and lives in the new level; delete removes the level, its registry entries and its files, and leaves the registries consistent |
| `playersAreEvacuatedOnDelete` | A player (FakePlayer) inside a deleted dimension is moved alive to the overworld and is tracked there |
| `unloadDynamicDimension` | Unload drops the level and its registry entries but keeps the files |
| `reloadDynamicDimension` | Unload then load restores the placed blocks from disk |
| `recreateDynamicDimension` | Create on an existing id wipes the old data |
| `removedDimensionsDelete` | Delete removes the directory |
| `registryStaysConsistentAfterMiddleRemoval` | Removing a middle entry re-packs raw ids; ids, keys, holders and tags stay consistent; the removed holder is no longer in its tag and has no tags |
| `invalidRequestsAreRefused` | Vanilla ids cannot be created, deleted or unloaded; a duplicate id or a reused type instance is refused |
| `commandsManageDimensions` | `/dynamicdimension` and `/dyndim`: create (plain and with NBT; the generator and type are decoded correctly), the duplicate and overworld failures, unload keeps files, delete removes files, load restores blocks |
| `storageConflictsAreRefused` | Ids above or below a live dimension's folder, reserved/empty/`.`/`..` segments, a symlinked folder (the file behind it survives), level data in a parent folder and level data nested below the folder are all refused, and nothing is registered for them; the nested data survives the refused create and load |
| `lowPermissionSourceIsDenied` | Both command roots and all four subcommands deny a source below the configured level and allow an owner |
| `configRejectsInvalidPermissionLevels` | −1 and 5 are sanitised to 4; the setter throws; 0..4 are accepted |
| `startupLoaderValidatesAndRollsBack` | The startup loader throws for rejected ids before registering anything; a deliberate construction failure is rethrown and rolled back (also through the runtime API, which returns `null`) |
| `propertiesSurviveRejectedRequests` | Properties of a live dimension survive a rejected create/load carrying other properties; a failed request does not leave properties behind; delete clears them |
| `offThreadCallsAreRejected` | Seven API calls made from another thread throw and change nothing |
| `callbacksMayReenterTheRegistry` | A `DimensionAddedCallback` that throws, plus one that deletes the new dimension and creates another, leaves a consistent state |
| `evacuationFallsBackForBadRemovers` | Players left behind by a throwing or a do-nothing remover end up in the overworld at a safe spot |
| `dimensionTypeMirrorReconciles` | The client-side reconciliation of a scratch registry against a server order (removals in the middle, additions, unknown entries) |

### Client GameTests (`src/gametest/.../client/DynamicDimensionsClientGametest.java`): pass, headless (`xvfb-run`)

1. **Singleplayer.**
   - Joins a new world.
   - Creates `client_sp` while connected; the client learns it through the create payload.
   - Builds a wall and teleports the player in. The client is in the dimension, uses the synced type, and renders it
     (screenshot).
   - Deletes the dimension with the player inside. The player is back in the overworld, still connected, and both
     sides have forgotten the type and level (screenshot).
   - The client and server registries match id-for-id after each step.
2. **Singleplayer restart (consumer flow).**
   - A `DynamicDimensionLoadCallback` creates `client_restart` at startup. The client knows it at join.
   - Blocks are built, the player enters, and the world is closed.
   - Reopening the world puts the player back inside the dimension, with the blocks intact and rendered (screenshot).
   - Reopening again without the callback puts the player in the overworld, and the dimension is unknown (screenshot).
3. **Dedicated server (a real network connection, so the payload codecs and the decode order are exercised).**
   - `client_ds_early` is created before `connect()` and arrives through configuration-phase registry sync.
   - `client_ds` is created while connected; the player enters (screenshot), it is deleted, and the player lands in
     the overworld (screenshot).
   - The player then enters and deletes `client_ds_early`, a dimension whose raw id sits after a removed entry.
   - `middleRemovalThenTeleport`: creates `a`, `b`, `c`; one server task deletes `b` and teleports the player into
     `c`. The client lands in `c` with `c`'s type and sees the marker block (screenshot).
   - `nestedCreation`: an added-callback creates a child dimension; the client learns both in order.
4. **Dedicated server, configuration phase.**
   - `changesDuringConfiguration`: while the joining player is in configuration, a hook creates `late` and deletes
     `mid`. After the join the client knows `late`, has forgotten `mid`, and the registries match; the player enters
     `late` (screenshot).
   - `spawnLevelRemovedDuringConfiguration`: the player logs out inside `rejoin`; on reconnect the hook deletes it
     after the spawn level was chosen. The player is spawned in the overworld at a safe spot and stays connected
     (screenshot).

Screenshots (kept in `docs/screenshots/`, all inspected):

| File | Shows |
|---|---|
| `dynamicdimensions-singleplayer-inside-dimension.png` | The coloured block wall and glowstone on the flat dynamic dimension |
| `dynamicdimensions-singleplayer-back-in-overworld.png` | Overworld, with actionbar "Dimension dynamicdimensions:client_sp was removed." |
| `dynamicdimensions-restart-rejoined-inside-dimension.png` | After reopening the world: the player is back inside `client_restart`, with the wall and glowstone intact |
| `dynamicdimensions-restart-without-callback-overworld.png` | Reopened without the callback: the player is in the overworld, with no crash and no disconnect |
| `dynamicdimensions-dedicated-inside-dimension.png` | The same wall rendered over a real dedicated-server connection (vanilla offline-mode toasts are visible) |
| `dynamicdimensions-dedicated-back-in-overworld.png` | Overworld, with actionbar "Dimension dynamicdimensions:client_ds was removed." |
| `dynamicdimensions-dedicated-after-middle-removal.png` | Inside `client_ds_c` right after `client_ds_b` was removed: the glowstone marker placed in `c` is rendered (the client resolved `c` after the raw-id shift) |
| `dynamicdimensions-dedicated-created-during-configuration.png` | Inside `client_ds_late`, a dimension created while the player was in the configuration phase |
| `dynamicdimensions-dedicated-rejoined-after-spawn-level-removed.png` | Overworld after reconnecting into a dimension that was removed during configuration |

## Commands used

```sh
export JAVA_HOME=/home/naki/.local/opt/android-studio/jbr
flock /tmp/mcmods-game.lock ./gradlew clean build --offline --console plain        # compiles, jars, runs server GameTests
flock /tmp/mcmods-game.lock ./gradlew runGameTest --offline --console plain        # server GameTests only
ALSOFT_DRIVERS=null flock /tmp/mcmods-game.lock xvfb-run -a ./gradlew runClientGameTest --offline --console plain
echo eula=true > run/eula.txt
(sleep 150; echo stop) | timeout 300 flock /tmp/mcmods-game.lock ./gradlew runServer --offline --console plain
./gradlew publishToMavenLocal --offline
```

## Known gaps

- `DynamicDimensionProperties` are stored but not applied, because the only consumer was the Sable compat.
- The dimension list is not persisted. This is upstream's documented contract: consumers re-create dimensions through
  `DynamicDimensionLoadCallback`.
- Not tested in a real launcher instance (Prism) or with other mods installed. All in-game testing is in the Loom
  dev runtime with full Fabric API.
- CI client GameTests are not wired up; the workflows run the server GameTests only.
- **Vanilla IO waits.** The chunk flush is bounded, but `ServerLevel#save` and `#close` wait on vanilla's IO workers
  without a timeout, as vanilla's own shutdown does. A hung disk can still stall the server thread.
- **Failure branches of removal** (flush timeout, save failure, close failure → quarantine) are implemented but not
  forced by a test; doing so would need fault injection into vanilla storage.
- **Construction failure leak.** If level construction throws, the registry entries are rolled back, but a partly
  built `ServerChunkCache` (and its IO worker threads) is not closed, because vanilla offers no safe way to close a
  half-constructed level.
- **Client 5 s fallback.** If the client thread does not apply a decoded change within 5 s (for example a stalled
  client), the play-phase handler applies it later, and packets decoded in between may use stale raw ids. This path
  is logged but not tested.
- **Network barrier timeout.** The server waits at most 2 s for connections to encode queued packets before a removal;
  a connection that is that far behind may decode a later packet against a shifted id.
- **Play-phase `/reload`.** Tag updates sent by `/reload` are vanilla packets; they are not reordered against the
  library's payloads. No issue was observed, but it is not covered by a test.
- **Extra create payload.** Every player receives the create payload twice for a new dimension (once at registration,
  once when the level is added). The client ignores the duplicate.
- **Spawn restart timing.** The `PrepareSpawnTask` restart is tested from the `Preparing` state. The `Ready` → `spawnPlayer`
  restart path has the same code but is not forced by a test.
- **Saved coordinates at startup.** If a player's saved dimension is missing at startup (not removed while connecting),
  vanilla keeps their saved coordinates in the fallback level. That is vanilla behaviour, unchanged here.
- **Quarantine.** A quarantined id keeps its registry entries and files until restart, and cannot be created, loaded or
  deleted in the meantime.
- **Galacticraft.** Galacticraft-Fabric (not modified here) wraps every startup load in "Failed to read satellite data!".
  With the stricter startup loader, a saved satellite whose id is now rejected (for example a storage conflict) stops
  the server instead of being skipped. Fixing that belongs in Galacticraft (skip and log a rejected satellite).
- **Test-only chat toast.** The client screenshots from the dedicated server show vanilla's "Chat messages can't be
  verified" toast, caused by offline auth in the test runtime.
