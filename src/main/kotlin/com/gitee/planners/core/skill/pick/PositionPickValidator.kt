package com.gitee.planners.core.skill.pick

import com.gitee.planners.api.pick.PickLocResult
import com.gitee.planners.api.pick.PickPositionInput
import com.gitee.planners.api.pick.PositionPickDefinition
import org.bukkit.FluidCollisionMode
import org.bukkit.Location
import org.bukkit.entity.Player

/**
 * 位置指向的服务端校验策略。
 *
 * 校验距离、可站立表面与方块视线遮挡，不直接信任客户端上报坐标。
 */
object PositionPickValidator {

    /** 视线校验时允许射线命中点与目标落点的最大偏差。 */
    private const val LINE_OF_SIGHT_TOLERANCE = 0.5

    /**
     * 校验客户端上报的落点快照。
     *
     * @param player 当前施法者。
     * @param definition 位置指向定义。
     * @param input 客户端落点快照。
     * @return 通过校验的落点结果；校验失败时返回 null。
     */
    fun validate(player: Player, definition: PositionPickDefinition, input: PickPositionInput): PickLocResult? {
        val world = player.world
        val location = Location(world, input.x, input.y, input.z)
        val eye = player.eyeLocation
        if (eye.distance(location) > definition.range) {
            return null
        }
        if (!world.getBlockAt(location.clone().add(0.0, -0.05, 0.0)).type.isSolid) {
            return null
        }
        if (!world.getBlockAt(location).isPassable) {
            return null
        }
        if (!world.getBlockAt(location.clone().add(0.0, 1.0, 0.0)).isPassable) {
            return null
        }
        if (definition.requireLineOfSight && !hasLineOfSight(player, location)) {
            return null
        }
        return PickLocResult(location)
    }

    /**
     * 判断施法者眼睛到落点之间是否无实心方块遮挡。
     *
     * @param player 当前施法者。
     * @param location 目标落点。
     * @return 无遮挡时返回 true。
     */
    private fun hasLineOfSight(player: Player, location: Location): Boolean {
        val eye = player.eyeLocation
        val world = player.world
        val target = location.clone().add(0.0, 0.1, 0.0)
        val delta = target.toVector().subtract(eye.toVector())
        val distance = delta.length()
        if (distance <= 0.0) {
            return true
        }
        val hit = world.rayTraceBlocks(eye, delta.normalize(), distance, FluidCollisionMode.NEVER, true)
        if (hit == null) {
            return true
        }
        val hitPosition = hit.hitPosition
        return hitPosition.distance(location.toVector()) <= LINE_OF_SIGHT_TOLERANCE
    }
}
