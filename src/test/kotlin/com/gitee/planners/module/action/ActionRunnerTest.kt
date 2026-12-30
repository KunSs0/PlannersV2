package com.gitee.planners.module.action

import com.gitee.planners.module.action.query.QueryScope
import org.bukkit.Location
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import taboolib.module.configuration.Configuration

/**
 * 验证动作执行器的条件门禁、触发器跳过与派发、目标器顺序与流程调用。
 *
 * 使用内置动作与一个只记录调用的测试动作，不依赖 Bukkit 运行环境。
 */
class ActionRunnerTest {

    /** 每个用例前恢复内置条目并注册测试动作。 */
    @BeforeEach
    fun reset() {
        ActionRegistry.resetToBuiltins()
        ActionRegistry.register(RecordAction)
        ActionRegistry.register(StrictRecordAction)
        ActionRegistry.register(FailingAction)
        ActionRegistry.register(DamageTrigger)
        ActionRegistry.register(QuitTrigger)
        ActionRegistry.register(PayloadTrigger)
        ActionRegistry.register(TargetRecordAction)
        RECORDS.clear()
        STRICT_RECORDS.clear()
        TARGET_RECORDS.clear()
    }

    /** 读取一段 YAML 中的 `action` 节点。 */
    private fun section(yaml: String): taboolib.library.configuration.ConfigurationSection {
        val builder = StringBuilder()
        builder.append("action:\n")
        for (line in yaml.trimEnd().lines()) {
            if (line.isEmpty()) {
                builder.append('\n')
                continue
            }
            builder.append("  ")
            builder.append(line)
            builder.append('\n')
        }
        val configuration = Configuration.loadFromString(builder.toString())
        val result = configuration.getConfigurationSection("action")
        assertNotNull(result, "action section must be present")
        return result!!
    }

    /** 构造一个只带标签的作用域。 */
    private fun scope(): QueryScope {
        return QueryScope(label = "test")
    }

    /**
     * 构造一个带载荷的作用域，用于验证触发器参数筛选。
     *
     * @param tag 载荷里的标签值。
     * @return 带 `tag` 载荷的执行上下文。
     */
    private fun payloadScope(tag: String): QueryScope {
        return QueryScope(label = "test", payload = mapOf<String, Any?>("tag" to tag))
    }

    /** 无条件流程按声明顺序执行全部动作。 */
    @Test
    fun runsAllLinesInOrder() {
        val spec = ActionParser.parse(
            "test",
            section("fire:\n- 'record{tag=\"a\"}'\n- 'record{tag=\"b\"}'\n"),
            "action",
        )
        ActionRunner.run(spec!!, ActionSpec.FIRE, scope())
        assertEquals(listOf("a", "b"), RECORDS)
    }

    /** 条件不成立时整个流程不执行。 */
    @Test
    fun skipsFlowWhenConditionFails() {
        val yaml = """
            fire:
              conditions:
                - 'chance{value=0}'
              actions:
                - 'record{tag="a"}'
        """.trimIndent()
        val spec = ActionParser.parse("test", section(yaml + "\n"), "action")
        ActionRunner.run(spec!!, ActionSpec.FIRE, scope())
        assertTrue(RECORDS.isEmpty())
    }

    /** 条件成立时流程正常执行。 */
    @Test
    fun runsFlowWhenConditionPasses() {
        val yaml = """
            fire:
              conditions:
                - 'chance{value=1}'
              actions:
                - 'record{tag="a"}'
        """.trimIndent()
        val spec = ActionParser.parse("test", section(yaml + "\n"), "action")
        ActionRunner.run(spec!!, ActionSpec.FIRE, scope())
        assertEquals(listOf("a"), RECORDS)
    }

    /** 带触发器的行在普通流程中被跳过。 */
    @Test
    fun skipsTriggeredLineDuringFlow() {
        val yaml = """
            fire:
              - 'record{tag="now"}'
              - 'record{tag="later"} ~pl.ontimer{ticks=20}'
        """.trimIndent()
        val spec = ActionParser.parse("test", section(yaml + "\n"), "action")
        ActionRunner.run(spec!!, ActionSpec.FIRE, scope())
        assertEquals(listOf("now"), RECORDS)
    }

    /** 事件派发时只执行触发器匹配的行。 */
    @Test
    fun firesMatchingTriggerOnly() {
        val yaml = """
            server:
              - 'record{tag="on-damage"} ~fc.on_damage_modify'
              - 'record{tag="on-quit"} ~pl.on_quit'
        """.trimIndent()
        val spec = ActionParser.parse("test", section(yaml + "\n"), "action")
        val executed = ActionRunner.fire(spec!!, "fc.on_damage_modify", scope())
        assertEquals(1, executed)
        assertEquals(listOf("on-damage"), RECORDS)
    }

    /** 定时触发器不参与事件派发。 */
    @Test
    fun timerLineIsNotFired() {
        val yaml = """
            fire:
              - 'record{tag="tick"} ~pl.ontimer{ticks=20}'
        """.trimIndent()
        val spec = ActionParser.parse("test", section(yaml + "\n"), "action")
        val executed = ActionRunner.fire(spec!!, "pl.ontimer", scope())
        assertEquals(0, executed)
        assertTrue(RECORDS.isEmpty())
    }

    /**
     * 触发器参数与载荷一致时执行该行。
     *
     * 筛选条件写在行尾的 `~trigger{...}` 里，业务流程不必再写一遍条件。
     */
    @Test
    fun firesWhenTriggerArgumentsMatchPayload() {
        val yaml = """
            server:
              - 'record{tag="hit"} ~on_test_payload{tag=alpha}'
        """.trimIndent()
        val spec = ActionParser.parse("test", section(yaml + "\n"), "action")
        val executed = ActionRunner.fire(spec!!, "on_test_payload", payloadScope("alpha"))
        assertEquals(1, executed)
        assertEquals(listOf("hit"), RECORDS)
    }

    /**
     * 触发器参数与载荷不一致时跳过该行。
     *
     * 流程没有 `conditions`，说明筛选完全由触发器参数负责。
     */
    @Test
    fun skipsWhenTriggerArgumentsMismatchPayload() {
        val yaml = """
            server:
              - 'record{tag="hit"} ~on_test_payload{tag=alpha}'
        """.trimIndent()
        val spec = ActionParser.parse("test", section(yaml + "\n"), "action")
        val executed = ActionRunner.fire(spec!!, "on_test_payload", payloadScope("beta"))
        assertEquals(0, executed)
        assertTrue(RECORDS.isEmpty())
    }

    /**
     * 行上没有触发器参数时派发即执行，既有触发器行为不变。
     */
    @Test
    fun firesWithoutTriggerArguments() {
        val yaml = """
            server:
              - 'record{tag="hit"} ~on_test_payload'
        """.trimIndent()
        val spec = ActionParser.parse("test", section(yaml + "\n"), "action")
        val executed = ActionRunner.fire(spec!!, "on_test_payload", payloadScope("beta"))
        assertEquals(1, executed)
        assertEquals(listOf("hit"), RECORDS)
    }

    /**
     * 事件派发时 `@target` 读载荷：方块命中提供坐标，实体命中提供实体。
     */
    @Test
    fun resolvesTargetFromPayloadForTriggeredLine() {
        val yaml = """
            onTestPayload:
              - 'target-record @target ~on_test_payload'
        """.trimIndent()
        val spec = ActionParser.parse("test", section(yaml + "\n"), "action")
        val location = Location(null, 1.5, 64.0, -3.25)
        val scope = QueryScope(label = "test", payload = mapOf<String, Any?>("target" to location))
        val executed = ActionRunner.fire(spec!!, "on_test_payload", scope)
        assertEquals(1, executed)
        assertEquals(listOf("1.5,64.0,-3.25"), TARGET_RECORDS)
    }

    /**
     * `server` 流程通过 `call` 转发事件触发器到子流程时，子流程的 `@target` 仍可读取事件载荷。
     */
    @Test
    fun serverFlowCallForwardsPayloadTargetToSubFlow() {
        val yaml = """
            server:
              - 'call{func=onHit} ~on_test_payload{tag=alpha}'
            onHit:
              - 'target-record @target'
        """.trimIndent()
        val spec = ActionParser.parse("test", section(yaml + "\n"), "action")
        val location = Location(null, 2.5, 65.0, -4.5)
        val scope = QueryScope(
            label = "test",
            payload = mapOf<String, Any?>("tag" to "alpha", "target" to location),
        )
        val executed = ActionRunner.fire(spec!!, "on_test_payload", scope)
        assertEquals(1, executed)
        assertEquals(listOf("2.5,65.0,-4.5"), TARGET_RECORDS)
    }

    /**
     * `server` 流程里不能出现技能作用域目标器，即使该行带触发器。
     */
    @Test
    fun rejectsSkillTargeterInServerFlow() {
        val yaml = """
            server:
              - 'target-record @target ~on_test_payload'
        """.trimIndent()
        val error = assertThrows(IllegalArgumentException::class.java) {
            ActionParser.parse("test", section(yaml + "\n"), "action")
        }
        assertTrue(error.message!!.contains("skill-scoped"))
    }

    /**
     * 触发器没有声明提供 `target` 时，行上用 `@target` 在加载期就报错。
     */
    @Test
    fun rejectsTargetWhenTriggerDoesNotProvideIt() {
        val yaml = """
            onQuit:
              - 'target-record @target ~pl.on_quit'
        """.trimIndent()
        val error = assertThrows(IllegalArgumentException::class.java) {
            ActionParser.parse("test", section(yaml + "\n"), "action")
        }
        assertTrue(error.message!!.contains("does not provide it"))
    }

    /** call 执行另一个流程。 */
    @Test
    fun callsAnotherFlow() {
        val yaml = """
            fire:
              - 'call{func=inner}'
            inner:
              - 'record{tag="inner"}'
        """.trimIndent()
        val spec = ActionParser.parse("test", section(yaml + "\n"), "action")
        ActionRunner.run(spec!!, ActionSpec.FIRE, scope())
        assertEquals(listOf("inner"), RECORDS)
    }

    /** 循环引用在深度上限处报错。 */
    @Test
    fun rejectsCyclicCall() {
        val yaml = """
            fire:
              - 'call{func=fire}'
        """.trimIndent()
        val spec = ActionParser.parse("test", section(yaml + "\n"), "action")
        assertThrows(IllegalStateException::class.java) {
            ActionRunner.run(spec!!, ActionSpec.FIRE, scope())
        }
    }

    /** 引用不存在的流程在加载期直接报错。 */
    @Test
    fun rejectsUnknownFlow() {
        val yaml = """
            fire:
              - 'call{func=missing}'
        """.trimIndent()
        val failure = assertThrows(IllegalArgumentException::class.java) {
            ActionParser.parse("test", section(yaml + "\n"), "action")
        }
        assertTrue(failure.message!!.contains("未知流程"))
    }

    /** 目标器解析为空时动作被跳过。 */
    @Test
    fun skipsWhenTargetsEmpty() {
        val yaml = """
            fire:
              - 'strict-record{tag="a"} @limit{n=0}'
        """.trimIndent()
        val spec = ActionParser.parse("test", section(yaml + "\n"), "action")
        ActionRunner.run(spec!!, ActionSpec.FIRE, scope())
        assertTrue(STRICT_RECORDS.isEmpty())
    }

    /**
     * 单行目标解析为空时只跳过该行，同流程后续动作继续执行。
     */
    @Test
    fun continuesFlowAfterEmptyTargetLine() {
        val yaml = """
            fire:
              - 'strict-record{tag="skipped"} @limit{n=0}'
              - 'record{tag="after"}'
        """.trimIndent()
        val spec = ActionParser.parse("test", section(yaml + "\n"), "action")
        ActionRunner.run(spec!!, ActionSpec.FIRE, scope())
        assertTrue(STRICT_RECORDS.isEmpty())
        assertEquals(listOf("after"), RECORDS)
    }

    /**
     * 互斥目标条件连写时，前一行空目标跳过，不影响后一行匹配与后续通用步骤。
     */
    @Test
    fun continuesFlowAcrossMutuallyExclusiveTargetLines() {
        val yaml = """
            fire:
              - 'strict-record{tag="branch-a"} @limit{n=0}'
              - 'strict-record{tag="branch-b"} @sender'
              - 'record{tag="tail"}'
        """.trimIndent()
        val spec = ActionParser.parse("test", section(yaml + "\n"), "action")
        val world = org.mockito.Mockito.mock(org.bukkit.World::class.java)
        val sender = Location(world, 1.0, 64.0, 1.0)
        ActionRunner.run(spec!!, ActionSpec.FIRE, QueryScope(sender = sender, label = "test"))
        assertEquals(listOf("branch-b"), STRICT_RECORDS)
        assertEquals(listOf("tail"), RECORDS)
    }

    /**
     * 带目标器的 `call` 未匹配到目标时只跳过该调用，不中止同流程后续动作。
     */
    @Test
    fun continuesFlowAfterEmptyTargetCall() {
        val yaml = """
            fire:
              - 'call{func=inner} @limit{n=0}'
              - 'record{tag="after-call"}'
            inner:
              - 'record{tag="inner"}'
        """.trimIndent()
        val spec = ActionParser.parse("test", section(yaml + "\n"), "action")
        ActionRunner.run(spec!!, ActionSpec.FIRE, scope())
        assertEquals(listOf("after-call"), RECORDS)
    }

    /**
     * 动作运行期抛出异常时仍中止当前流程，避免在损坏状态下继续执行后续行。
     */
    @Test
    fun abortsFlowWhenActionThrowsRuntimeException() {
        val yaml = """
            fire:
              - 'record{tag="before"}'
              - 'failing'
              - 'record{tag="after"}'
        """.trimIndent()
        val spec = ActionParser.parse("test", section(yaml + "\n"), "action")
        val executed = ActionRunner.run(spec!!, ActionSpec.FIRE, scope())
        assertEquals(1, executed)
        assertEquals(listOf("before"), RECORDS)
    }

    /** 目标器参数为动态值时按运行期值截断。 */
    @Test
    fun appliesLimitWithDynamicValue() {
        val yaml = """
            fire:
              - 'strict-record{tag="a"} @limit{n=<0>}'
        """.trimIndent()
        val spec = ActionParser.parse("test", section(yaml + "\n"), "action")
        ActionRunner.run(spec!!, ActionSpec.FIRE, scope())
        assertTrue(STRICT_RECORDS.isEmpty())
    }

    /** 空流程的条件不会阻止其他流程执行。 */
    @Test
    fun fireSkipsFlowWithFailingCondition() {
        val yaml = """
            server:
              conditions:
                - 'chance{value=0}'
              actions:
                - 'record{tag="a"} ~fc.on_damage_modify'
        """.trimIndent()
        val spec = ActionParser.parse("test", section(yaml + "\n"), "action")
        val executed = ActionRunner.fire(spec!!, "fc.on_damage_modify", scope())
        assertEquals(0, executed)
        assertFalse(RECORDS.contains("a"))
    }

    /**
     * 只记录调用参数的测试动作，接受空目标。
     */
    private object RecordAction : Action {

        override val id = "record"

        override val aliases = listOf("record")

        override val acceptsEmptyTargets = true

        override fun validate(arguments: ActionArguments) {
            arguments.require("tag")
            arguments.rejectUnknown("tag")
        }

        override fun execute(scope: QueryScope, arguments: ActionArguments, targets: List<ActionTarget>) {
            RECORDS.add(arguments.requireText(scope, "tag"))
        }
    }

    /**
     * 不接受空目标的测试动作，用于验证空容器跳过语义。
     */
    private object StrictRecordAction : Action {

        override val id = "strict-record"

        override val aliases = listOf("strict-record")

        override fun validate(arguments: ActionArguments) {
            arguments.require("tag")
            arguments.rejectUnknown("tag")
        }

        override fun execute(scope: QueryScope, arguments: ActionArguments, targets: List<ActionTarget>) {
            STRICT_RECORDS.add(arguments.requireText(scope, "tag"))
        }
    }

    /**
     * 固定抛出运行期异常的测试动作，用于验证异常中止语义与空目标跳过的区别。
     */
    private object FailingAction : Action {

        override val id = "failing"

        override val aliases = listOf("failing")

        override val acceptsEmptyTargets = true

        override fun execute(scope: QueryScope, arguments: ActionArguments, targets: List<ActionTarget>) {
            throw IllegalStateException("simulated action failure")
        }
    }

    /**
     * 测试用事件触发器：仅用于验证派发匹配，不连接真实事件。
     */
    private object DamageTrigger : ActionTrigger {

        override val id = "fc.on_damage_modify"

        override val aliases = listOf("fc.on_damage_modify")
    }

    /**
     * 测试用事件触发器：仅用于验证派发匹配，不连接真实事件。
     */
    private object QuitTrigger : ActionTrigger {

        override val id = "pl.on_quit"

        override val aliases = listOf("pl.on_quit")
    }

    /**
     * 测试用带参数筛选的事件触发器。
     *
     * 只比较行上 `tag=…` 与载荷里的 `tag`，用于验证触发器参数在派发阶段生效。
     */
    private object PayloadTrigger : ActionTrigger {

        override val id = "on_test_payload"

        override val aliases = listOf("on_test_payload")

        override val providedTargets = setOf("attacker", "target")

        override fun validate(arguments: ActionArguments) {
            arguments.rejectUnknown("tag")
        }

        override fun matches(scope: QueryScope, arguments: ActionArguments): Boolean {
            val expected = arguments.text(scope, "tag")
            if (expected == null) {
                return true
            }
            val actual = scope.payload["tag"]
            return expected == actual?.toString()
        }
    }

    /**
     * 记录目标坐标的测试动作，用于验证 `@target` 的载荷解析。
     */
    private object TargetRecordAction : Action {

        override val id = "target-record"

        override val aliases = listOf("target-record")

        override fun execute(scope: QueryScope, arguments: ActionArguments, targets: List<ActionTarget>) {
            for (target in targets) {
                if (target is ActionTarget.LocationTarget) {
                    val location = target.location
                    TARGET_RECORDS.add("" + location.x + "," + location.y + "," + location.z)
                    continue
                }
                TARGET_RECORDS.add("non-location")
            }
        }
    }

    private companion object {

        /** 记录动作的调用顺序。 */
        val RECORDS = ArrayList<String>()

        /** 记录不接受空目标的动作调用。 */
        val STRICT_RECORDS = ArrayList<String>()

        /** 记录目标坐标。 */
        val TARGET_RECORDS = ArrayList<String>()
    }
}