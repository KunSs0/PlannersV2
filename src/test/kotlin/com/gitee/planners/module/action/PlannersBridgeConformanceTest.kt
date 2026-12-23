package com.gitee.planners.module.action

import com.gitee.action.api.Action as ActionApi
import com.gitee.action.api.model.ActionArguments as ApiArguments
import com.gitee.action.api.spi.HostServices
import com.gitee.action.api.spi.ScheduledHandle
import com.gitee.planners.ActionTestBootstrap
import com.gitee.planners.module.action.query.QueryScope
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * 桥接一致性用例。
 *
 * 验证通过 Planners 注册表登记的机制进入 Action 底座注册表后，
 * 可按主键与别名解析，并通过 `ActionParser` → `Action.engine()` 完整执行派发。
 */
class PlannersBridgeConformanceTest {

    /** 记录调用的业务机制。 */
    private val recorder = RecordingMechanism()

    /**
     * 安装服务、作用域与取值根，并登记测试机制。
     */
    @BeforeEach
    fun setUp() {
        ActionTestBootstrap.ensureInstalled()
        ActionRegistry.resetToBuiltins()
        ActionRegistry.register(recorder)
        recorder.calls = 0
        recorder.lastScope = null
        recorder.lastArguments = null
        recorder.lastTargets = null
    }

    /**
     * 桥接后的机制可被 Action 注册表查到，且别名同样可查。
     */
    @Test
    fun registersBridgedMechanism() {
        val bridged = ActionApi.mechanisms().require(RECORDER_ID)
        assertEquals(RECORDER_ID, bridged.getId())
        assertEquals(bridged, ActionApi.mechanisms().get("test.alias"))
    }

    /**
     * 通过 `ActionParser` 编译并由 `Action.engine()` 实际派发执行，参数与上下文完整透传。
     */
    @Test
    fun dispatchesBridgedMechanismThroughActionEngine() {
        val world = org.mockito.Mockito.mock(org.bukkit.World::class.java)
        val sender = org.bukkit.Location(world, 3.0, 64.0, 5.0)
        val spec = ActionParser.parse("bridge_test", listOf("test.alias{tag=\"ok\"} @sender"), "skill:bridge_test.action")
        if (spec == null) {
            error("ActionSpec should not be null")
        }
        val scope = QueryScope(sender = sender, label = "bridge_test")
        ActionRunner.run(spec, ActionSpec.FIRE, scope)
        assertEquals(1, recorder.calls)
        assertEquals("ok", recorder.lastArguments!!.literalText("tag"))
        assertEquals(1, recorder.lastTargets!!.size)
    }

    /** 记录调用的测试机制。 */
    private class RecordingMechanism : Action {

        var calls = 0

        var lastScope: QueryScope? = null

        var lastArguments: ActionArguments? = null

        var lastTargets: List<ActionTarget>? = null

        override val id = RECORDER_ID

        override val aliases = listOf(RECORDER_ID, "test.alias")

        override fun execute(
            scope: QueryScope,
            arguments: ActionArguments,
            targets: List<ActionTarget>,
        ) {
            calls += 1
            lastScope = scope
            lastArguments = arguments
            lastTargets = targets
        }
    }

    /** 只记录告警的宿主服务。 */
    private class RecordingHostServices : HostServices {

        val warnings = ArrayList<String>()

        override fun schedule(delayTicks: Long, task: Runnable): ScheduledHandle {
            // 单测不推进时间，直接返回空句柄
            return ScheduledHandle {}
        }

        override fun isActive(): Boolean {
            return true
        }

        override fun warn(path: String, message: String) {
            warnings.add(path + " " + message)
        }
    }

    private companion object {

        /** 测试机制主键。 */
        const val RECORDER_ID = "test.recorder"
    }
}
