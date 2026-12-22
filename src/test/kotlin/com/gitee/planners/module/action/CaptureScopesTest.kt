package com.gitee.planners.module.action

import com.gitee.planners.module.action.query.QueryRef
import com.gitee.planners.module.action.query.QueryScope
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.entity.LivingEntity
import org.bukkit.entity.Player
import org.bukkit.util.BoundingBox
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers
import org.mockito.Mockito
import taboolib.module.configuration.Configuration
import java.util.UUID

/**
 * 验证 `CaptureScopes` 与 `finder.capture.start` 回调作用域完整透传职业与变量读取器。
 */
class CaptureScopesTest {

    /** 回调采样记录。 */
    private val records = LinkedHashMap<String, CallbackSnapshot>()

    /** 假调度器。 */
    private lateinit var dispatcher: FakeDispatcher

    /** 默认捕捉者有效性校验。 */
    private lateinit var defaultOwnerValid: (UUID) -> Boolean

    /** 每个用例前重置注册表与调度器。 */
    @BeforeEach
    fun setUp() {
        defaultOwnerValid = CaptureRegistry.ownerValid
        CaptureRegistry.ownerValid = { true }
        CaptureRegistry.clear()
        ActionRegistry.resetToBuiltins()
        ActionRegistry.register(InspectMultiplierAction(records))
        dispatcher = FakeDispatcher()
        ActionScheduler.install(dispatcher)
        records.clear()
    }

    /** 每个用例后清理注册表与调度器。 */
    @AfterEach
    fun tearDown() {
        ActionScheduler.uninstall()
        CaptureRegistry.clear()
        CaptureRegistry.ownerValid = defaultOwnerValid
        ActionRegistry.resetToBuiltins()
    }

    /**
     * `CaptureScopes.tick`、`hit`、`end` 应透传职业对象、全部变量读取器与区域上下文，
     * 同时按次隔离 `onceKeys`、`targetCache` 与 `finderCache`。
     */
    @Test
    fun captureScopesPreserveJobAndVariableReadersAcrossTickHitAndEnd() {
        val world = Mockito.mock(World::class.java)
        val anchor = Location(world, 4.0, 64.0, 8.0)
        val caster = mockPlayer(world, anchor)
        val hitTarget = mockLivingEntity(world, Location(world, 5.0, 64.0, 8.0))
        val fakeJob = Any()
        val fakeSkill = Any()
        val fakeProfile = Any()
        val area = AreaInstance(
            UUID.randomUUID(),
            "shadow-zone",
            caster.uniqueId,
            3.0,
            2.0,
            anchor,
            null,
            System.currentTimeMillis() + 10_000L,
        )
        val parentScope = QueryScope(
            sender = caster,
            caster = caster,
            skill = fakeSkill,
            job = fakeJob,
            profile = fakeProfile,
            variables = mapOf("skillMultiplier" to 2.5),
            skillFieldReader = { _, field ->
                if (field == "id") {
                    "assassin_night_line_dash"
                } else {
                    null
                }
            },
            skillVariableReader = { key ->
                if (key == "lazyBonus") {
                    0.4
                } else {
                    null
                }
            },
            jobFieldReader = { _, field ->
                if (field == "id") {
                    "assassin"
                } else {
                    null
                }
            },
            jobVariableReader = { key ->
                if (key == "main_scale") {
                    1.24
                } else {
                    null
                }
            },
            label = "skill:assassin_night_line_dash",
            area = area,
        )
        parentScope.onceKeys.add("parent-once")
        val session = CaptureSession(
            instance = UUID.randomUUID(),
            id = "dash",
            ownerId = caster.uniqueId,
            dimensions = doubleArrayOf(2.0, 2.0, 2.0),
            limit = 0,
            ticks = 4,
            period = 1,
            expiresAt = System.currentTimeMillis() + 10_000L,
        )

        val tickScope = CaptureScopes.tick(parentScope, session, anchor)
        val hitScope = CaptureScopes.hit(parentScope, session, hitTarget)
        val endScope = CaptureScopes.end(parentScope, session, anchor)

        val scopes = listOf(
            Triple(tickScope, anchor, "skill:assassin_night_line_dash:capture:dash:tick"),
            Triple(hitScope, hitTarget, "skill:assassin_night_line_dash:capture:dash:hit"),
            Triple(endScope, anchor, "skill:assassin_night_line_dash:capture:dash:end"),
        )
        val multiplierRef = QueryRef.parse("<skill.var.skillMultiplier * job.var.main_scale>", "test.multiplier")
        val lazySkillRef = QueryRef.parse("<skill.var.lazyBonus>", "test.lazyBonus")
        val jobIdRef = QueryRef.parse("<job.id>", "test.jobId")

        for (entry in scopes) {
            val child = entry.first
            assertSame(caster, child.sender)
            assertSame(caster, child.caster)
            assertSame(entry.second, child.target)
            assertSame(fakeSkill, child.skill)
            assertSame(fakeJob, child.job)
            assertSame(fakeProfile, child.profile)
            assertSame(area, child.area)
            assertEquals(entry.third, child.label)
            assertEquals(3.1, multiplierRef.resolveDouble(child), 1.0E-9)
            assertEquals(0.4, lazySkillRef.resolveDouble(child), 1.0E-9)
            assertEquals("assassin", jobIdRef.resolveText(child))
            assertNotSame(parentScope.onceKeys, child.onceKeys)
            assertEquals(0, child.onceKeys.size)
            assertNotSame(parentScope.targetCache, child.targetCache)
            assertNotSame(parentScope.finderCache, child.finderCache)
        }
    }

    /**
     * `finder.capture.start` 触发 `on.tick`、`on.hit`、`on.end` 回调流时，
     * 均应正常求值 `<skill.var.skillMultiplier * job.var.main_scale>`、`skill.var.*` 与 `job.id`。
     */
    @Test
    fun captureStartCallbacksResolveJobAndSkillVariables() {
        val world = Mockito.mock(World::class.java)
        val startPoint = Location(world, 0.0, 64.0, 0.0, 0.0F, 0.0F)
        val caster = mockPlayer(world, startPoint)
        val victim = mockLivingEntity(world, Location(world, 0.5, 64.0, 0.5))
        Mockito.`when`(world.getNearbyEntities(ArgumentMatchers.any(BoundingBox::class.java)))
            .thenReturn(listOf(caster, victim))

        val parsed = parseSpec(
            """
            action:
              fire:
                - 'finder.capture.start{id="dash"; dimensions="2.0,2.0,2.0"; ticks=1; on.tick="onTick"; on.hit="onHit"; on.end="dashSettle"}'
              onTick:
                - 'inspect-multiplier{phase="tick"; multiplier=<skill.var.skillMultiplier * job.var.main_scale>; lazy=<skill.var.lazyBonus>; job=<job.id>}'
              onHit:
                - 'inspect-multiplier{phase="hit"; multiplier=<skill.var.skillMultiplier * job.var.main_scale>; lazy=<skill.var.lazyBonus>; job=<job.id>}'
              dashSettle:
                - 'inspect-multiplier{phase="end"; multiplier=<skill.var.skillMultiplier * job.var.main_scale>; lazy=<skill.var.lazyBonus>; job=<job.id>}'
            """.trimIndent(),
        )

        val fakeJob = Any()
        val scope = QueryScope(
            sender = caster,
            caster = caster,
            job = fakeJob,
            variables = mapOf("skillMultiplier" to 2.5),
            skillVariableReader = { key ->
                if (key == "lazyBonus") {
                    0.4
                } else {
                    null
                }
            },
            jobFieldReader = { _, field ->
                if (field == "id") {
                    "assassin"
                } else {
                    null
                }
            },
            jobVariableReader = { key ->
                if (key == "main_scale") {
                    1.24
                } else {
                    null
                }
            },
            label = "skill:assassin_night_line_dash",
        )

        ActionRunner.run(parsed, "fire", scope)
        assertEquals(1, dispatcher.tasks.size)

        dispatcher.tasks[0].runnable.run()

        assertEquals(setOf("tick", "hit", "end"), records.keys)
        for (phase in listOf("tick", "hit", "end")) {
            val snapshot = records[phase]
            if (snapshot == null) {
                throw IllegalStateException("missing callback snapshot for phase: $phase")
            }
            assertEquals(3.1, snapshot.multiplier, 1.0E-9)
            assertEquals(0.4, snapshot.lazy, 1.0E-9)
            assertEquals("assassin", snapshot.jobId)
        }
    }

    /** 解析测试动作配置。 */
    private fun parseSpec(yaml: String): ActionSpec {
        val configuration = Configuration.loadFromString(yaml)
        val parsed = ActionParser.parse("assassin_night_line_dash", configuration.getConfigurationSection("action"), "action")
        if (parsed == null) {
            throw IllegalStateException("action spec must not be null")
        }
        return parsed
    }

    /** 构造玩家替身。 */
    private fun mockPlayer(world: World, location: Location): Player {
        val player = Mockito.mock(Player::class.java)
        Mockito.`when`(player.uniqueId).thenReturn(UUID.randomUUID())
        Mockito.`when`(player.location).thenReturn(location)
        Mockito.`when`(player.world).thenReturn(world)
        Mockito.`when`(player.isOnline).thenReturn(true)
        Mockito.`when`(player.isValid).thenReturn(true)
        Mockito.`when`(player.isDead).thenReturn(false)
        Mockito.`when`(player.boundingBox).thenReturn(
            BoundingBox.of(location, 0.3, 0.9, 0.3),
        )
        return player
    }

    /** 构造生物目标替身。 */
    private fun mockLivingEntity(world: World, location: Location): LivingEntity {
        val entity = Mockito.mock(LivingEntity::class.java)
        Mockito.`when`(entity.uniqueId).thenReturn(UUID.randomUUID())
        Mockito.`when`(entity.location).thenReturn(location)
        Mockito.`when`(entity.world).thenReturn(world)
        Mockito.`when`(entity.isValid).thenReturn(true)
        Mockito.`when`(entity.isDead).thenReturn(false)
        Mockito.`when`(entity.boundingBox).thenReturn(
            BoundingBox.of(location, 0.4, 0.9, 0.4),
        )
        return entity
    }

    /**
     * 回调阶段求值快照。
     *
     * @property multiplier 乘区求值结果。
     * @property lazy 技能惰性变量求值结果。
     * @property jobId 职业标识求值结果。
     */
    private class CallbackSnapshot(
        val multiplier: Double,
        val lazy: Double,
        val jobId: String,
    )

    /**
     * 记录回调内表达式求值结果的测试动作。
     *
     * @property records 阶段到快照的映射。
     */
    private class InspectMultiplierAction(
        private val records: MutableMap<String, CallbackSnapshot>,
    ) : Action {

        override val id = "inspect-multiplier"

        override val aliases = listOf("inspect-multiplier")

        override val acceptsEmptyTargets = true

        override fun validate(arguments: ActionArguments) {
            arguments.require("phase", "multiplier", "lazy", "job")
            arguments.rejectUnknown("phase", "multiplier", "lazy", "job")
        }

        override fun execute(scope: QueryScope, arguments: ActionArguments, targets: List<ActionTarget>) {
            val phase = arguments.requireText(scope, "phase")
            val multiplier = arguments.requireNumber(scope, "multiplier")
            val lazy = arguments.requireNumber(scope, "lazy")
            val jobId = arguments.requireText(scope, "job")
            records[phase] = CallbackSnapshot(multiplier, lazy, jobId)
        }
    }

    /** 记录安排请求的假调度器。 */
    private class FakeDispatcher : ActionScheduler.Dispatcher {

        val tasks = ArrayList<FakeTask>()

        override fun schedule(delayTicks: Long, periodTicks: Long, task: Runnable): ActionTask {
            val created = FakeTask(task, delayTicks, periodTicks)
            tasks.add(created)
            return created
        }
    }

    /**
     * 可手动触发的假任务。
     *
     * @property runnable 任务体。
     * @property delayTicks 首次延迟。
     * @property periodTicks 重复周期。
     */
    private class FakeTask(
        val runnable: Runnable,
        val delayTicks: Long,
        val periodTicks: Long,
    ) : ActionTask {

        var cancelled = false

        override fun cancel() {
            cancelled = true
        }
    }
}
