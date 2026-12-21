package com.gitee.planners.module.compat.faction

import org.bukkit.World
import org.bukkit.entity.LivingEntity
import org.bukkit.entity.Player
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import java.util.UUID

/**
 * 验证 [EntityFriendlyPolicy] 多提供者注册、并存判定与 [WorldPvpFriendlyPolicy] 语义。
 */
class EntityFriendlyPolicyTest {

    /** 恢复前的默认主线程检查器。 */
    private lateinit var defaultPrimaryThreadChecker: () -> Boolean

    /** 每个用例前清空已注册提供者并放开主线程检查。 */
    @BeforeEach
    fun setUp() {
        defaultPrimaryThreadChecker = EntityFriendlyPolicy.primaryThreadChecker
        EntityFriendlyPolicy.primaryThreadChecker = { true }
        EntityFriendlyPolicy.clearForTest()
    }

    /** 每个用例结束后恢复状态，避免污染其他测试。 */
    @AfterEach
    fun tearDown() {
        EntityFriendlyPolicy.clearForTest()
        EntityFriendlyPolicy.primaryThreadChecker = defaultPrimaryThreadChecker
    }

    /**
     * 即使未注册任何提供者，实体自身始终通过基线规则判为友方。
     */
    @Test
    fun selfIsAlwaysFriendlyByBaseline() {
        val player = playerInWorld(null)
        assertTrue(EntityFriendlyPolicy.isFriendly(player, player))
        assertFalse(EntityFriendlyPolicy.isFriendly(player, playerInWorld(null)))
    }

    /**
     * 世界关闭 PvP 时 [WorldPvpFriendlyPolicy] 将玩家对判为友方；开启 PvP 或面对怪物时返回 false。
     */
    @Test
    fun worldPvpPolicyDistinguishesPvpFlagAndMobs() {
        val pveWorld = worldWithPvp(false)
        val pvpWorld = worldWithPvp(true)
        val pveA = playerInWorld(pveWorld)
        val pveB = playerInWorld(pveWorld)
        val pvpA = playerInWorld(pvpWorld)
        val pvpB = playerInWorld(pvpWorld)
        val mob = mobEntity()

        assertTrue(WorldPvpFriendlyPolicy.isFriendly(pveA, pveB))
        assertFalse(WorldPvpFriendlyPolicy.isFriendly(pvpA, pvpB))
        assertFalse(WorldPvpFriendlyPolicy.isFriendly(pveA, mob))
        assertFalse(WorldPvpFriendlyPolicy.isFriendly(mob, pveA))
    }

    /**
     * 多个策略提供者可同时注册并按 OR 组合生效，注销其中一个不影响其余提供者。
     */
    @Test
    fun multipleProvidersCoexistAndUnregisterIndependently() {
        val pvpWorld = worldWithPvp(true)
        val pveWorld = worldWithPvp(false)
        val teammateA = playerInWorld(pvpWorld)
        val teammateB = playerInWorld(pvpWorld)
        val strangerInPveA = playerInWorld(pveWorld)
        val strangerInPveB = playerInWorld(pveWorld)
        val teamPolicy = PairFriendlyPolicy(teammateA.uniqueId, teammateB.uniqueId)

        EntityFriendlyPolicy.register(WorldPvpFriendlyPolicy)
        EntityFriendlyPolicy.register(teamPolicy)
        // 同一实例重复注册保持幂等，不重复追加。
        EntityFriendlyPolicy.register(teamPolicy)

        assertEquals(2, EntityFriendlyPolicy.providers().size)
        assertTrue(EntityFriendlyPolicy.isFriendly(teammateA, teammateB))
        assertTrue(EntityFriendlyPolicy.isFriendly(strangerInPveA, strangerInPveB))

        EntityFriendlyPolicy.unregister(WorldPvpFriendlyPolicy)

        assertEquals(1, EntityFriendlyPolicy.providers().size)
        assertTrue(EntityFriendlyPolicy.isFriendly(teammateA, teammateB))
        assertFalse(EntityFriendlyPolicy.isFriendly(strangerInPveA, strangerInPveB))
    }

    /** 构造指定 PvP 开关的世界替身。 */
    private fun worldWithPvp(pvp: Boolean): World {
        val world = Mockito.mock(World::class.java)
        Mockito.`when`(world.pvp).thenReturn(pvp)
        return world
    }

    /** 构造位于指定世界的玩家替身。 */
    private fun playerInWorld(world: World?): Player {
        val player = Mockito.mock(Player::class.java)
        Mockito.`when`(player.uniqueId).thenReturn(UUID.randomUUID())
        Mockito.`when`(player.world).thenReturn(world)
        return player
    }

    /** 构造非玩家生物替身。 */
    private fun mobEntity(): LivingEntity {
        val mob = Mockito.mock(LivingEntity::class.java)
        Mockito.`when`(mob.uniqueId).thenReturn(UUID.randomUUID())
        return mob
    }

    /**
     * 仅将指定一对实体判为友方的测试提供者。
     *
     * @property first 第一个实体 UUID。
     * @property second 第二个实体 UUID。
     */
    private class PairFriendlyPolicy(
        private val first: UUID,
        private val second: UUID,
    ) : EntityFriendlyPolicy {

        override fun checkEnable(): Boolean {
            return true
        }

        override fun isFriendly(source: LivingEntity, target: LivingEntity): Boolean {
            val forward = source.uniqueId == first && target.uniqueId == second
            val backward = source.uniqueId == second && target.uniqueId == first
            return forward || backward
        }
    }
}
