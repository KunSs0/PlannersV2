package com.gitee.planners.api.pick

import java.util.UUID

/**
 * 实体指向的客户端上报快照。
 *
 * 客户端只上报选中实体与相机射线；服务端据此复核距离、夹角、视线与射线宽容，不信任客户端判断。
 * 没有命中任何实体时仍要上报一次，实体 ID 为空，由服务端按射线宽容与兜底策略决定最终目标。
 *
 * @property sessionId 会话 ID。
 * @property entityId 客户端直指选中的实体唯一 ID；null 表示未直指命中实体。
 * @property aimX 上报时相机前向的 X 分量。
 * @property aimY 上报时相机前向的 Y 分量。
 * @property aimZ 上报时相机前向的 Z 分量。
 * @property camX 上报时相机世界坐标 X；为空时回退施法者眼部位置。
 * @property camY 上报时相机世界坐标 Y；为空时回退施法者眼部位置。
 * @property camZ 上报时相机世界坐标 Z；为空时回退施法者眼部位置。
 */
class PickEntityInput(
    override val sessionId: Long,
    val entityId: UUID?,
    val aimX: Double,
    val aimY: Double,
    val aimZ: Double,
    val camX: Double? = null,
    val camY: Double? = null,
    val camZ: Double? = null,
) : PickInput {

    override val type = EntityPickDefinition.TYPE
}
