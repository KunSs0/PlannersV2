package com.gitee.planners.api.event.player

import com.gitee.planners.api.pick.PickFailureReason
import com.gitee.planners.core.player.PlayerSkill
import com.gitee.planners.core.skill.precondition.CastPreConditionResult
import org.bukkit.entity.Player
import taboolib.platform.type.BukkitProxyEvent
import java.util.UUID

/**
 * @Author KunSs
 * @Date 2024/9/17 19:15
 * @version 1.0
 *
 */
class PlayerSkillCastEvent {

    /**
     * 玩家技能输入检查事件（Pre 之前）
     *
     * 可用于拦截技能输入并接管后续流程（如播放招式动画后继续释放）。
     * 取消此事件将阻止技能释放。
     *
     * @param player 玩家
     * @param skill 技能
     */
    class Check(val player: Player, val skill: PlayerSkill) : BukkitProxyEvent()

    /**
     * 玩家技能释放前事件
     *
     * @param player 玩家
     * @param skill 技能
     */
    class Pre(val player: Player, val skill: PlayerSkill) : BukkitProxyEvent()

    /**
     * 玩家技能释放后事件
     *
     * @param player 玩家
     * @param skill 技能
     */
    class Post(val player: Player, val skill: PlayerSkill) : BukkitProxyEvent()

    /**
     * 释放前条件校验失败事件（资源、冷却等）。
     *
     * 默认的聊天提示仍由 Planners 发出；监听方只负责额外反馈（按键槽位、音效等）。
     *
     * @param player 玩家
     * @param skill 技能
     * @param failure 失败的校验与上下文
     */
    class PreConditionFailed(
        val player: Player,
        val skill: PlayerSkill,
        val failure: CastPreConditionResult.Failure,
    ) : BukkitProxyEvent()

    /**
     * 指向选择失败事件（缺少运行期会话、落点非法、超时）。
     *
     * 玩家主动取消、被新会话替换或离线不派发该事件。
     *
     * @param player 玩家
     * @param skill 技能
     * @param sourceKey 本次按键标识
     * @param reason 失败原因
     */
    class PickFailed(
        val player: Player,
        val skill: PlayerSkill,
        val sourceKey: String,
        val reason: PickFailureReason,
    ) : BukkitProxyEvent()

    /**
     * 一次技能施放最终被拒绝或取消的统一事件。
     *
     * 覆盖读条占用、Check/Pre 取消、自定义条件校验或扣费失败、释放前条件失败、
     * 指向失败以及外部 `SkillInputExecHook` 取消/播放拒绝。同一次施放尝试由 [castAttemptId]
     * 唯一标识，最终失败时最多派发一次；指向阶段玩家主动取消、被新会话替换或离线不派发。
     *
     * @property player 施法者。
     * @property skill 当前玩家技能。
     * @property castAttemptId 本次施放尝试的唯一标识。
     * @property sourceKey 触发本次施放的物理按键标识；非按键触发时为空字符串。
     * @property reason 稳定失败原因键（如 `mp`、`stamina`、`cooldown`、`gauge`、`casting`、`cancelled`、`pick:<REASON>`、`playback:<reason>`）。
     * @property rawMessage 原始提示文本；无附加消息时为 null。
     */
    class Denied @JvmOverloads constructor(
        val player: Player,
        val skill: PlayerSkill,
        val castAttemptId: UUID,
        val sourceKey: String,
        val reason: String,
        val rawMessage: String? = null,
    ) : BukkitProxyEvent()

    companion object {

        /**
         * 事件派发入口；单元测试可替换为记录器，避免依赖 Bukkit 事件总线。
         */
        internal var emitter: (BukkitProxyEvent) -> Unit = { event -> event.call() }

        /**
         * 派发一个事件。
         *
         * @param event 待派发事件
         */
        internal fun emit(event: BukkitProxyEvent) {
            emitter(event)
        }
    }
}
