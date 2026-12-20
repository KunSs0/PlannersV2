package com.gitee.planners.api

import com.gitee.planners.api.event.player.PlayerSkillCastEvent
import com.gitee.planners.api.pick.PickEntityResult
import com.gitee.planners.api.pick.PickResult
import com.gitee.planners.core.config.ImmutableSkill
import com.gitee.planners.core.player.PlayerSkill
import com.gitee.planners.core.skill.ExecutableResult
import com.gitee.planners.core.skill.condition.CastCostReservation
import com.gitee.planners.core.skill.condition.SkillCastCondition
import com.gitee.planners.core.skill.condition.SkillCastConditionConfig
import com.gitee.planners.core.skill.condition.SkillCastConditionRegistry
import com.gitee.planners.core.skill.context.SkillExecutionContext
import com.gitee.planners.core.skill.precondition.CastPreCondition
import com.gitee.planners.core.skill.precondition.CastPreConditionResult
import com.gitee.planners.core.skill.timing.SkillTimingSnapshot
import org.bukkit.entity.Entity
import org.bukkit.entity.Player
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockbukkit.mockbukkit.MockBukkit
import org.mockbukkit.mockbukkit.ServerMock
import org.mockito.Mockito
import taboolib.platform.type.BukkitProxyEvent
import java.util.UUID

/**
 * 验证指向确认后必须在进入 Pre 事件、读条与动作 Hook 前完成条件复核。
 */
class ContinueAfterPickConditionTest {

    private val events = ArrayList<BukkitProxyEvent>()

    private var server: ServerMock? = null

    /**
     * 启动 MockBukkit 并接管失败事件派发器。
     */
    @BeforeEach
    fun setUp() {
        server = MockBukkit.mock()
        PlayerSkillCastEvent.emitter = { event -> events.add(event) }
    }

    /**
     * 恢复事件派发器并清理本次注册的测试条件与 Hook。
     */
    @AfterEach
    fun tearDown() {
        PlayerSkillCastEvent.emitter = { event -> event.call() }
        removeRegisteredCondition(TEST_CONDITION_ID)
        clearHooks()
        MockBukkit.unmock()
        server = null
    }

    /**
     * 指向确认后 `castConditions` 拒绝时，必须先写入 pick 再校验，且不得进入动作 Hook 或扣费。
     */
    @Test
    fun rejectsWhenPostPickCastConditionFailsBeforeHook() {
        val target = Mockito.mock(Entity::class.java)
        val pick = PickEntityResult(target)
        var seenContextPick: PickResult? = null
        var seenVariablePick: Any? = null
        var hookInvoked = false
        var preConditionConsumed = false

        SkillCastConditionRegistry.register(
            TEST_CONDITION_ID,
            object : SkillCastCondition {
                override fun verify(
                    player: Player,
                    skill: PlayerSkill,
                    execution: SkillExecutionContext,
                    props: Map<String, Any>,
                ): String? {
                    seenContextPick = execution.context.pick
                    seenVariablePick = execution.getVariable("pick")
                    return "目标身上没有可驱散的效果"
                }

                override fun prepareConsume(
                    player: Player,
                    skill: PlayerSkill,
                    execution: SkillExecutionContext,
                    props: Map<String, Any>,
                ): CastCostReservation? {
                    return null
                }
            },
        )
        PlannersAPI.registerSkillInputExecHook(object : SkillInputExecHook {
            override fun intercept(ctx: SkillInputExec.Context) {
                hookInvoked = true
                ctx.resume()
            }
        })

        val player = player()
        val skill = skill(listOf(SkillCastConditionConfig(TEST_CONDITION_ID, emptyMap())))
        val execution = execution(skill.immutable)
        val preCondition = recordingPreCondition(
            fail = false,
            onConsume = { preConditionConsumed = true },
        )

        val result = PlannersAPI.continueAfterPick(player, skill, execution, listOf(preCondition), pick)

        assertFalse(result.success)
        assertTrue(result is ExecutableResult.CancelledWithEvent)
        assertSame(pick, seenContextPick)
        assertSame(pick, seenVariablePick)
        assertFalse(hookInvoked)
        assertFalse(preConditionConsumed)
        Mockito.verify(player).sendMessage("目标身上没有可驱散的效果")
        assertEquals(1, events.size)
        val denied = events[0] as PlayerSkillCastEvent.Denied
        assertEquals(TEST_CONDITION_ID, denied.reason)
        assertEquals("目标身上没有可驱散的效果", denied.rawMessage)
    }

    /**
     * 指向确认后释放前条件（如法力、状态）失效时，同样在进入动作 Hook 前拒绝并上报失败事件。
     */
    @Test
    fun rejectsWhenPreConditionFailsAfterPickBeforeHook() {
        val target = Mockito.mock(Entity::class.java)
        val pick = PickEntityResult(target)
        var hookInvoked = false
        var preConditionConsumed = false

        PlannersAPI.registerSkillInputExecHook(object : SkillInputExecHook {
            override fun intercept(ctx: SkillInputExec.Context) {
                hookInvoked = true
                ctx.resume()
            }
        })

        val player = player()
        val skill = skill(emptyList())
        val execution = execution(skill.immutable)
        val preCondition = recordingPreCondition(
            fail = true,
            onConsume = { preConditionConsumed = true },
        )

        val result = PlannersAPI.continueAfterPick(player, skill, execution, listOf(preCondition), pick)

        assertFalse(result.success)
        assertTrue(result is ExecutableResult.PreConditionFailed)
        assertSame(pick, execution.context.pick)
        assertSame(pick, execution.getVariable("pick"))
        assertFalse(hookInvoked)
        assertFalse(preConditionConsumed)
        assertEquals(2, events.size)
        assertTrue(events[0] is PlayerSkillCastEvent.PreConditionFailed)
        val denied = events[1] as PlayerSkillCastEvent.Denied
        assertEquals("test-precondition", denied.reason)
        assertEquals("资源不足", denied.rawMessage)
        Mockito.verify(player).sendMessage("§c资源不足")
    }

    /**
     * 构造在线施法者替身。
     *
     * @return 玩家替身。
     */
    private fun player(): Player {
        val player = Mockito.mock(Player::class.java)
        Mockito.`when`(player.uniqueId).thenReturn(UUID.randomUUID())
        Mockito.`when`(player.name).thenReturn("sage")
        Mockito.`when`(player.isOnline).thenReturn(true)
        return player
    }

    /**
     * 构造携带指定释放条件的技能替身。
     *
     * @param conditions 技能释放条件配置。
     * @return 玩家技能替身。
     */
    private fun skill(conditions: List<SkillCastConditionConfig>): PlayerSkill {
        val immutable = Mockito.mock(ImmutableSkill::class.java)
        Mockito.`when`(immutable.id).thenReturn("sage_prayer_purifying_prayer")
        Mockito.`when`(immutable.castConditions).thenReturn(conditions)
        val skill = Mockito.mock(PlayerSkill::class.java)
        Mockito.`when`(skill.id).thenReturn("sage_prayer_purifying_prayer")
        Mockito.`when`(skill.immutable).thenReturn(immutable)
        return skill
    }

    /**
     * 构造已准备时间快照的执行上下文。
     *
     * @param immutable 不可变技能定义。
     * @return 执行上下文。
     */
    private fun execution(immutable: ImmutableSkill): SkillExecutionContext {
        val execution = SkillExecutionContext.create(Any(), 1, immutable)
        execution.timing = SkillTimingSnapshot(cooldownTicks = null, castTimeTicks = 0)
        return execution
    }

    /**
     * 构造可配置成功或失败的释放前条件。
     *
     * @param fail 是否返回失败。
     * @param onConsume 消耗阶段触发的记录回调。
     * @return 释放前条件实现。
     */
    private fun recordingPreCondition(fail: Boolean, onConsume: () -> Unit): CastPreCondition {
        return object : CastPreCondition {
            override val key: String = "test-precondition"

            override val priority: Int = 100

            override fun verify(
                player: Player,
                skill: PlayerSkill,
                execution: SkillExecutionContext,
            ): CastPreConditionResult {
                if (fail) {
                    return CastPreConditionResult.Failure(this)
                }
                return CastPreConditionResult.Success
            }

            override fun consume(player: Player, skill: PlayerSkill, execution: SkillExecutionContext) {
                onConsume()
            }

            override fun hint(player: Player, failure: CastPreConditionResult.Failure): String {
                return "资源不足"
            }
        }
    }

    /**
     * 从注册表清理测试专用释放条件，防止污染其他测试用例。
     *
     * @param id 测试条件标识。
     */
    private fun removeRegisteredCondition(id: String) {
        val field = SkillCastConditionRegistry::class.java.getDeclaredField("conditions")
        field.isAccessible = true
        val map = field.get(SkillCastConditionRegistry) as MutableMap<*, *>
        map.remove(id)
    }

    /**
     * 清空本次测试注册到 PlannersAPI 的输入 Hook。
     */
    private fun clearHooks() {
        val field = PlannersAPI::class.java.getDeclaredField("skillInputExecHooks")
        field.isAccessible = true
        val list = field.get(PlannersAPI) as MutableList<*>
        list.clear()
    }

    companion object {
        private const val TEST_CONDITION_ID = "test_post_pick_dispellable"
    }
}
