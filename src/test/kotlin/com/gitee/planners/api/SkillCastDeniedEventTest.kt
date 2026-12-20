package com.gitee.planners.api

import com.gitee.planners.api.event.player.PlayerSkillCastEvent
import com.gitee.planners.api.pick.PickDefinition
import com.gitee.planners.api.pick.PickEntityResult
import com.gitee.planners.api.pick.PickFailureReason
import com.gitee.planners.core.config.ImmutableSkill
import com.gitee.planners.core.player.PlayerSkill
import com.gitee.planners.core.skill.ExecutableResult
import com.gitee.planners.core.skill.condition.CastCostReservation
import com.gitee.planners.core.skill.condition.SkillCastCondition
import com.gitee.planners.core.skill.condition.SkillCastConditionConfig
import com.gitee.planners.core.skill.condition.SkillCastConditionRegistry
import com.gitee.planners.core.skill.context.SkillExecutionContext
import com.gitee.planners.core.skill.pick.PickSessionManager
import com.gitee.planners.core.skill.precondition.CastPreCondition
import com.gitee.planners.core.skill.precondition.CastPreConditionResult
import com.gitee.planners.core.skill.timing.SkillTimingSnapshot
import org.bukkit.entity.Entity
import org.bukkit.entity.Player
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockbukkit.mockbukkit.MockBukkit
import org.mockbukkit.mockbukkit.ServerMock
import org.mockito.Mockito
import taboolib.platform.type.BukkitProxyEvent
import java.util.UUID

/**
 * 验证统一技能释放失败事件 [PlayerSkillCastEvent.Denied] 在自定义条件校验/扣费、
 * 外部 Hook 取消（含 FightCore 播放拒绝）与指向失败路径下的单次派发与字段契约。
 */
class SkillCastDeniedEventTest {

    private val events = ArrayList<BukkitProxyEvent>()
    private var server: ServerMock? = null

    /**
     * 启动 MockBukkit 并接管事件派发器。
     */
    @BeforeEach
    fun setUp() {
        server = MockBukkit.mock()
        PlayerSkillCastEvent.emitter = { event -> events.add(event) }
    }

    /**
     * 恢复事件派发器并清理注册的测试条件与 Hook。
     */
    @AfterEach
    fun tearDown() {
        PlayerSkillCastEvent.emitter = { event -> event.call() }
        removeRegisteredCondition(GAUGE_CONDITION_ID)
        removeRegisteredCondition(COMMIT_FAIL_CONDITION_ID)
        clearHooks()
        MockBukkit.unmock()
        server = null
    }

    /**
     * 外部 Hook（如 FightCore 播放拒绝）调用 `context.cancel(reason)` 时，
     * 必须通过 `onCancel` 回调准确派发一次 [PlayerSkillCastEvent.Denied] 并携带 `castAttemptId`、`sourceKey` 与原因键。
     */
    @Test
    fun hookCancelEmitsDeniedWithReasonAndSourceKeyOnce() {
        val player = player()
        val skill = skill(emptyList())
        val attemptId = UUID.randomUUID()
        val captured = ArrayList<Pair<String, String?>>()
        val context = SkillInputExec.Context(
            player = player,
            skill = skill,
            pick = null,
            continuation = { ExecutableResult.successful() },
            castAttemptId = attemptId,
            sourceKey = "keyboard.f",
            onCancel = { reason, raw -> captured.add(reason to raw) },
        )

        context.cancel("playback:client-rejected", "受控中无法释放")

        assertEquals(attemptId, context.castAttemptId)
        assertEquals("keyboard.f", context.sourceKey)
        assertEquals(listOf("playback:client-rejected" to "受控中无法释放"), captured)
        assertThrows(IllegalStateException::class.java) {
            context.cancel("duplicate")
        }
    }

    /**
     * 无参 `context.cancel()` 保持兼容，回退为 `hook-cancelled` 原因键。
     */
    @Test
    fun noArgHookCancelFallsBackToDefaultReason() {
        val captured = ArrayList<String>()
        val context = SkillInputExec.Context(
            player = player(),
            skill = skill(emptyList()),
            pick = null,
            continuation = { ExecutableResult.successful() },
            castAttemptId = UUID.randomUUID(),
            sourceKey = "keyboard.q",
            onCancel = { reason, _ -> captured.add(reason) },
        )

        context.cancel()

        assertEquals(listOf("hook-cancelled"), captured)
    }

    /**
     * 完整经过 `PlannersAPI.continueAfterPick` -> `executeInputHook` 时，
     * Hook 取消会派发一次 [PlayerSkillCastEvent.Denied]；而 Hook 恢复后最终条件失败时由 Planners 派发一次 [PlayerSkillCastEvent.Denied]。
     */
    @Test
    fun continueAfterPickHookCancelAndResumeFailureEmitSingleDeniedEach() {
        val target = Mockito.mock(Entity::class.java)
        val pick = PickEntityResult(target)
        val player = player()
        val skill = skill(emptyList())

        PlannersAPI.registerSkillInputExecHook(object : SkillInputExecHook {
            override fun intercept(ctx: SkillInputExec.Context) {
                ctx.cancel("playback:request-failed")
            }
        })

        val execution1 = execution(skill.immutable)
        val result1 = PlannersAPI.continueAfterPick(player, skill, execution1, emptyList(), pick)
        assertTrue(result1 is ExecutableResult.Intercepted)
        assertEquals(1, events.size)
        val denied1 = events[0] as PlayerSkillCastEvent.Denied
        assertEquals("playback:request-failed", denied1.reason)
        assertEquals(skill.id, denied1.skill.id)

        // 改为 Hook 恢复执行，但在最终扣费校验阶段被释放前条件拒绝。
        events.clear()
        clearHooks()
        var failCheck = false
        val condition = object : CastPreCondition {
            override val key = "cooldown"
            override val priority = 10
            override fun verify(
                player: Player,
                skill: PlayerSkill,
                context: SkillExecutionContext,
            ): CastPreConditionResult {
                if (failCheck) {
                    return CastPreConditionResult.Failure(this, emptyMap())
                }
                return CastPreConditionResult.Success
            }

            override fun consume(player: Player, skill: PlayerSkill, context: SkillExecutionContext) {
            }

            override fun hint(player: Player, failure: CastPreConditionResult.Failure): String {
                return "技能冷却中"
            }
        }
        PlannersAPI.registerSkillInputExecHook(object : SkillInputExecHook {
            override fun intercept(ctx: SkillInputExec.Context) {
                failCheck = true
                val resumed = ctx.resume()
                assertFalse(resumed.success)
            }
        })

        val execution2 = execution(skill.immutable)
        PlannersAPI.continueAfterPick(player, skill, execution2, listOf(condition), pick)
        val deniedEvents = events.filterIsInstance<PlayerSkillCastEvent.Denied>()
        assertEquals(1, deniedEvents.size)
        assertEquals("cooldown", deniedEvents[0].reason)
        assertEquals("技能冷却中", deniedEvents[0].rawMessage)
    }

    /**
     * `SkillCastConditionRegistry.consume` 在提交阶段抛出异常时，必须回滚之前已预留的条件并触发失败回调。
     */
    @Test
    fun consumeFailureRollsBackAndReportsConditionId() {
        var rolledBack = false
        SkillCastConditionRegistry.register(
            GAUGE_CONDITION_ID,
            object : SkillCastCondition {
                override fun verify(
                    player: Player,
                    skill: PlayerSkill,
                    execution: SkillExecutionContext,
                    props: Map<String, Any>,
                ): String? {
                    return null
                }

                override fun prepareConsume(
                    player: Player,
                    skill: PlayerSkill,
                    execution: SkillExecutionContext,
                    props: Map<String, Any>,
                ): CastCostReservation {
                    return object : CastCostReservation {
                        override fun commit() {
                        }

                        override fun rollback() {
                            rolledBack = true
                        }
                    }
                }
            },
        )
        SkillCastConditionRegistry.register(
            COMMIT_FAIL_CONDITION_ID,
            object : SkillCastCondition {
                override fun verify(
                    player: Player,
                    skill: PlayerSkill,
                    execution: SkillExecutionContext,
                    props: Map<String, Any>,
                ): String? {
                    return null
                }

                override fun prepareConsume(
                    player: Player,
                    skill: PlayerSkill,
                    execution: SkillExecutionContext,
                    props: Map<String, Any>,
                ): CastCostReservation {
                    return object : CastCostReservation {
                        override fun commit() {
                            throw IllegalStateException("余额不足")
                        }

                        override fun rollback() {
                        }
                    }
                }
            },
        )

        val player = player()
        val configs = listOf(
            SkillCastConditionConfig(GAUGE_CONDITION_ID, emptyMap()),
            SkillCastConditionConfig(COMMIT_FAIL_CONDITION_ID, emptyMap()),
        )
        val skill = skill(configs)
        val execution = execution(skill.immutable)
        val failedRecords = ArrayList<Pair<String, String?>>()

        assertThrows(IllegalStateException::class.java) {
            SkillCastConditionRegistry.consume(player, skill, execution, configs) { id, message ->
                failedRecords.add(id to message)
            }
        }
        assertTrue(rolledBack)
        assertEquals(listOf(COMMIT_FAIL_CONDITION_ID to "余额不足"), failedRecords)
    }

    /**
     * 指向会话缺失表现后端时，`PickSessionManager.start` 同时派发 `PickFailed` 并调用 `onFailed` 回调一次。
     */
    @Test
    fun pickMissingPresentationInvokesFailureCallbackOnce() {
        val player = player()
        val definition = object : PickDefinition {
            override val type = "fc.position"
            override val maxDurationTicks = 200
            override fun fields(): Map<String, Any?> {
                return emptyMap()
            }
        }
        val immutable = Mockito.mock(ImmutableSkill::class.java)
        Mockito.`when`(immutable.pick).thenReturn(definition)
        Mockito.`when`(immutable.id).thenReturn("sage_glyph")
        val skill = Mockito.mock(PlayerSkill::class.java)
        Mockito.`when`(skill.immutable).thenReturn(immutable)
        Mockito.`when`(skill.id).thenReturn("sage_glyph")

        val reasons = ArrayList<PickFailureReason>()
        val started = PickSessionManager.start(
            player = player,
            skill = skill,
            sourceKey = "keyboard.g",
            execution = null,
            onFailed = { reason -> reasons.add(reason) },
        ) {
            ExecutableResult.cancelledWithEvent()
        }

        assertFalse(started)
        assertEquals(listOf(PickFailureReason.NO_PRESENTATION), reasons)
        assertEquals(1, events.size)
        assertTrue(events[0] is PlayerSkillCastEvent.PickFailed)
    }

    private fun player(): Player {
        val player = Mockito.mock(Player::class.java)
        Mockito.`when`(player.uniqueId).thenReturn(UUID.randomUUID())
        Mockito.`when`(player.name).thenReturn("caster")
        Mockito.`when`(player.isOnline).thenReturn(true)
        Mockito.`when`(player.isDead).thenReturn(false)
        return player
    }

    private fun skill(conditions: List<SkillCastConditionConfig>): PlayerSkill {
        val immutable = Mockito.mock(ImmutableSkill::class.java)
        Mockito.`when`(immutable.id).thenReturn("warrior_skill_1")
        Mockito.`when`(immutable.name).thenReturn("肩撞")
        Mockito.`when`(immutable.castConditions).thenReturn(conditions)
        val skill = Mockito.mock(PlayerSkill::class.java)
        Mockito.`when`(skill.id).thenReturn("warrior_skill_1")
        Mockito.`when`(skill.level).thenReturn(1)
        Mockito.`when`(skill.immutable).thenReturn(immutable)
        return skill
    }

    private fun execution(immutable: ImmutableSkill): SkillExecutionContext {
        val execution = SkillExecutionContext.create(Any(), 1, immutable)
        execution.timing = SkillTimingSnapshot(cooldownTicks = null, castTimeTicks = 0)
        return execution
    }

    @Suppress("UNCHECKED_CAST")
    private fun removeRegisteredCondition(id: String) {
        val field = SkillCastConditionRegistry::class.java.getDeclaredField("conditions")
        field.isAccessible = true
        val map = field.get(SkillCastConditionRegistry) as MutableMap<String, Any>
        map.remove(id)
    }

    @Suppress("UNCHECKED_CAST")
    private fun clearHooks() {
        val field = PlannersAPI::class.java.getDeclaredField("skillInputExecHooks")
        field.isAccessible = true
        val hooks = field.get(PlannersAPI) as MutableList<SkillInputExecHook>
        hooks.clear()
    }

    companion object {
        private const val GAUGE_CONDITION_ID = "test_denied_gauge"
        private const val COMMIT_FAIL_CONDITION_ID = "test_denied_commit_fail"
    }
}
