package com.gitee.planners.core.skill.pick

import com.gitee.planners.api.pick.DirectionPickDefinition
import com.gitee.planners.api.pick.EntityPickDefinition
import com.gitee.planners.api.pick.PickCandidateFilter
import com.gitee.planners.api.pick.PickCloseReason
import com.gitee.planners.api.pick.PickContext
import com.gitee.planners.api.pick.PickDefinition
import com.gitee.planners.api.pick.PickDirectionInput
import com.gitee.planners.api.pick.PickDirectionResult
import com.gitee.planners.api.pick.PickEntityInput
import com.gitee.planners.api.pick.PickEntityResult
import com.gitee.planners.api.pick.PickLocResult
import com.gitee.planners.api.pick.PickPositionInput
import com.gitee.planners.api.pick.PickPresentation
import com.gitee.planners.api.pick.PickResult
import com.gitee.planners.api.pick.PositionPickDefinition
import com.gitee.planners.core.player.PlayerSkill
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.World
import org.bukkit.block.Block
import org.bukkit.entity.Entity
import org.bukkit.entity.EntityType
import org.bukkit.entity.Player
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockbukkit.mockbukkit.MockBukkit
import org.mockbukkit.mockbukkit.ServerMock
import org.mockito.Mockito
import java.util.UUID

/**
 * Planners 自建的指向会话必须重新校验客户端上报，并统一驱动实体射线宽容解析与预览回调。
 */
class PlannersPickSessionTest {

    private lateinit var server: ServerMock
    private lateinit var presentation: RecordingPresentation

    /**
     * 准备 MockBukkit 与记录型表现后端。
     */
    @BeforeEach
    fun setUp() {
        server = MockBukkit.mock()
        presentation = RecordingPresentation()
    }

    /**
     * 每个用例后关闭 MockBukkit。
     */
    @AfterEach
    fun reset() {
        MockBukkit.unmock()
    }

    /**
     * 合法落点应通过，并在开始与结束时通知表现后端。
     */
    @Test
    fun confirmPositionAcceptsStandingPoint() {
        val definition = PositionPickDefinition(200, 16.0, PositionPickDefinition.PLACEMENT_SURFACE, true)
        val session = session(definition, playerWithFloor(), null)
        session.begin()
        val result = session.confirm(PickPositionInput(1L, 0.5, 64.0, 0.5))
        assertNotNull(result)
        assertTrue(result is PickLocResult)
        session.close(PickCloseReason.CONFIRMED)
        assertEquals(1, presentation.opened)
        assertEquals(1, presentation.closed)
    }

    /**
     * 超过距离上限的落点必须拒绝。
     */
    @Test
    fun confirmPositionRejectsTooFar() {
        val definition = PositionPickDefinition(200, 4.0, PositionPickDefinition.PLACEMENT_SURFACE, false)
        val session = session(definition, playerWithFloor(), null)
        val result = session.confirm(PickPositionInput(1L, 12.5, 64.0, 0.5))
        assertNull(result)
    }

    /**
     * 落点下方不是实心方块时必须拒绝。
     */
    @Test
    fun confirmPositionRejectsWithoutFloor() {
        val definition = PositionPickDefinition(200, 16.0, PositionPickDefinition.PLACEMENT_SURFACE, false)
        val world = Mockito.mock(World::class.java)
        mockBlocks(world, 0)
        val player = Mockito.mock(Player::class.java)
        Mockito.`when`(player.world).thenReturn(world)
        Mockito.`when`(player.eyeLocation).thenReturn(Location(world, 0.5, 64.0, 0.5))
        val session = session(definition, player, null)
        val result = session.confirm(PickPositionInput(1L, 0.5, 64.0, 0.5))
        assertNull(result)
    }

    /**
     * 夹角在上限内且目标存活时通过直指校验。
     */
    @Test
    fun confirmEntityAcceptsWithinAngle() {
        val world = server.addSimpleWorld("world")
        val zombie = world.spawnEntity(Location(world, 0.5, 64.0, 3.0), EntityType.ZOMBIE)
        val definition = EntityPickDefinition(40, 16.0, 30.0, false, null)
        val player = mockPlayer(world, Location(world, 0.5, 64.0, 0.5))
        val session = session(definition, player, null)
        val aim = targetDirection(player.eyeLocation, zombie)
        val result = session.confirm(PickEntityInput(1L, zombie.uniqueId, aim[0], aim[1], aim[2]))
        assertNotNull(result)
        assertTrue(result is PickEntityResult)
    }

    /**
     * 相机朝向与目标方向夹角超限时必须拒绝。
     */
    @Test
    fun confirmEntityRejectsBeyondAngle() {
        val world = server.addSimpleWorld("world")
        val zombie = world.spawnEntity(Location(world, 0.5, 64.0, 3.0), EntityType.ZOMBIE)
        val definition = EntityPickDefinition(40, 16.0, 30.0, false, null)
        val player = mockPlayer(world, Location(world, 0.5, 64.0, 0.5))
        val session = session(definition, player, null)
        val result = session.confirm(PickEntityInput(1L, zombie.uniqueId, 0.0, 0.0, -1.0))
        assertNull(result)
    }

    /**
     * 未启用宽容时，客户端没有上报实体按未选中返回，由会话层决定是否兜底。
     */
    @Test
    fun confirmEntityWithoutReportedTargetReturnsNull() {
        val definition = EntityPickDefinition(40, 16.0, 30.0, false, EntityPickDefinition.FALLBACK_SELF)
        val session = session(definition, playerWithFloor(), null)
        val result = session.confirm(PickEntityInput(1L, null, 0.0, 0.0, 1.0))
        assertNull(result)
    }

    /**
     * 启用 `tolerance` 后，自动在合规候选中选离射线最近的实体，天然穿透挡路的非候选实体。
     */
    @Test
    fun toleranceSelectsClosestFilteredEntityToRayAndIgnoresBlocker() {
        val world = server.addSimpleWorld("world")
        val blockerMob = world.spawnEntity(Location(world, 0.0, 64.0, 4.0), EntityType.ZOMBIE)
        val nearAlly = world.spawnEntity(Location(world, 0.8, 64.0, 8.0), EntityType.VILLAGER)
        val sideAlly = world.spawnEntity(Location(world, 1.8, 64.0, 8.0), EntityType.VILLAGER)
        val farOffAlly = world.spawnEntity(Location(world, 4.5, 64.0, 8.0), EntityType.VILLAGER)

        val player = mockPlayer(world, Location(world, 0.0, 64.0, 0.0))
        val allowedIds = setOf(nearAlly.uniqueId, sideAlly.uniqueId, farOffAlly.uniqueId)
        val filter = object : PickCandidateFilter {
            override fun accept(entity: Entity): Boolean {
                return allowedIds.contains(entity.uniqueId)
            }
        }
        val definition = EntityPickDefinition(200, 15.0, 50.0, false, EntityPickDefinition.FALLBACK_SELF, 2.0)
        val session = session(definition, player, filter)

        // 客户端射线被正前方的 blockerMob 挡住，仍应穿透选出离射线最近（0.8 格 <= 2.0）的 nearAlly
        val rayAlongZ = PickEntityInput(1L, blockerMob.uniqueId, 0.0, 0.0, 1.0, 0.0, 65.0, -2.0)
        session.update(rayAlongZ)
        assertEquals(listOf<UUID?>(nearAlly.uniqueId), presentation.candidates)

        // 同目标持续瞄准不重复回调
        session.update(rayAlongZ)
        assertEquals(1, presentation.candidates.size)

        // 确认结果与预览完全一致
        val confirmed = session.confirm(rayAlongZ) as? PickEntityResult
        assertNotNull(confirmed)
        assertEquals(nearAlly.uniqueId, confirmed!!.entity.uniqueId)

        // 准星偏到无合规目标覆盖的空地（距最近候选 > 2.0 格），预览清空且确认返回 null
        val aimEmpty = PickEntityInput(1L, null, -1.0, 0.0, 0.0, 0.0, 65.0, -2.0)
        session.update(aimEmpty)
        assertEquals(listOf<UUID?>(nearAlly.uniqueId, null), presentation.candidates)
        assertNull(session.confirm(aimEmpty))
    }

    /**
     * 启用 `tolerance` 后，客户端直指命中合规实体时优先锁定该直指目标。
     */
    @Test
    fun tolerancePrefersDirectHitCandidate() {
        val world = server.addSimpleWorld("world")
        val allyA = world.spawnEntity(Location(world, 0.2, 64.0, 6.0), EntityType.VILLAGER)
        val allyB = world.spawnEntity(Location(world, 0.9, 64.0, 8.0), EntityType.VILLAGER)
        val player = mockPlayer(world, Location(world, 0.0, 64.0, 0.0))
        val filter = object : PickCandidateFilter {
            override fun accept(entity: Entity): Boolean {
                return entity.uniqueId == allyA.uniqueId || entity.uniqueId == allyB.uniqueId
            }
        }
        val definition = EntityPickDefinition(200, 15.0, 50.0, false, null, 2.0)
        val session = session(definition, player, filter)

        val directB = PickEntityInput(1L, allyB.uniqueId, 0.0, 0.0, 1.0, 0.0, 65.0, 0.0)
        val confirmed = session.confirm(directB) as? PickEntityResult
        assertNotNull(confirmed)
        assertEquals(allyB.uniqueId, confirmed!!.entity.uniqueId)
    }

    /**
     * 过肩相机在目标距玩家模型 0~2 格内时，夹角必须以相机起点计算，不能因眼睛视差被拒。
     */
    @Test
    fun overShoulderCameraSelectsCloseRangeTargetWithinTwoBlocks() {
        val world = server.addSimpleWorld("world")
        val player = mockPlayer(world, Location(world, 0.0, 64.0, 0.0))
        // 模拟 wand-combat 过肩视角：相机在角色右后上方 (+1.31, +0.29, -5.15)
        // 目标站在角色右侧 1.31 格、前向 0.5 格处（距玩家模型 < 2 格），正好位于相机准星正线上
        val closeAlly = world.spawnEntity(Location(world, 1.31, 64.0, 0.5), EntityType.VILLAGER)
        val filter = object : PickCandidateFilter {
            override fun accept(entity: Entity): Boolean {
                return entity.uniqueId == closeAlly.uniqueId
            }
        }
        // 同时覆盖宽容模式（tolerance=2.0）与严格直指模式（tolerance=0.0, angle=35）
        val tolerantSession = session(EntityPickDefinition(200, 15.0, 35.0, false, null, 2.0), player, filter)
        val directSession = session(EntityPickDefinition(200, 15.0, 35.0, false, null, 0.0), player, filter)

        val closeAim = PickEntityInput(1L, closeAlly.uniqueId, 0.0, -0.15, 0.99, 1.31, 65.91, -5.15)
        val tolerantResult = tolerantSession.confirm(closeAim) as? PickEntityResult
        val directResult = directSession.confirm(closeAim) as? PickEntityResult
        assertNotNull(tolerantResult)
        assertNotNull(directResult)
        assertEquals(closeAlly.uniqueId, tolerantResult!!.entity.uniqueId)
        assertEquals(closeAlly.uniqueId, directResult!!.entity.uniqueId)
    }

    /**
     * 上报异常遥远的伪造相机坐标时，自动回退玩家眼部坐标校验以防止绕过角度限制。
     */
    @Test
    fun forgedFarCameraFallsBackToPlayerEyeForAngleCheck() {
        val world = server.addSimpleWorld("world")
        val player = mockPlayer(world, Location(world, 0.0, 64.0, 0.0))
        val sideTarget = world.spawnEntity(Location(world, 3.0, 64.0, 0.0), EntityType.ZOMBIE)
        val session = session(EntityPickDefinition(40, 16.0, 20.0, false, null, 0.0), player, null)

        // 伪造一个距玩家 50 格远的相机点对准 sideTarget，应回退到玩家眼部并因夹角 90° > 20° 拒绝
        val forged = PickEntityInput(1L, sideTarget.uniqueId, 0.0, 0.0, 1.0, 3.0, 65.0, -50.0)
        assertNull(session.confirm(forged))
    }

    /**
     * 俯仰角超过上限的方向必须拒绝，水平方向必须通过。
     */
    @Test
    fun confirmDirectionChecksPitchLimit() {
        val definition = DirectionPickDefinition(30, 30.0)
        val session = session(definition, playerWithFloor(), null)
        assertNull(session.confirm(PickDirectionInput(1L, 0.0, 1.0, 0.0)))
        val result: PickResult? = session.confirm(PickDirectionInput(1L, 1.0, 0.0, 0.0))
        assertTrue(result is PickDirectionResult)
    }

    /**
     * 组装会话。
     *
     * @param definition 本次定义。
     * @param player 施法者替身。
     * @param filter 候选过滤器。
     * @return 会话实例。
     */
    private fun session(definition: PickDefinition, player: Player, filter: PickCandidateFilter?): PlannersPickSession {
        val skill = Mockito.mock(PlayerSkill::class.java)
        val context = PickContext(1L, player, skill, definition, "keyboard.f", filter)
        return PlannersPickSession(context, presentation)
    }

    /**
     * 构造带世界坐标与眼睛位置的施法者替身。
     *
     * @param world 所在世界。
     * @param location 脚底位置。
     * @return 施法者替身。
     */
    private fun mockPlayer(world: World, location: Location): Player {
        val player = Mockito.mock(Player::class.java)
        Mockito.`when`(player.uniqueId).thenReturn(UUID.randomUUID())
        Mockito.`when`(player.world).thenReturn(world)
        Mockito.`when`(player.location).thenReturn(location)
        Mockito.`when`(player.eyeLocation).thenReturn(location.clone().add(0.0, 1.62, 0.0))
        Mockito.`when`(player.hasLineOfSight(Mockito.any(Entity::class.java))).thenReturn(true)
        return player
    }

    /**
     * 构造一个站得住的地面世界：y=63 实心，其余可通行。
     *
     * @return 施法者替身。
     */
    private fun playerWithFloor(): Player {
        val world = Mockito.mock(World::class.java)
        mockBlocks(world, 63)
        val player = Mockito.mock(Player::class.java)
        Mockito.`when`(player.uniqueId).thenReturn(UUID.randomUUID())
        Mockito.`when`(player.world).thenReturn(world)
        Mockito.`when`(player.location).thenReturn(Location(world, 0.5, 64.0, 0.5))
        Mockito.`when`(player.eyeLocation).thenReturn(Location(world, 0.5, 64.0, 0.5))
        Mockito.`when`(player.hasLineOfSight(Mockito.any(Entity::class.java))).thenReturn(true)
        return player
    }

    /**
     * 让方块查询在指定高度以下返回实心方块。
     *
     * @param world 世界替身。
     * @param solidTop 实心方块的最大 Y。
     */
    private fun mockBlocks(world: World, solidTop: Int) {
        Mockito.`when`(world.getBlockAt(Mockito.any(Location::class.java))).thenAnswer { invocation ->
            val location = invocation.arguments[0] as Location
            val solid = location.blockY <= solidTop
            val block = Mockito.mock(Block::class.java)
            Mockito.`when`(block.type).thenReturn(if (solid) Material.STONE else Material.AIR)
            Mockito.`when`(block.isPassable).thenReturn(!solid)
            block
        }
    }

    /**
     * 计算施法者眼睛指向实体中心的方向。
     *
     * @param eye 施法者眼睛位置。
     * @param entity 目标实体。
     * @return 归一化方向分量数组。
     */
    private fun targetDirection(eye: Location, entity: Entity): DoubleArray {
        val dx = entity.location.x - eye.x
        val dy = entity.location.y + entity.height / 2.0 - eye.y
        val dz = entity.location.z - eye.z
        val length = Math.sqrt(dx * dx + dy * dy + dz * dz)
        return doubleArrayOf(dx / length, dy / length, dz / length)
    }

    /**
     * 记录 open/candidate/close 调用的表现后端替身。
     */
    private class RecordingPresentation : PickPresentation {

        /** open 调用次数。 */
        var opened: Int = 0

        /** close 调用次数。 */
        var closed: Int = 0

        /** 历次候选变更记录的实体 UUID。 */
        val candidates: MutableList<UUID?> = ArrayList()

        override fun open(context: PickContext) {
            opened += 1
        }

        override fun onCandidateChanged(context: PickContext, candidate: Entity?) {
            val id = if (candidate != null) {
                candidate.uniqueId
            } else {
                null
            }
            candidates.add(id)
        }

        override fun close(context: PickContext, reason: PickCloseReason) {
            closed += 1
        }
    }
}
