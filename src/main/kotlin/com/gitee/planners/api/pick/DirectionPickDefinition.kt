package com.gitee.planners.api.pick

/**
 * `direction` 指向定义：以方向角为结果，不绑定实体或世界位置。
 *
 * @property maxDurationTicks 会话最长保持 tick 数。
 * @property maxPitchDegrees 允许的最大俯仰角。
 */
class DirectionPickDefinition(override val maxDurationTicks: Int, val maxPitchDegrees: Double) : PickDefinition {

    override val type = TYPE

    /**
     * 返回供表现层使用的类型专属参数表。
     *
     * @return 参数键值对。
     */
    override fun fields(): Map<String, Any?> {
        return mapOf(
            "pitch" to maxPitchDegrees,
        )
    }

    companion object {

        /** 类型标识。 */
        const val TYPE = "direction"
    }
}
