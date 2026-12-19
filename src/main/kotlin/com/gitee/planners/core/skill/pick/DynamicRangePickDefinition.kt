package com.gitee.planners.core.skill.pick

import com.gitee.planners.api.pick.PickDefinition
import com.gitee.planners.module.action.query.QueryRef
import com.gitee.planners.module.action.query.QueryScope

/**
 * 携带动态射程表达式的指向定义模板。
 *
 * 加载期保留静态校验已通过的 [rangeRef]；每次进入指向会话时由 [PickSessionManager]
 * 按当前施法上下文求值并构造成确定数值的 [PickDefinition]，不向表现层与客户端暴露未求值状态。
 *
 * @property type 指向类型标识。
 * @property maxDurationTicks 会话最长保持 tick 数。
 * @property rangeRef 加载期编译完成的射程取值引用。
 * @property rangePath 射程字段配置路径，用于错误提示。
 * @param builder 根据求值后的有限正数射程构造具体指向定义。
 */
internal class DynamicRangePickDefinition(
    override val type: String,
    override val maxDurationTicks: Int,
    val rangeRef: QueryRef,
    private val rangePath: String,
    private val builder: (Double) -> PickDefinition,
) : PickDefinition {

    /**
     * 动态模板必须先按施法上下文解析，禁止直接下发给表现层。
     *
     * @throws IllegalStateException 未解析即读取字段时抛出。
     */
    override fun fields(): Map<String, Any?> {
        throw IllegalStateException("$rangePath 为动态射程定义，必须先按施法上下文解析再读取字段")
    }

    /**
     * 按当前施法上下文求值射程并生成具体指向定义。
     *
     * @param scope 本次施法的查询上下文。
     * @return 带确定正数射程的运行时指向定义。
     * @throws IllegalArgumentException 求值结果不是有限正数时抛出。
     */
    fun resolve(scope: QueryScope): PickDefinition {
        val value = rangeRef.resolveDouble(scope)
        if (!value.isFinite() || value <= 0.0) {
            throw IllegalArgumentException("$rangePath 必须为有限正数，实得 $value")
        }
        return builder(value)
    }
}
