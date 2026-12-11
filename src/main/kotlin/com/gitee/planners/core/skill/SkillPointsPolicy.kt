package com.gitee.planners.core.skill

import com.gitee.action.api.Action
import com.gitee.action.api.model.ActionContext
import com.gitee.action.api.model.ActionOutcome
import com.gitee.action.api.scope.AttributeBagImpl
import com.gitee.action.api.spi.HostServices
import com.gitee.action.api.spi.ScheduledHandle
import com.gitee.action.api.value.ActionValue
import com.gitee.action.api.value.ActionValues
import com.gitee.action.api.value.ValuePurityPolicy
import com.gitee.planners.module.action.PlannersActionScopes
import com.gitee.planners.module.action.PlannersLevelValueRoot
import taboolib.library.configuration.ConfigurationSection

/**
 * 技能点发放规则，数值与条件结构统一由 `Action` 插件的 [ActionValue] 解析与求值。
 *
 * 每一级发放与指定等级的一次性奖励由本规则独立持有，仅允许依赖当前迭代等级 `level`，
 * 禁止随机函数与任何玩家运行态取值根。
 */
class SkillPointsPolicy private constructor(
    private val perLevel: ActionValue,
    private val bonuses: Map<Int, ActionValue>,
) {

    /**
     * 从 Lv1 开始逐级累计，并叠加已经达到等级的阶段奖励。
     *
     * @param level 当前等级。
     * @return 累计应发技能点。
     * @throws IllegalArgumentException 发放量为负数或累计溢出时抛出。
     */
    fun accumulated(level: Int): Int {
        var total = 0
        for (currentLevel in 1..level) {
            total = add(total, resolve(perLevel, currentLevel, "$PATH.per-level"))
        }
        for ((bonusLevel, value) in bonuses) {
            if (level >= bonusLevel) {
                total = add(total, resolve(value, bonusLevel, "$PATH.bonuses.$bonusLevel"))
            }
        }
        return total
    }

    /**
     * 以正在计算的等级同步求值，不读取玩家最终等级或其他动态状态。
     *
     * @param value 预编译数值模型。
     * @param level 本次奖励对应等级。
     * @param path 配置路径。
     * @return 非负技能点数量。
     */
    private fun resolve(value: ActionValue, level: Int, path: String): Int {
        val fixed = value.fixed()
        if (fixed != null) {
            val floored = kotlin.math.floor(fixed)
            if (floored < 0.0 || floored > Int.MAX_VALUE.toDouble()) {
                throw IllegalArgumentException("$path 在等级 $level 求值失败：技能点超出合法范围 $fixed")
            }
            return floored.toInt()
        }
        try {
            val context = createContext(level)
            val result = value.evaluateFloorInt(context)
            if (result < 0) {
                throw IllegalArgumentException("技能点不能为负数")
            }
            return result
        } catch (error: IllegalArgumentException) {
            throw IllegalArgumentException("$path 在等级 $level 求值失败：${error.message}", error)
        }
    }

    /**
     * 构造仅含当前迭代等级的纯净数值求值上下文。
     *
     * @param level 正在计算的等级。
     * @return 动作上下文。
     */
    private fun createContext(level: Int): ActionContext {
        val attributes = AttributeBagImpl.builder()
            .put(PlannersLevelValueRoot.LEVEL_KEY, level)
            .build()
        return ActionContext(
            Action.scopes().require(PlannersActionScopes.VALUE),
            SYNC_HOST,
            null,
            null,
            attributes,
            emptyMap<String, Any>(),
            0,
        )
    }

    /**
     * 检查累计值范围，拒绝整数溢出。
     *
     * @param total 已累计点数。
     * @param amount 本次点数。
     * @return 相加后的点数。
     */
    private fun add(total: Int, amount: Int): Int {
        if (total.toLong() + amount > Int.MAX_VALUE) {
            throw IllegalArgumentException("$PATH 累计技能点超出 Int 范围")
        }
        return total + amount
    }

    companion object {

        private const val PATH = "settings.skill-points"

        private val PURITY_POLICY = ValuePurityPolicy.builder()
            .allowedConditions(setOf("expr"))
            .allowedRoots(setOf(PlannersLevelValueRoot.ID))
            .deniedFunctions(setOf("random"))
            .build()

        private val SYNC_HOST = object : HostServices {
            override fun schedule(delayTicks: Long, task: Runnable): ScheduledHandle {
                throw UnsupportedOperationException("planners:value 不支持异步调度")
            }

            override fun isActive(): Boolean {
                return true
            }

            override fun warn(path: String, message: String) {
                throw IllegalStateException("$path $message")
            }

            override fun onOutcome(context: ActionContext, outcome: ActionOutcome) {
                // 纯数值求值不产生副作用句柄
            }
        }

        /**
         * 加载每级发放与阶段奖励，仅允许 `level` 取值根与纯净计算机制。
         *
         * @param section 技能点配置节。
         * @return 完整校验后的发放规则。
         * @throws IllegalArgumentException 字段、等级、条件或数值格式非法时抛出。
         */
        fun parse(section: ConfigurationSection): SkillPointsPolicy {
            PlannersActionScopes.installValueScope("planners")
            for (key in section.getKeys(false)) {
                if (key != "per-level" && key != "bonuses") {
                    throw IllegalArgumentException("$PATH 包含未知字段 '$key'")
                }
            }
            val perLevel = parseValue(section.get("per-level"), "$PATH.per-level")
            val rawBonuses = section.getConfigurationSection("bonuses")
            if (rawBonuses == null) {
                throw IllegalArgumentException("$PATH.bonuses 必须是等级到数值规格的映射，可显式配置为空对象")
            }
            val bonuses = LinkedHashMap<Int, ActionValue>()
            for (key in rawBonuses.getKeys(false)) {
                val level = key.toIntOrNull()
                if (level == null || level <= 0) {
                    throw IllegalArgumentException("$PATH.bonuses.$key 必须是正整数等级")
                }
                if (bonuses.containsKey(level)) {
                    throw IllegalArgumentException("$PATH.bonuses.$key 等级重复")
                }
                bonuses[level] = parseValue(rawBonuses.get(key), "$PATH.bonuses.$key")
            }
            return SkillPointsPolicy(perLevel, bonuses)
        }

        /**
         * 使用 `ActionValues` 解析单个数值槽，并对静态常量立即执行非负校验。
         *
         * @param raw 原始配置。
         * @param path 配置路径。
         * @return 预编译的数值模型。
         */
        private fun parseValue(raw: Any?, path: String): ActionValue {
            val normalized = normalizeConfigValue(raw)
            val parsed = ActionValues.parse(normalized, path, PlannersActionScopes.VALUE, PURITY_POLICY).require()
            val fixed = parsed.fixed()
            if (fixed != null && fixed < 0.0) {
                throw IllegalArgumentException("$path.base 的技能点不能为负数")
            }
            return parsed
        }

        /**
         * 递归将 TabooLib [ConfigurationSection] 展开为标准 [Map]，便于 [ActionValues] 统一解析。
         *
         * @param raw 原始配置对象。
         * @return 规范化后的配置对象。
         */
        private fun normalizeConfigValue(raw: Any?): Any? {
            if (raw is ConfigurationSection) {
                val result = LinkedHashMap<String, Any?>()
                for (key in raw.getKeys(false)) {
                    result[key] = normalizeConfigValue(raw.get(key))
                }
                return result
            }
            if (raw is Map<*, *>) {
                val result = LinkedHashMap<Any?, Any?>()
                for ((key, value) in raw) {
                    result[key] = normalizeConfigValue(value)
                }
                return result
            }
            if (raw is List<*>) {
                val result = ArrayList<Any?>(raw.size)
                for (item in raw) {
                    result.add(normalizeConfigValue(item))
                }
                return result
            }
            return raw
        }
    }
}
