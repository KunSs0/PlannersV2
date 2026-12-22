package com.gitee.planners.core.skill.status

import org.bukkit.entity.Player
import taboolib.platform.type.BukkitProxyEvent

/**
 * 技能可用性状态变更事件。
 *
 * 在 [PlayerSkillStatus.check] 完成条件评估与 [PlayerSkillStatusCheckEvent] 覆写后，
 * 仅当存在技能的 `ready` 或 `reason` 相对上次缓存发生变化时派发，供下游业务或 HUD 增量同步。
 *
 * @property player 玩家。
 * @property changed 本次发生变化的技能状态子集。
 * @property current 玩家当前全部已装备技能的最新状态快照。
 */
class PlayerSkillStatusChangeEvent(
    val player: Player,
    val changed: Map<String, PlayerSkillStatus.Status>,
    val current: Map<String, PlayerSkillStatus.Status>,
) : BukkitProxyEvent() {

    override val allowCancelled: Boolean
        get() = false
}
