package com.github.unstoppalezzz.reden.mixinhelper

import com.github.unstoppalezzz.reden.Reden
import com.github.unstoppalezzz.reden.access.BlockEntityInterface
import com.github.unstoppalezzz.reden.access.ChunkSectionInterface
import com.github.unstoppalezzz.reden.access.PlayerData
import com.github.unstoppalezzz.reden.access.PlayerData.Companion.data
import com.github.unstoppalezzz.reden.access.UndoableAccess
import com.github.unstoppalezzz.reden.mixinhelper.UndoMixinHelper.monitorSetBlock
import com.github.unstoppalezzz.reden.mixinhelper.UndoMixinHelper.playerStartRecording
import com.github.unstoppalezzz.reden.mixinhelper.UndoMixinHelper.playerStopRecording
import com.github.unstoppalezzz.reden.mixinhelper.UndoMixinHelper.popRecord
import com.github.unstoppalezzz.reden.mixinhelper.UndoMixinHelper.pushRecord
import com.github.unstoppalezzz.reden.mixinhelper.UndoMixinHelper.recordId
import com.github.unstoppalezzz.reden.mixinhelper.UndoMixinHelper.recording
import com.github.unstoppalezzz.reden.mixinhelper.UndoMixinHelper.undoRecords
import com.github.unstoppalezzz.reden.mixinhelper.UndoMixinHelper.undoRecordsMap
import com.github.unstoppalezzz.reden.undo.CapturePlayback
import com.github.unstoppalezzz.reden.undo.SurvivalUndo
import com.github.unstoppalezzz.reden.utils.multiver.*
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents
import net.minecraft.core.BlockPos
import net.minecraft.nbt.CompoundTag
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.item.ItemEntity
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.entity.BlockEntity
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.block.state.properties.BlockStateProperties
import net.minecraft.core.Direction
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.PressurePlateBlock
import net.minecraft.world.level.block.TripWireBlock
import net.minecraft.world.level.block.DetectorRailBlock
import com.github.unstoppalezzz.reden.utils.debugLogger
import com.github.unstoppalezzz.reden.utils.isDebug


object UndoMixinHelper {
    private const val SECONDARY_CAPTURE_RADIUS = 2
    private const val COMPARATOR_HOPPER_CAPTURE_RADIUS = 2

    private const val ENTITY_TRIGGER_LINGER_TICKS = 3
    private var pendingLingerRecordId: Long? = null
    private var pendingLingerExpireTick: Int = Int.MIN_VALUE

    private fun withLingeringRecord(world: ServerLevel, block: () -> Unit): Boolean {
        if (com.github.unstoppalezzz.reden.utils.gameFrozen) return false
        val id = pendingLingerRecordId ?: return false
        if (com.github.unstoppalezzz.reden.utils.server.tickCount > pendingLingerExpireTick) return false
        val rec = undoRecordsMap[id] ?: return false
        undoRecords.add(UndoRecordEntry(id, rec, "entity_trigger_linger"))
        try {
            block()
        } finally {
            undoRecords.removeLast()
        }
      
        pendingLingerExpireTick = com.github.unstoppalezzz.reden.utils.server.tickCount + ENTITY_TRIGGER_LINGER_TICKS
        return true
    }

    @JvmStatic
    fun inheritedRecordId(): Long {
        if (!com.github.unstoppalezzz.reden.utils.isOnServerThread) return 0L
        recording?.let { return it.id }
        if (com.github.unstoppalezzz.reden.utils.gameFrozen) return 0L
        val id = pendingLingerRecordId ?: return 0L
        if (com.github.unstoppalezzz.reden.utils.server.tickCount > pendingLingerExpireTick) return 0L
        if (undoRecordsMap[id] == null) return 0L
        return id
    }

    private var throttleTick = Int.MIN_VALUE
    private val genericOriginsExpandedThisTick = mutableSetOf<Long>()

    private fun resetPerTickThrottlesIfNeeded(tick: Int) {
        if (tick != throttleTick) {
            throttleTick = tick
            genericOriginsExpandedThisTick.clear()
        }
    }

    private fun shouldSkipGenericSnapshotOrigin(world: ServerLevel, origin: BlockPos, isDirectTrigger: Boolean): Boolean {
        if (isDirectTrigger) return false
        resetPerTickThrottlesIfNeeded(com.github.unstoppalezzz.reden.utils.server.tickCount)
        return !genericOriginsExpandedThisTick.add(origin.asLong())
    }

    private fun isRelevantRedstoneComponent(state: BlockState): Boolean {
        val block = state.block
        return state.hasAnalogOutputSignal() ||
            block is net.minecraft.world.level.block.DiodeBlock ||
            block is net.minecraft.world.level.block.ObserverBlock ||
            block is net.minecraft.world.level.block.DispenserBlock ||
            block is net.minecraft.world.level.block.LeverBlock ||
            block is net.minecraft.world.level.block.ButtonBlock ||
            block is net.minecraft.world.level.block.PressurePlateBlock ||
            block is net.minecraft.world.level.block.RedstoneTorchBlock ||
            //? if >= 26.3 {
            block is net.minecraft.world.level.block.RedstoneWireBlock ||
            //?} else {
            /*block is net.minecraft.world.level.block.RedStoneWireBlock ||
            *///?}
            block is net.minecraft.world.level.block.TargetBlock ||
            block is net.minecraft.world.level.block.NoteBlock ||
            block is net.minecraft.world.level.block.TripWireBlock ||
            block is net.minecraft.world.level.block.TripWireHookBlock ||
            block is net.minecraft.world.level.block.DaylightDetectorBlock ||
            block is net.minecraft.world.level.block.RedstoneLampBlock ||
            block is net.minecraft.world.level.block.BaseRailBlock ||
            block is net.minecraft.world.level.block.piston.PistonBaseBlock ||
            block is net.minecraft.world.level.block.piston.PistonHeadBlock ||
            block is net.minecraft.world.level.block.piston.MovingPistonBlock
    }

    private fun shouldRunRedstoneNeighborhoodScan(state: BlockState): Boolean {
        val block = state.block
        return block is net.minecraft.world.level.block.DiodeBlock ||
            block is net.minecraft.world.level.block.ObserverBlock ||
            block is net.minecraft.world.level.block.DispenserBlock ||
            block is net.minecraft.world.level.block.LeverBlock ||
            block is net.minecraft.world.level.block.ButtonBlock ||
            block is net.minecraft.world.level.block.PressurePlateBlock ||
            block is net.minecraft.world.level.block.RedstoneTorchBlock ||
            block is net.minecraft.world.level.block.TargetBlock ||
            block is net.minecraft.world.level.block.NoteBlock ||
            block is net.minecraft.world.level.block.TripWireBlock ||
            block is net.minecraft.world.level.block.TripWireHookBlock ||
            block is net.minecraft.world.level.block.DaylightDetectorBlock ||
            block is net.minecraft.world.level.block.RedstoneLampBlock ||
            block is net.minecraft.world.level.block.BaseRailBlock ||
            block is net.minecraft.world.level.block.piston.PistonBaseBlock ||
            block is net.minecraft.world.level.block.piston.PistonHeadBlock ||
            block is net.minecraft.world.level.block.piston.MovingPistonBlock ||
            block == Blocks.HOPPER
    }

    @JvmField
    var isRestoring = false
    class UndoRecordEntry(val id: Long, val record: PlayerData.UndoRecord?, val reason: String)
    private var recordId = 20060210L
    val undoRecordsMap: java.util.TreeMap<Long, PlayerData.UndoRecord> = java.util.TreeMap()
    internal val undoRecords = mutableListOf<UndoRecordEntry>()


    private val recordTags = HashMap<Long, Long>()

    private val frozenPositions = HashMap<Long, Int>()

    fun freezePositions(positions: Collection<BlockPos>, untilTick: Int, nowTick: Int) {
        if (com.github.unstoppalezzz.reden.utils.gameFrozen) return
        frozenPositions.values.removeIf { it < nowTick }
        positions.forEach { frozenPositions[it.asLong()] = untilTick }
    }

    @JvmStatic
    fun frozenUntil(pos: BlockPos, tick: Int): Int {
        if (com.github.unstoppalezzz.reden.utils.gameFrozen) return -1
        val until = frozenPositions[pos.asLong()] ?: return -1
        return if (tick > until) -1 else until
    }

    @JvmStatic
    fun isFrozen(pos: BlockPos, tick: Int): Boolean = frozenUntil(pos, tick) != -1

    private const val PLATE_HOLD_MAX_TICKS = 10

    private class HeldPlate(val level: ServerLevel, val entities: MutableSet<java.util.UUID>, val expireTick: Int)

    private val suppressedPlates = HashMap<Long, HeldPlate>()

    fun suppressPlatePresses(world: ServerLevel, positions: Collection<BlockPos>) {
        positions.forEach { pos ->
            val state = world.getBlockState(pos)
            if (state.block !is net.minecraft.world.level.block.BasePressurePlateBlock) return@forEach
            val power = net.minecraft.world.level.block.state.properties.BlockStateProperties.POWER
            val powered = net.minecraft.world.level.block.state.properties.BlockStateProperties.POWERED
            val released = when {
                state.hasProperty(power) -> state.getValue(power) == 0
                state.hasProperty(powered) -> !state.getValue(powered)
                else -> false
            }
            if (!released) return@forEach
            val inside = world.getEntities(null as Entity?, net.minecraft.world.phys.AABB(pos))
            if (inside.isEmpty()) return@forEach
            val expire = com.github.unstoppalezzz.reden.utils.server.tickCount + PLATE_HOLD_MAX_TICKS
            suppressedPlates[pos.asLong()] = HeldPlate(world, inside.mapTo(HashSet()) { it.uuid }, expire)
            if (isDebug) debugLogger("[plate] undo released ${pos.toShortString()} under ${inside.map { it.type.descriptionId }}, holding it until they step off (max until tick $expire)")
        }
    }

    @JvmStatic
    fun isPlatePressSuppressed(pos: BlockPos, entity: Entity): Boolean =
        suppressedPlates[pos.asLong()]?.entities?.contains(entity.uuid) == true

    private fun releaseSteppedOffPlates() {
        if (suppressedPlates.isEmpty()) return
        val now = com.github.unstoppalezzz.reden.utils.server.tickCount
        suppressedPlates.entries.removeIf { (posLong, held) ->
            if (now >= held.expireTick) {
                if (isDebug) debugLogger("[plate] hold at ${BlockPos.of(posLong).toShortString()} expired")
                return@removeIf true
            }
            val area = net.minecraft.world.phys.AABB(BlockPos.of(posLong))
            held.entities.removeIf { uuid ->
                val entity = held.level.getEntity(uuid)
                entity == null || !entity.boundingBox.intersects(area)
            }
            held.entities.isEmpty()
        }
    }

    private val heldTntMinecarts = HashSet<java.util.UUID>()

    fun holdRestoredTntMinecart(entity: Entity) {
        //? if >= 1.21.11 {
        if (entity !is net.minecraft.world.entity.vehicle.minecart.MinecartTNT) return
        //?} else {
        /*if (entity !is net.minecraft.world.entity.vehicle.MinecartTNT) return
        *///?}
        heldTntMinecarts += entity.uuid
        if (isDebug) debugLogger("[tnt minecart] holding restored ${entity.uuid}, impact explosions suppressed")
    }

    @JvmStatic
    fun isTntMinecartHeld(entity: Entity): Boolean = entity.uuid in heldTntMinecarts

    @JvmStatic
    fun releaseTntMinecart(entity: Entity) {
        heldTntMinecarts -= entity.uuid
    }

    @JvmField
    var tickClearFilter: java.util.function.Predicate<Any>? = null

    @JvmField
    var blockEventClearFilter: java.util.function.Predicate<net.minecraft.world.level.BlockEventData>? = null

    private const val PENDING_TICK_MARGIN = 16

    fun dropPendingTicks(world: ServerLevel, positions: Collection<BlockPos>, minUndoId: Long) {
        if (positions.isEmpty() || minUndoId == 0L) return
        var minX = Int.MAX_VALUE; var minY = Int.MAX_VALUE; var minZ = Int.MAX_VALUE
        var maxX = Int.MIN_VALUE; var maxY = Int.MIN_VALUE; var maxZ = Int.MIN_VALUE
        for (p in positions) {
            if (p.x < minX) minX = p.x; if (p.x > maxX) maxX = p.x
            if (p.y < minY) minY = p.y; if (p.y > maxY) maxY = p.y
            if (p.z < minZ) minZ = p.z; if (p.z > maxZ) maxZ = p.z
        }
        val box = net.minecraft.world.level.levelgen.structure.BoundingBox(
            minX - PENDING_TICK_MARGIN, minY - PENDING_TICK_MARGIN, minZ - PENDING_TICK_MARGIN,
            maxX + PENDING_TICK_MARGIN, maxY + PENDING_TICK_MARGIN, maxZ + PENDING_TICK_MARGIN
        )
        tickClearFilter = java.util.function.Predicate { tick ->
            val id = (tick as UndoableAccess).undoId
            (id >= minUndoId).also { if (it && isDebug) debugLogger("[undo] dropping pending tick $tick (undoId=$id)") }
        }
        blockEventClearFilter = java.util.function.Predicate { event ->
            val id = (event as UndoableAccess).undoId
            (id >= minUndoId).also {
                if (it && isDebug) debugLogger("[undo] dropping pending block event at ${event.posCompat.toShortString()} block=${event.blockCompat} (undoId=$id)")
            }
        }
        try {
            //? if >=1.18 {
            world.blockTicks.clearArea(box)
            world.fluidTicks.clearArea(box)
            //?} else {
            /*(world.blockTicks as com.github.unstoppalezzz.reden.access.TickListAccess).clearArea(box)
            (world.liquidTicks as com.github.unstoppalezzz.reden.access.TickListAccess).clearArea(box)
            *///?}
            world.clearBlockEvents(box)
        } finally {
            tickClearFilter = null
            blockEventClearFilter = null
        }
    }

    @JvmStatic
    fun taggedRecordId(pos: BlockPos): Long {
        if (!recordTags.containsKey(pos.asLong())) return 0L
        return undoRecordsMap.lastEntry()?.key ?: 0L
    }

    @JvmStatic
    fun recordIdForEntity(uuid: java.util.UUID): Long =
        undoRecordsMap.descendingMap().entries.firstOrNull { it.value.entities.containsKey(uuid) }?.key ?: 0L

    @JvmStatic
    fun attributedRecordId(id: Long): Long {
        if (id == 0L) return 0L
        if (com.github.unstoppalezzz.reden.utils.gameFrozen) return id
        val newest = undoRecordsMap.lastEntry()?.key ?: return id
        return if (newest > id || undoRecordsMap[id] == null) newest else id
    }

    @JvmStatic
    fun cleanup() {
        undoRecordsMap.clear()
        undoRecords.clear()
        recordTags.clear()
        frozenPositions.clear()
        suppressedPlates.clear()
        heldTntMinecarts.clear()
        pendingLingerRecordId = null
        pendingLingerExpireTick = Int.MIN_VALUE
        throttleTick = Int.MIN_VALUE
        genericOriginsExpandedThisTick.clear()
        playbackOwners.clear()
        playbackSessions.clear()
        axiomEdits.clear()
        isRestoring = false
    }

    private fun filterLogById(undoId: Long) =
        undoId != 0L

    @JvmStatic
    fun pushRecord(id: Long, reasonSupplier: () -> String): Boolean {
        val reason = reasonSupplier()
        val attributed = attributedRecordId(id)
        val outer = undoRecords.lastOrNull()
        if (attributed == 0L && outer?.record != null) {
            return undoRecords.add(UndoRecordEntry(outer.id, outer.record, reason))
        }
        return undoRecords.add(
            UndoRecordEntry(
                attributed,
                undoRecordsMap[attributed],
                reason
            )
        )
    }
    @JvmStatic
    fun popRecord(reasonSupplier: () -> String): UndoRecordEntry {
        val reason = reasonSupplier()
        if (reason != undoRecords.last().reason) {
            throw IllegalStateException("Cannot pop record with different reason: $reason != ${undoRecords.last().reason}")
        }
        return undoRecords.removeLast()
    }
    val recording: PlayerData.UndoRecord? get() = undoRecords.lastOrNull()?.record

    private fun captureBaselineIfAbsent(
        world: ServerLevel,
        pos: BlockPos,
        transform: (PlayerData.Entry) -> PlayerData.Entry = { it }
    ) {
        val rec = recording ?: return
        //? if <26.1 {
        /*
        if (world.isOutsideBuildHeight(pos)) return
        *///?}
        val key = pos.asLong()
        if (world.getBlockState(pos).hasRecordTag()) {
            recordTags[key] = rec.id
        }
        if (rec.data.containsKey(key)) return
        world.modified(pos)
        val be = world.getChunk(pos).getBlockEntity(pos)
        if (be is net.minecraft.world.level.block.entity.HopperBlockEntity) {
            (be as? UndoableAccess)?.undoId = rec.id
        }
        (be as? BlockEntityInterface)?.saveLastNbt()
        val entry = transform(rec.fromWorld(world, pos, true))
        rec.data.putIfAbsent(key, entry)
        if (isDebug) {
            val lost = if (entry.state.block is net.minecraft.world.level.block.piston.MovingPistonBlock) " (ALREADY MOVING, pre-push state lost)" else ""
            debugLogger("[capture] baseline at ${pos.toShortString()} into record ${rec.id}: ${entry.state}$lost")
        }
    }

    private fun isPistonRelated(state: BlockState): Boolean {
        val block = state.block
        return block is net.minecraft.world.level.block.piston.PistonBaseBlock ||
            block is net.minecraft.world.level.block.piston.PistonHeadBlock ||
            block is net.minecraft.world.level.block.piston.MovingPistonBlock
    }

    private fun captureComparatorSnapshot(world: ServerLevel, pos: BlockPos) {
        try {
            val state = world.getBlockState(pos)
            if (state.block != Blocks.COMPARATOR) return
            val be = world.getBlockEntity(pos) as? BlockEntityInterface ?: return
            be.saveLastNbt()
        } catch (_: Throwable) {
        }
    }

    private fun captureHopperSnapshot(world: ServerLevel, pos: BlockPos) {
        try {
            val state = world.getBlockState(pos)
            if (state.block != Blocks.HOPPER) return
            val be = world.getBlockEntity(pos) as? BlockEntityInterface ?: return
            be.saveLastNbt()
        } catch (_: Throwable) {
        }
    }

    private const val ENTITY_TRIGGER_CAPTURE_RADIUS = 3
    private const val TRIPWIRE_CAPTURE_RADIUS = 4


    private fun captureNearbyEntityTriggerSnapshot(world: ServerLevel, pos: BlockPos, radius: Int) {
        for (dx in -radius..radius) {
            for (dy in -radius..radius) {
                for (dz in -radius..radius) {
                    val candidate = BlockPos(pos.x + dx, pos.y + dy, pos.z + dz)
                    if (world.getBlockState(candidate).block == Blocks.AIR) continue
                    captureBaselineIfAbsent(world, candidate)
                }
            }
        }
    }

    private val DIRECTIONS: Array<Direction> = Direction.values()

    private fun captureNearbyComparatorOrHopperNeighbors(world: ServerLevel, pos: BlockPos) {
        for (dir in DIRECTIONS) {
            val npos = pos.relative(dir)
            captureBaselineIfAbsent(world, npos)
        }

        for (dx in -COMPARATOR_HOPPER_CAPTURE_RADIUS..COMPARATOR_HOPPER_CAPTURE_RADIUS) {
            for (dy in -COMPARATOR_HOPPER_CAPTURE_RADIUS..COMPARATOR_HOPPER_CAPTURE_RADIUS) {
                for (dz in -COMPARATOR_HOPPER_CAPTURE_RADIUS..COMPARATOR_HOPPER_CAPTURE_RADIUS) {
                    if (dx == 0 && dy == 0 && dz == 0) continue
                    val candidate = BlockPos(pos.x + dx, pos.y + dy, pos.z + dz)
                    val state = world.getBlockState(candidate)
                    if (state.block == Blocks.AIR) continue
                    if (state.block == Blocks.REDSTONE_WIRE || state.block is net.minecraft.world.level.block.BaseRailBlock ||
                        isRelevantRedstoneComponent(state) || state.block == Blocks.HOPPER || state.block == Blocks.COMPARATOR
                    ) {
                        captureBaselineIfAbsent(world, candidate)
                    }
                }
            }
        }
    }

    private fun nearbyCaptureRadius(state: BlockState): Int =
        if (state.block == Blocks.COMPARATOR || state.block == Blocks.HOPPER) COMPARATOR_HOPPER_CAPTURE_RADIUS
        else SECONDARY_CAPTURE_RADIUS

    private fun captureNearbyRedstoneSnapshot(
        world: ServerLevel,
        pos: BlockPos,
        radius: Int = SECONDARY_CAPTURE_RADIUS,
        isDirectTrigger: Boolean = true,
        visitedThisPass: MutableSet<Long> = mutableSetOf()
    ) {
        try {
            if (!visitedThisPass.add(pos.asLong())) {
                return
            }

            val originSkip = shouldSkipGenericSnapshotOrigin(world, pos, isDirectTrigger)
            if (originSkip) {
                return
            }

            syncScanCache()
            if (!scanCacheCubeOrigins.add(pos.asLong() * 31 + radius)) return

            for (dx in -radius..radius) {
                for (dy in -radius..radius) {
                    for (dz in -radius..radius) {
                        val candidate = BlockPos(pos.x + dx, pos.y + dy, pos.z + dz)
                        val state = world.getBlockState(candidate)
                        if (state.block == Blocks.AIR) continue
                        if ((dx == 0 && dy == 0 && dz == 0) || state.block == Blocks.REDSTONE_WIRE ||
                            state.block is net.minecraft.world.level.block.BaseRailBlock || isRelevantRedstoneComponent(state)
                        ) {
                            captureBaselineIfAbsent(world, candidate)
                        }
                    }
                }
            }

        } catch (_: Throwable) {
        }
    }

    private fun BlockState.hasRecordTag() = block is TripWireBlock || block is DetectorRailBlock ||
        block is net.minecraft.world.level.block.DispenserBlock

    private fun isEntityTriggerComponent(state: BlockState): Boolean {
        val block = state.block
        return block is PressurePlateBlock || block is TripWireBlock || block is DetectorRailBlock
    }

    private const val CONNECTED_CAPTURE_LIMIT = 400

    private fun isConnectedRedstoneComponent(state: BlockState): Boolean {
        val block = state.block
        return block == Blocks.REDSTONE_WIRE ||
            block is net.minecraft.world.level.block.BaseRailBlock ||
            isRelevantRedstoneComponent(state)
    }

    private val scanCacheExpanded = it.unimi.dsi.fastutil.longs.LongOpenHashSet()
    private val scanCacheCubeOrigins = it.unimi.dsi.fastutil.longs.LongOpenHashSet()
    private var scanCacheRecord: PlayerData.UndoRecord? = null
    private var scanCacheTick = -1

    private fun syncScanCache() {
        val rec = recording
        val tick = com.github.unstoppalezzz.reden.utils.server.tickCount
        if (rec !== scanCacheRecord || tick != scanCacheTick) {
            scanCacheExpanded.clear()
            scanCacheCubeOrigins.clear()
            scanCacheRecord = rec
            scanCacheTick = tick
        }
    }

    private fun captureConnectedRedstoneSnapshot(world: ServerLevel, origin: BlockPos) {
        try {
            syncScanCache()
            val visited = it.unimi.dsi.fastutil.longs.LongOpenHashSet()
            val queue = ArrayDeque<BlockPos>()
            queue.add(origin)
            visited.add(origin.asLong())
            while (queue.isNotEmpty() && visited.size <= CONNECTED_CAPTURE_LIMIT) {
                val pos = queue.removeFirst()
                captureBaselineIfAbsent(world, pos)
                if (!scanCacheExpanded.add(pos.asLong()) && pos != origin) continue
                for (dir in DIRECTIONS) {
                    val npos = pos.relative(dir)
                    val key = npos.asLong()
                    if (!visited.add(key)) continue
                    val state = world.getBlockState(npos)
                    if (state.block == Blocks.AIR) continue
                    if (!isConnectedRedstoneComponent(state)) continue
                    queue.add(npos)
                }
            }
        } catch (_: Throwable) {
        }
    }

    @JvmStatic
    fun captureDispenserSnapshot(world: ServerLevel, pos: BlockPos, front: BlockPos) {
        if (isRestoring) return
        val capture = {
            captureBaselineIfAbsent(world, pos)
            captureBaselineIfAbsent(world, front)
        }
        val path: String
        if (recording != null) {
            capture()
            path = "active recording ${recording?.id}"
        } else {
            val id = taggedRecordId(pos)
            if (id != 0L) {
                undoRecords.add(UndoRecordEntry(id, undoRecordsMap[id], "dispense capture"))
                try {
                    capture()
                } finally {
                    undoRecords.removeLast()
                }
                path = "tagged record $id"
            } else if (isNextToLingeringRecord(pos)) {
                withLingeringRecord(world) { capture() }
                path = "lingering record $pendingLingerRecordId"
            } else {
                path = "NO record (not captured)"
            }
        }
    }

    private fun captureMonitoredBlockSnapshot(world: ServerLevel, pos: BlockPos, blockState: BlockState) {
        captureComparatorSnapshot(world, pos)
        captureHopperSnapshot(world, pos)
        if (shouldRunRedstoneNeighborhoodScan(blockState)) {
            captureNearbyRedstoneSnapshot(world, pos, nearbyCaptureRadius(blockState))
            captureConnectedRedstoneSnapshot(world, pos)
        }
        if (isEntityTriggerComponent(blockState)) {
            captureNearbyEntityTriggerSnapshot(
                world, pos,
                if (blockState.block is TripWireBlock) TRIPWIRE_CAPTURE_RADIUS else ENTITY_TRIGGER_CAPTURE_RADIUS
            )
        }

        captureBaselineIfAbsent(world, pos)
        try {
            if (blockState.block == Blocks.COMPARATOR || blockState.block == Blocks.HOPPER) {
                captureNearbyComparatorOrHopperNeighbors(world, pos)
            }
        } catch (_: Throwable) {
        }
        recording?.lastChangedTick = com.github.unstoppalezzz.reden.utils.server.tickCount
    }

    private fun isNextToLingeringRecord(pos: BlockPos): Boolean {
        if (com.github.unstoppalezzz.reden.utils.gameFrozen) return false
        if (com.github.unstoppalezzz.reden.utils.server.tickCount > pendingLingerExpireTick) return false
        val id = pendingLingerRecordId ?: return false
        val data = undoRecordsMap[id]?.data ?: return false
        if (data.containsKey(pos.asLong())) return true
        for (dir in DIRECTIONS) {
            if (data.containsKey(pos.relative(dir).asLong())) return true
        }
        return false
    }

    @JvmStatic
    fun monitorSetBlock(world: ServerLevel, pos: BlockPos, blockState: BlockState) {
        if (isRestoring) return
        if (isDebug && recording == null) {
            val old = world.getBlockState(pos)
            if (isPistonRelated(old) || isPistonRelated(blockState)) {
                debugLogger(
                    "[unrecorded] setBlock at ${pos.toShortString()}: $old -> $blockState, " +
                        "linger=$pendingLingerRecordId expires=$pendingLingerExpireTick now=${com.github.unstoppalezzz.reden.utils.server.tickCount}"
                )
            }
        }
        world.modified(pos)

        val isChainReactionCandidate = isEntityTriggerComponent(blockState) ||
            shouldRunRedstoneNeighborhoodScan(blockState) ||
            blockState.block is net.minecraft.world.level.block.TntBlock

        if (recording != null) {
            captureMonitoredBlockSnapshot(world, pos, blockState)
            return
        }

        if (pendingLingerRecordId == null || com.github.unstoppalezzz.reden.utils.server.tickCount > pendingLingerExpireTick) return
        if (!isChainReactionCandidate && !isNextToLingeringRecord(pos)) return

        withLingeringRecord(world) {
            captureMonitoredBlockSnapshot(world, pos, blockState)
        }
    }


    @JvmStatic
    fun monitorSetBlock(blockEntity: Any?) {
        if (isRestoring) return
        if (blockEntity !is BlockEntity) return
        if (blockEntity is net.minecraft.world.level.block.entity.SignBlockEntity) return
        val world = blockEntity.level
        if (world is ServerLevel) {
            world.modified(blockEntity.blockPos)
            if (recording == null) {
                if (isNextToLingeringRecord(blockEntity.blockPos)) {
                    withLingeringRecord(world) { monitorSetBlock(blockEntity) }
                }
                return
            }

            captureComparatorSnapshot(world, blockEntity.blockPos)
            captureHopperSnapshot(world, blockEntity.blockPos)
            if (shouldRunRedstoneNeighborhoodScan(blockEntity.blockState)) {
                captureNearbyRedstoneSnapshot(world, blockEntity.blockPos, nearbyCaptureRadius(blockEntity.blockState))
            }

            captureBaselineIfAbsent(world, blockEntity.blockPos)
            try {
                if (blockEntity.blockState.block == Blocks.COMPARATOR || blockEntity.blockState.block == Blocks.HOPPER) {
                    captureNearbyComparatorOrHopperNeighbors(world, blockEntity.blockPos)
                }
            } catch (_: Throwable) {
            }
            recording?.lastChangedTick = com.github.unstoppalezzz.reden.utils.server.tickCount
        }
    }

    fun ServerLevel.modified(pos: BlockPos, time: Int = com.github.unstoppalezzz.reden.utils.server.tickCount) = getChunk(pos).run {
        //? if <= 1.21.1
        /*isUnsaved = true*/
        //? if >= 1.21.2
        markUnsaved()
        sectionAt(pos.y) as ChunkSectionInterface
    }.setModifyTime(pos, time)

    @JvmStatic
    fun postSetBlock(world: ServerLevel, pos: BlockPos, finalState: BlockState, beChangeOnly: Boolean) {
        if (isRestoring) return
        val be = world.getBlockEntity(pos) as BlockEntityInterface?
        if (be != null) {
            val data = be.lastSavedNbt

            if (beChangeOnly) {
                world.modified(pos)
                val capture = {
                    captureBaselineIfAbsent(world, pos) { entry ->
                        if (data != null) entry.copy(beData = data) else entry
                    }
                }
                if (recording != null) capture()
                else if (isNextToLingeringRecord(pos)) withLingeringRecord(world) { capture() }
            }
        }
    }

    /**
     * 此函数有危险副作用
     *
     * 使用此函数将**立刻**产生缓存的副作用
     *
     * 此缓存可能在没有确认的情况下不经检查直接调用
     */
    private fun addRecord(
        cause: PlayerData.UndoRecord.Cause,
        player: ServerPlayer,
        allowNested: Boolean = false
    ): PlayerData.UndoRecord {
        if (!allowNested && undoRecords.size != 0) {
            throw IllegalStateException("Cannot add record when there is already one.")
        }
        val undoRecord = PlayerData.UndoRecord(
            id = recordId,
            //? if <= 1.21.5
            /*lastChangedTick = com.github.unstoppalezzz.reden.utils.server.tickCount,*/
            //? if >= 1.21.6
            lastChangedTick = com.github.unstoppalezzz.reden.utils.server.tickCount,
            cause = cause
        )
        undoRecordsMap[recordId] = undoRecord
        recordId++
        return undoRecord
    }

    internal fun removeRecord(id: Long) = undoRecordsMap.remove(id)

    @Suppress("unused")
    @JvmStatic
    fun playerStartRecording(player: ServerPlayer) = playerStartRecording(player, PlayerData.UndoRecord.Cause.UNKNOWN)
    const val PLATE_MERGE_TICKS = 20

    private class StartedRecord(val player: java.util.UUID, val id: Long, val tick: Int)
    private var lastMergeableRecord: StartedRecord? = null

    @JvmStatic
    fun playerStartRecording(
        player: ServerPlayer,
        cause: PlayerData.UndoRecord.Cause
    ) = playerStartRecording(player, cause, 0)

    @JvmStatic
    fun playerStartRecording(
        player: ServerPlayer,
        cause: PlayerData.UndoRecord.Cause,
        mergeTicks: Int
    ) {
        val playerView = player.data()
        if (!playerView.canRecord) return
        if (!playerView.isRecording && undoRecords.size != 0) return
        if (!playerView.isRecording) {
            val now = com.github.unstoppalezzz.reden.utils.server.tickCount
            val merged = if (mergeTicks <= 0) null else lastMergeableRecord
                ?.takeIf { it.player == player.uuid && now - it.tick in 0..mergeTicks }
                ?.let { undoRecordsMap[it.id] }
                ?.takeIf { it.cause == cause && playerView.undo.lastOrNull() === it }
            if (merged != null) {
                lastMergeableRecord = StartedRecord(player.uuid, merged.id, now)
                playerView.isRecording = true
                if (isDebug) debugLogger("[record] merged into ${merged.id} cause=$cause player=${player.scoreboardName} tick=$now")
                undoRecords.add(UndoRecordEntry(merged.id, merged, "player recording/${player.scoreboardName}/$cause"))
                return
            }
            playerView.isRecording = true
            val record = addRecord(cause, player)
            lastMergeableRecord = if (mergeTicks > 0) StartedRecord(player.uuid, record.id, now) else null
            SurvivalUndo.startRecord(player, record)
            playerView.undo.add(record)
            if (isDebug) {
                val caller = Throwable().stackTrace
                    .drop(1)
                    .filterNot { it.className.startsWith("com.github.unstoppalezzz.reden.mixinhelper") }
                    .take(4)
                    .joinToString(" <- ") { "${it.className.substringAfterLast('.')}.${it.methodName}" }
                debugLogger(
                    "[record] created ${record.id} cause=$cause player=${player.scoreboardName} " +
                        "tick=${com.github.unstoppalezzz.reden.utils.server.tickCount} via $caller"
                )
            }
            pushRecord(record.id) { "player recording/${player.scoreboardName}/$cause" }
        }
    }

    @JvmStatic
    fun playerStopRecording(player: ServerPlayer) = playerStopRecording(player, false)

    @JvmStatic
    fun playerStopAttackRecording(player: ServerPlayer) = playerStopRecording(player, true)

    private fun playerStopRecording(player: ServerPlayer, discardNonLethalHit: Boolean) {
        val playerView = player.data()
        if (playerView.isRecording) {
            playerView.isRecording = false
            val stopping = recording
            stopping?.let { SurvivalUndo.stopRecord(player, it) }
            val stoppingRecordId = stopping?.id
            popRecord { "player recording/${player.scoreboardName}/${stopping?.cause}" }
            if (stopping != null && (stopping.isNoOp() || (discardNonLethalHit && stopping.isNonLethalHit(player)))) {
                removeRecord(stopping.id)
                playerView.undo.remove(stopping)
                if (isDebug) debugLogger("[record] discarded empty record ${stopping.id} cause=${stopping.cause}")
                return
            }
            if (stoppingRecordId != null) {
                pendingLingerRecordId = stoppingRecordId
                pendingLingerExpireTick =
                    //? if <= 1.21.5
                    /*com.github.unstoppalezzz.reden.utils.server.tickCount + ENTITY_TRIGGER_LINGER_TICKS*/
                    //? if >= 1.21.6
                    com.github.unstoppalezzz.reden.utils.server.tickCount + ENTITY_TRIGGER_LINGER_TICKS
            }
            clearRedoAndTrim(playerView)
        }
    }

    private fun clearRedoAndTrim(playerView: PlayerData) {
        playerView.redo
            .onEach { removeRecord(it.id) }
            .clear()
        var sum = playerView.undo.sumOf(PlayerData.UndoRecord::getMemorySize)
        val allowedUndoSizeInBytes = 30 * 1024 * 1024
        if (allowedUndoSizeInBytes >= 0) {
            while (sum > allowedUndoSizeInBytes) {
                val oldest = playerView.undo.first()
                if (isDebug) debugLogger("[record] over memory limit ($sum bytes), dropping oldest record ${oldest.id}")
                removeRecord(oldest.id)
                playerView.undo.removeFirst()
                sum -= oldest.getMemorySize()
            }
        }
    }


    private const val PLAYBACK_GRACE_TICKS = 20
    private const val PLAYBACK_REASON = "capture-playback"

    private class PlaybackSession(val player: java.util.UUID, val recordId: Long, var lastActiveTick: Int)

    private val playbackOwners = HashMap<net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level>, java.util.UUID>()
    private val playbackSessions = HashMap<net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level>, PlaybackSession>()

    @JvmStatic
    fun notePlaybackCommand(player: ServerPlayer, level: ServerLevel, command: String) {
        if (!CapturePlayback.loaded || !CapturePlayback.isPlaybackCommand(command)) return
        playbackOwners[level.dimension()] = player.uuid
    }

    @JvmStatic
    fun beginPlaybackDispatch(level: ServerLevel): Boolean {
        if (isRestoring) return false
        val key = level.dimension()
        val now = com.github.unstoppalezzz.reden.utils.server.tickCount

        var session = playbackSessions[key]
        if (session != null && undoRecordsMap[session.recordId] == null) {
            playbackSessions.remove(key)
            session = null
        }
        if (session == null) {
            val owner = playbackOwners[key] ?: return false
            val player = com.github.unstoppalezzz.reden.utils.server.playerList.getPlayer(owner) ?: return false
            session = startPlaybackSession(player, now) ?: return false
            playbackSessions[key] = session
        }
        session.lastActiveTick = now
        val record = undoRecordsMap[session.recordId] ?: return false
        undoRecords.add(UndoRecordEntry(record.id, record, PLAYBACK_REASON))
        return true
    }

    @JvmStatic
    fun endPlaybackDispatch() {
        val index = undoRecords.indexOfLast { it.reason == PLAYBACK_REASON }
        if (index < 0) return
        if (index != undoRecords.lastIndex) {
            Reden.LOGGER.warn("Unbalanced undo records after playback dispatch: ${undoRecords.drop(index + 1).map { it.reason }}")
        }
        while (undoRecords.size > index) undoRecords.removeLast()
    }

    private fun tickPlaybackSessions() {
        if (playbackSessions.isEmpty()) return
        val server = com.github.unstoppalezzz.reden.utils.server
        val now = server.tickCount
        playbackSessions.entries.toList().forEach { (key, session) ->
            val level = server.getLevel(key)
            if (level != null && CapturePlayback.hasPlayback(level)) {
                session.lastActiveTick = now
            } else if (now - session.lastActiveTick > PLAYBACK_GRACE_TICKS) {
                finishPlaybackSession(key, session, now)
            }
        }
    }

    private fun startPlaybackSession(player: ServerPlayer, now: Int): PlaybackSession? {
        val view = player.data()
        if (!view.canRecord || view.isRecording) return null
        val record = addRecord(PlayerData.UndoRecord.Cause.COMMAND, player, allowNested = true)
        SurvivalUndo.startRecord(player, record)
        view.undo.add(record)
        if (isDebug) debugLogger("[record] created ${record.id} for capture-playback, player=${player.scoreboardName} tick=$now")
        return PlaybackSession(player.uuid, record.id, now)
    }

    private fun finishPlaybackSession(
        key: net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level>,
        session: PlaybackSession,
        now: Int
    ) {
        playbackSessions.remove(key)
        val record = undoRecordsMap[session.recordId] ?: return
        val player = com.github.unstoppalezzz.reden.utils.server.playerList.getPlayer(session.player)
        val view = player?.data()
        player?.let { SurvivalUndo.stopRecord(it, record) }
        if (record.isNoOp()) {
            removeRecord(record.id)
            view?.undo?.remove(record)
            if (isDebug) debugLogger("[record] discarded empty capture-playback record ${record.id}")
            return
        }
        pendingLingerRecordId = record.id
        pendingLingerExpireTick = now + ENTITY_TRIGGER_LINGER_TICKS
        view?.let(::clearRedoAndTrim)
        if (isDebug) debugLogger("[record] finished capture-playback record ${record.id}, ${record.data.size} blocks")
    }

    private const val AXIOM_MAX_TRACKED_BLOCKS = 500_000

    private class AxiomEdit(val level: ServerLevel?, val captured: it.unimi.dsi.fastutil.longs.LongArrayList?)

    private val axiomEdits = HashMap<java.util.UUID, AxiomEdit>()

    private fun canBeginAxiomEdit(player: ServerPlayer): Boolean {
        if (isRestoring || undoRecords.isNotEmpty()) return false
        val view = player.data()
        return view.canRecord && !view.isRecording
    }

    private fun beginAxiomEdit(player: ServerPlayer, edit: AxiomEdit): Boolean {
        if (!canBeginAxiomEdit(player)) return false
        playerStartRecording(player, PlayerData.UndoRecord.Cause.AXIOM)
        if (!player.data().isRecording) return false
        axiomEdits[player.uuid] = edit
        return true
    }

    @JvmStatic
    fun beginAxiomEdit(player: ServerPlayer) {
        beginAxiomEdit(player, AxiomEdit(null, null))
    }

    @JvmStatic
    fun beginAxiomBufferEdit(player: ServerPlayer?, level: ServerLevel, buffer: Any) {
        if (player == null || !canBeginAxiomEdit(player)) return
        val positions = com.github.unstoppalezzz.reden.undo.Axiom.bufferPositions(buffer, level, AXIOM_MAX_TRACKED_BLOCKS) ?: return
        if (positions.size > AXIOM_MAX_TRACKED_BLOCKS) {
            player.sendSystemMessage(Text.translatable("reden.feature.undo.axiom.too_large", AXIOM_MAX_TRACKED_BLOCKS))
            return
        }
        val captured = it.unimi.dsi.fastutil.longs.LongArrayList(positions.size)
        if (!beginAxiomEdit(player, AxiomEdit(level, captured))) return
        val rec = recording ?: return
        val pos = BlockPos.MutableBlockPos()
        val iter = positions.iterator()
        while (iter.hasNext()) {
            val key = iter.nextLong()
            if (rec.data.containsKey(key)) continue
            pos.set(key)
            val immutable = pos.immutable()
            level.modified(immutable)
            rec.data[key] = rec.fromWorld(level, immutable, false)
            captured.add(key)
        }
        rec.lastChangedTick = com.github.unstoppalezzz.reden.utils.server.tickCount
        if (isDebug) debugLogger("[axiom] captured ${captured.size} blocks into record ${rec.id} for ${player.scoreboardName}")
    }

    @JvmStatic
    fun endAxiomEdit(player: ServerPlayer) {
        val edit = axiomEdits.remove(player.uuid) ?: return
        val rec = recording
        if (rec != null && edit.level != null && edit.captured != null) {
            val pos = BlockPos.MutableBlockPos()
            val iter = edit.captured.iterator()
            while (iter.hasNext()) {
                val key = iter.nextLong()
                val entry = rec.data[key] ?: continue
                if (entry.beData != null || entry.state.hasBlockEntity()) continue
                if (edit.level.getBlockState(pos.set(key)) === entry.state) rec.data.remove(key)
            }
        }
        playerStopRecording(player)
    }

    private fun closeDanglingAxiomEdits() {
        if (axiomEdits.isEmpty()) return
        val server = com.github.unstoppalezzz.reden.utils.server
        for (uuid in axiomEdits.keys.toList()) {
            Reden.LOGGER.warn("Axiom edit by $uuid didn't finish normally, closing its undo record")
            val player = server.playerList.getPlayer(uuid)
            if (player != null) {
                endAxiomEdit(player)
            } else {
                axiomEdits.remove(uuid)
                undoRecords.removeAll { it.reason.startsWith("player recording/") && it.reason.endsWith("/${PlayerData.UndoRecord.Cause.AXIOM}") }
            }
        }
    }

    private fun PlayerData.UndoRecord.isNoOp() = data.isEmpty() && entities.isEmpty() && killedPlayers.isEmpty()

    private fun PlayerData.UndoRecord.isNonLethalHit(player: ServerPlayer): Boolean {
        if (data.isNotEmpty() || killedPlayers.isNotEmpty()) return false
        val level = player.levelCompat as ServerLevel
        return entities.keys.all { uuid ->
            val entity = level.getEntity(uuid) as? net.minecraft.world.entity.LivingEntity
            entity != null && !entity.isDeadOrDying && !entity.isRemoved
        }
    }

    @JvmStatic
    fun playerStopRecordingUnlessSurvival(player: ServerPlayer) {
        if (player.data().isRecording && recording?.survival != null) return
        playerStopRecording(player)
    }

    private fun refreshLingeringSurvivalRecord() {
        val id = pendingLingerRecordId ?: return
        if (com.github.unstoppalezzz.reden.utils.server.tickCount > pendingLingerExpireTick + 1) return
        val record = undoRecordsMap[id] ?: return
        SurvivalUndo.snapshotContainers(record, record.survival ?: return)
    }

    private fun playerQuit(player: ServerPlayer) =
        player.data().undo.forEach { removeRecord(it.id) }

    @JvmStatic
    fun tryAddRelatedEntity(entity: Entity) {
        if (isInitializingEntity) return
        recordEntityState(entity)
    }


    @JvmStatic
    fun recordEntityState(entity: Entity) {
        if (entity.noPhysics) return
        if (entity is ServerPlayer) return
        run {
            recording?.entities?.computeIfAbsent(entity.uuid) {
                PlayerData.EntityEntryImpl(
                    entity.type,
                    //? if < 1.21.6 {
                    /*CompoundTag().apply(entity::saveWithoutId).also { defuseTntMinecart(entity, it) },
                    *///?} else {
                    net.minecraft.world.level.storage.TagValueOutput.createWithContext(
                        net.minecraft.util.ProblemReporter.DISCARDING,
                        entity.level().registryAccess()
                    ).apply(entity::saveWithoutId).buildResult().also { defuseTntMinecart(entity, it) },
                    //?}
                    entity.blockPosition()
                )
            }
        }
    }

    private fun defuseTntMinecart(entity: Entity, nbt: CompoundTag) {
        //? if >= 1.21.11 {
        if (entity !is net.minecraft.world.entity.vehicle.minecart.MinecartTNT) return
        //?} else {
        /*if (entity !is net.minecraft.world.entity.vehicle.MinecartTNT) return
        *///?}
        //? if >= 1.21.4 {
        nbt.putInt("fuse", -1)
        //?} else {
        /*nbt.putInt("TNTFuse", -1)
        *///?}
    }

    @JvmField var isInitializingEntity = false
    @JvmField var suppressDeathDrops = false

    fun snapshotPlayer(player: ServerPlayer) = PlayerData.KilledPlayer(
        player.saveWithoutId(CompoundTag()),
        player.levelCompat.dimension(),
        player.x, player.y, player.z,
        player.yRot, player.xRot
    )

    @JvmStatic
    fun playerKilled(player: ServerPlayer) {
        if (player.isDeadOrDying) return
        recording?.killedPlayers?.putIfAbsent(player.uuid, snapshotPlayer(player))
    }

    @JvmStatic
    fun entitySpawned(entity: Entity) {
        if (entity is ServerPlayer) return
        recording?.entities?.putIfAbsent(entity.uuid, PlayerData.NotExistEntityEntry)
        recording?.survival?.spawnedTypes?.putIfAbsent(entity.uuid, entity.type)
    }

    @JvmStatic
    fun itemEntityStackSet(entity: ItemEntity) {
        val record = recording ?: return
        val info = record.survival ?: return
        if (entity.item.isEmpty || record.entities[entity.uuid] != PlayerData.NotExistEntityEntry) return
        info.droppedItems.putIfAbsent(entity.uuid, entity.item.copy())
    }

    init {
        ServerPlayConnectionEvents.DISCONNECT.register { handler, _ -> playerQuit(handler.player) }
        ServerTickEvents.END_SERVER_TICK.register {
            refreshLingeringSurvivalRecord()
            releaseSteppedOffPlates()
            tickPlaybackSessions()
            closeDanglingAxiomEdits()
        }
    }
}
