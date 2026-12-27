package com.gitee.planners.core.skill.pick

import com.gitee.planners.api.pick.EntityPickDefinition
import com.gitee.planners.api.pick.PickCandidateFilter
import com.gitee.planners.api.pick.PickEntityInput
import org.bukkit.Bukkit
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.entity.Entity
import org.bukkit.entity.Player
import org.bukkit.util.Vector
import java.util.UUID
import kotlin.math.acos
import kotlin.math.sqrt

/**
 * 实体指向的候选解析与校验策略。
 *
 * 预览阶段与确认阶段共用同一解析入口：
 * - `tolerance <= 0` 时仅复核客户端直指上报的实体；
 * - `tolerance > 0` 时在射程内所有合规候选中选取离准星射线最近且垂直距离不超过 `tolerance` 的目标，
 *   非候选实体会被过滤器直接排除，天然穿透阻挡物。
 */
object EntityPickResolver {

    /** 客户端上报相机坐标相对施法者眼睛允许的最大偏移距离（格），超限时回退施法者眼部坐标。 */
    private const val MAX_CAMERA_OFFSET_DISTANCE = 12.0

    /**
     * 解析当前实体指向的唯一命中目标。
     *
     * @param player 当前施法者。
     * @param definition 实体指向定义。
     * @param filter 本次会话编译好的候选过滤器；为空时只做几何与存活校验。
     * @param input 客户端上报的实体与相机射线快照。
     * @return 合规的命中实体；无合规目标时返回 null。
     */
    fun resolve(player: Player, definition: EntityPickDefinition, filter: PickCandidateFilter?, input: PickEntityInput): Entity? {
        if (definition.tolerance <= 0.0) {
            return resolveDirect(player, definition, filter, input)
        }
        return resolveWithTolerance(player, definition, filter, input)
    }

    /**
     * 严格直指模式：仅复核客户端直接命中的实体。
     *
     * @param player 当前施法者。
     * @param definition 实体指向定义。
     * @param filter 候选过滤器。
     * @param input 客户端上报快照。
     * @return 通过全部校验的实体；否则返回 null。
     */
    private fun resolveDirect(player: Player, definition: EntityPickDefinition, filter: PickCandidateFilter?, input: PickEntityInput): Entity? {
        val entityId = input.entityId
        if (entityId == null) {
            return null
        }
        val entity = Bukkit.getEntity(entityId)
        if (entity == null) {
            return null
        }
        val aim = resolveAimDirection(player, input)
        val rayOrigin = resolveRayOrigin(player, input)
        if (!passesBaseChecks(player, entity, definition, filter, rayOrigin, aim)) {
            return null
        }
        return entity
    }

    /**
     * 极简射线宽容模式：选取射程内所有合规候选中离射线最近且垂直距离不超过 `tolerance` 的目标。
     *
     * @param player 当前施法者。
     * @param definition 实体指向定义。
     * @param filter 候选过滤器。
     * @param input 客户端上报快照。
     * @return 最接近准星射线的合规实体；无满足条件的目标时返回 null。
     */
    private fun resolveWithTolerance(player: Player, definition: EntityPickDefinition, filter: PickCandidateFilter?, input: PickEntityInput): Entity? {
        val world = player.world
        val aim = resolveAimDirection(player, input)
        val rayOrigin = resolveRayOrigin(player, input)
        val directId = input.entityId
        val searchRadius = definition.range + definition.tolerance + 2.0
        val candidates = collectCandidates(player, world.getNearbyEntities(player.location, searchRadius, searchRadius, searchRadius), directId)

        var bestEntity: Entity? = null
        var bestIsDirect = false
        var bestPerpDist = Double.MAX_VALUE
        var bestProj = Double.MAX_VALUE

        for (candidate in candidates) {
            if (!passesBaseChecks(player, candidate, definition, filter, rayOrigin, aim)) {
                continue
            }
            val center = entityCenter(candidate)
            val dx = center.x - rayOrigin.x
            val dy = center.y - rayOrigin.y
            val dz = center.z - rayOrigin.z
            val proj = dx * aim.x + dy * aim.y + dz * aim.z
            if (proj <= 0.0) {
                continue
            }
            val distSq = dx * dx + dy * dy + dz * dz
            val perpSq = distSq - proj * proj
            val perpDist = if (perpSq > 0.0) {
                sqrt(perpSq)
            } else {
                0.0
            }
            val isDirect = directId != null && candidate.uniqueId == directId
            if (!isDirect && perpDist > definition.tolerance) {
                continue
            }
            if (isBetter(isDirect, perpDist, proj, bestEntity, bestIsDirect, bestPerpDist, bestProj)) {
                bestEntity = candidate
                bestIsDirect = isDirect
                bestPerpDist = perpDist
                bestProj = proj
            }
        }
        return bestEntity
    }

    /**
     * 判断新候选是否优于当前最佳候选：直指命中优先，其余按到射线垂直距离由小到大排序。
     *
     * @param isDirect 新候选是否为客户端直指命中。
     * @param perpDist 新候选到射线的垂直距离。
     * @param proj 新候选沿射线的前向投影距离。
     * @param currentBest 当前最佳实体。
     * @param bestIsDirect 当前最佳实体是否为直指命中。
     * @param bestPerpDist 当前最佳实体的垂直距离。
     * @param bestProj 当前最佳实体的前向投影距离。
     * @return 新候选更优时返回 true。
     */
    private fun isBetter(
        isDirect: Boolean,
        perpDist: Double,
        proj: Double,
        currentBest: Entity?,
        bestIsDirect: Boolean,
        bestPerpDist: Double,
        bestProj: Double,
    ): Boolean {
        if (currentBest == null) {
            return true
        }
        if (isDirect && !bestIsDirect) {
            return true
        }
        if (!isDirect && bestIsDirect) {
            return false
        }
        if (perpDist < bestPerpDist - 1.0E-6) {
            return true
        }
        if (perpDist > bestPerpDist + 1.0E-6) {
            return false
        }
        return proj < bestProj
    }

    /**
     * 汇总去重后的候选实体集合，确保客户端直指命中的实体始终参与评估。
     *
     * @param player 当前施法者。
     * @param nearby 世界近邻查询得到的实体集合。
     * @param directId 客户端直指上报的实体 UUID。
     * @return 去重后的候选实体列表。
     */
    private fun collectCandidates(player: Player, nearby: Collection<Entity>, directId: UUID?): List<Entity> {
        val result = ArrayList<Entity>(nearby.size + 1)
        val seen = HashSet<UUID>(nearby.size + 1)
        for (entity in nearby) {
            if (entity.uniqueId == player.uniqueId) {
                continue
            }
            if (seen.add(entity.uniqueId)) {
                result.add(entity)
            }
        }
        if (directId != null && directId != player.uniqueId && !seen.contains(directId)) {
            val directEntity = Bukkit.getEntity(directId)
            if (directEntity != null && directEntity.world.uid == player.world.uid) {
                result.add(directEntity)
            }
        }
        return result
    }

    /**
     * 执行实体通用校验：存活、旁观剔除、距离、同源射线夹角、方块视线与过滤链。
     *
     * 夹角以与 `aim` 同源的 [rayOrigin] 为起点计算，消除第三人称过肩相机在近距离（0~2 格）
     * 产生的视差死区；同时保持以施法者眼睛为准的射程与方块视线校验。
     *
     * @param player 当前施法者。
     * @param entity 候选实体。
     * @param definition 实体指向定义。
     * @param filter 候选过滤器。
     * @param rayOrigin 经过合理性校验的射线起点（渲染相机坐标或施法者眼部位置）。
     * @param aim 归一化后的瞄准方向向量。
     * @return 全部通过时返回 true。
     */
    private fun passesBaseChecks(player: Player, entity: Entity, definition: EntityPickDefinition, filter: PickCandidateFilter?, rayOrigin: Location, aim: Vector): Boolean {
        if (entity.uniqueId == player.uniqueId) {
            return false
        }
        if (!entity.isValid || entity.isDead) {
            return false
        }
        if (entity is Player) {
            if (!entity.isOnline || entity.gameMode == GameMode.SPECTATOR) {
                return false
            }
        }
        if (entity.world.uid != player.world.uid) {
            return false
        }
        val eye = player.eyeLocation
        if (eye.distance(entity.location) > definition.range) {
            return false
        }
        val center = entityCenter(entity)
        val target = center.toVector().subtract(rayOrigin.toVector())
        if (target.lengthSquared() > 0.0 && aim.lengthSquared() > 0.0) {
            val dot = aim.dot(target.normalize())
            val angle = Math.toDegrees(acos(dot.coerceIn(-1.0, 1.0)))
            if (angle > definition.maxAngleDegrees) {
                return false
            }
        }
        if (definition.requireLineOfSight && !player.hasLineOfSight(entity)) {
            return false
        }
        if (filter != null && !filter.accept(entity)) {
            return false
        }
        return true
    }

    /**
     * 解析归一化瞄准方向，输入为零向量时回退玩家眼部朝向。
     *
     * @param player 当前施法者。
     * @param input 客户端上报快照。
     * @return 单位瞄准方向向量。
     */
    private fun resolveAimDirection(player: Player, input: PickEntityInput): Vector {
        val raw = Vector(input.aimX, input.aimY, input.aimZ)
        if (raw.lengthSquared() > 1.0E-12) {
            return raw.normalize()
        }
        val eyeDir = player.eyeLocation.direction
        if (eyeDir.lengthSquared() > 1.0E-12) {
            return eyeDir.normalize()
        }
        return Vector(0.0, 0.0, 1.0)
    }

    /**
     * 解析射线起点：优先使用合理偏移范围内的客户端上报相机坐标，缺失或异常偏远时回退施法者眼部位置。
     *
     * @param player 当前施法者。
     * @param input 客户端上报快照。
     * @return 射线起点坐标。
     */
    private fun resolveRayOrigin(player: Player, input: PickEntityInput): Location {
        val eye = player.eyeLocation
        val camX = input.camX
        val camY = input.camY
        val camZ = input.camZ
        if (camX != null && camY != null && camZ != null) {
            val cameraLocation = Location(player.world, camX, camY, camZ)
            if (cameraLocation.distance(eye) <= MAX_CAMERA_OFFSET_DISTANCE) {
                return cameraLocation
            }
        }
        return eye
    }

    /**
     * 计算实体身体中心点。
     *
     * @param entity 目标实体。
     * @return 身体中心坐标。
     */
    private fun entityCenter(entity: Entity): Location {
        return entity.location.clone().add(0.0, entity.height / 2.0, 0.0)
    }
}
