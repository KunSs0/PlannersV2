import com.gitee.action.api.Action
import com.gitee.action.engine.ActionServicesImpl
import com.gitee.planners.Planners
import com.gitee.planners.core.skill.SkillPointsPolicy
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import taboolib.module.configuration.Configuration
import taboolib.module.configuration.Type

/**
 * 验证基于 ActionValue 的技能点等级累计、阶段奖励与纯度边界约束。
 */
class SkillPointsPolicyTest {

    /**
     * Lv1 包含每级发放，阶段奖励只累计一次，存量 `{ base: ... }` 写法零改动兼容。
     */
    @Test
    fun accumulatesBaseAndMilestones() {
        val policy = policy("""
            per-level:
              base: 2
            bonuses:
              '5': {base: 4}
              '10': {base: 8}
        """.trimIndent())
        assertEquals(0, policy.accumulated(0))
        assertEquals(2, policy.accumulated(1))
        assertEquals(14, policy.accumulated(5))
        assertEquals(32, policy.accumulated(10))
        assertEquals(6, policy.accumulated(5) - policy.accumulated(4))
        assertEquals(10, policy.accumulated(10) - policy.accumulated(9))
    }

    /**
     * 条件使用每次循环的 `level` 取值根，按 `calc` 流程顺序计算并向下取整。
     */
    @Test
    fun evaluatesLevelConditionsAndOrderedOperations() {
        val policy = policy("""
            per-level:
              base: 2
              calc:
                main:
                  - call{f=early}
                  - calc.div{v=2}
                  - calc.mul{v=2}
                early:
                  conditions:
                    - expr{c="level >= 1 && level <= 30"}
                  actions:
                    - calc.add{v=1}
            bonuses: {}
        """.trimIndent())
        assertEquals(90, policy.accumulated(30))
        assertEquals(92, policy.accumulated(31))
    }

    /**
     * 旧 modifiers/update 写法、非等级根、随机函数与非法字段必须在加载期拒绝。
     */
    @Test
    fun rejectsInvalidDefinitions() {
        val values = listOf(
            "per-level: 'if (level <= 30) 3 else 2'\nbonuses: {}",
            "per-level: {base: 2, update: [permission]}\nbonuses: {}",
            "per-level: {base: 2, modifiers: {bad: {operation: '+1'}}}\nbonuses: {}",
            "per-level: {base: -1}\nbonuses: {}",
            "per-level: {base: 2}\nbonuses: {'0': {base: 1}}",
            "per-level: {base: 2, repeat: 2}\nbonuses: {}",
            "per-level: {base: 2, calc: ['calc.add{v=\"random(1, 5)\"}']}\nbonuses: {}",
            "per-level: {base: 2, calc: ['calc.add{v=\"player.level\"}']}\nbonuses: {}",
            "per-level: {base: 2, calc: {main: ['call{f=bad}'], bad: {conditions: ['chance{v=0.5}'], actions: ['calc.add{v=1}']}}}\nbonuses: {}"
        )
        for (raw in values) {
            val error = assertThrows(IllegalArgumentException::class.java) { policy(raw) }
            assertTrue(error.message!!.contains("settings.skill-points"))
        }
    }

    /**
     * 新配置创建新策略后使用新数值，旧实例不受污染。
     */
    @Test
    fun replacesConfigurationWithoutSharingState() {
        val old = policy("per-level: {base: 2}\nbonuses: {}")
        val fresh = policy("per-level: {base: 3}\nbonuses: {}")
        assertEquals(10, old.accumulated(5))
        assertEquals(15, fresh.accumulated(5))
    }

    /**
     * 插件构造期 Action 尚未启用时，配置节点注入只能记录原始节点而不得提前解析；
     * 待 Action 启用后首次读取及重载后读取均应正常生效。
     */
    @Test
    fun defersPolicyParsingUntilActionServicesInstalled() {
        assertTrue(Planners.skillPointsPolicy.isLazyMode)
        val previous = if (Action.isInstalled()) {
            Action.services()
        } else {
            null
        }
        try {
            // 模拟插件实例化阶段（TabooLib INIT）：此时 Action 尚未执行 onEnable。
            Action.uninstall()
            val initial = Configuration.loadFromString(
                "per-level: {base: 2}\nbonuses: {'5': {base: 4}}",
                Type.YAML
            )
            Planners.skillPointsPolicy.reset(initial)
            // 模拟 Action 启用完成后再于 onActive 阶段触发校验读取。
            if (previous != null) {
                Action.install(previous)
            } else {
                Action.install(ActionServicesImpl())
            }
            assertEquals(14, Planners.skillPointsPolicy.get().accumulated(5))
            // 模拟配置重载：reset 清空缓存，再次 get 解析新配置。
            val reloaded = Configuration.loadFromString(
                "per-level: {base: 3}\nbonuses: {}",
                Type.YAML
            )
            Planners.skillPointsPolicy.reset(reloaded)
            assertEquals(15, Planners.skillPointsPolicy.get().accumulated(5))
        } finally {
            // 恢复用例前的 Action 服务状态，避免影响同进程其余测试。
            if (previous != null) {
                if (!Action.isInstalled()) {
                    Action.install(previous)
                } else if (Action.services() !== previous) {
                    Action.uninstall()
                    Action.install(previous)
                }
            }
        }
    }

    /**
     * 使用合成配置解析独立规则，不读取本服业务文件。
     *
     * @param raw YAML 文本。
     * @return 发放规则。
     */
    private fun policy(raw: String): SkillPointsPolicy {
        return SkillPointsPolicy.parse(Configuration.loadFromString(raw, Type.YAML))
    }

    companion object {

        /**
         * 确保离线单元测试环境下 Action 运行时服务已安装。
         */
        @JvmStatic
        @BeforeAll
        fun installActionServices() {
            if (!Action.isInstalled()) {
                Action.install(ActionServicesImpl())
            }
        }
    }
}
