package com.gitee.planners.core.skill.pick

import com.gitee.planners.api.pick.DirectionPickDefinition
import com.gitee.planners.api.pick.PickDirectionInput
import com.gitee.planners.api.pick.PickDirectionResult
import org.bukkit.util.Vector
import kotlin.math.abs
import kotlin.math.asin

/**
 * 方向指向的服务端校验策略。
 *
 * 复核非零向量与俯仰角绝对值上限，并返回归一化方向结果。
 */
object DirectionPickValidator {

    /**
     * 校验客户端上报的方向快照。
     *
     * @param definition 方向指向定义。
     * @param input 客户端方向快照。
     * @return 归一化后的方向结果；非法或俯仰角越界时返回 null。
     */
    fun validate(definition: DirectionPickDefinition, input: PickDirectionInput): PickDirectionResult? {
        val aim = Vector(input.aimX, input.aimY, input.aimZ)
        if (aim.lengthSquared() <= 0.0) {
            return null
        }
        val normalized = aim.normalize()
        // 与 Minecraft 一致：pitch 为负表示向上，这里仅校验绝对值上限。
        val pitch = Math.toDegrees(asin(-normalized.y.coerceIn(-1.0, 1.0)))
        if (abs(pitch) > definition.maxPitchDegrees) {
            return null
        }
        return PickDirectionResult(normalized.x, normalized.y, normalized.z)
    }
}
