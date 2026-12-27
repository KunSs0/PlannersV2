package com.gitee.planners.core.skill.pick

import com.gitee.planners.api.pick.DirectionPickDefinition
import com.gitee.planners.api.pick.EntityPickDefinition
import com.gitee.planners.api.pick.PickCloseReason
import com.gitee.planners.api.pick.PickContext
import com.gitee.planners.api.pick.PickDirectionInput
import com.gitee.planners.api.pick.PickEntityInput
import com.gitee.planners.api.pick.PickEntityResult
import com.gitee.planners.api.pick.PickInput
import com.gitee.planners.api.pick.PickPositionInput
import com.gitee.planners.api.pick.PickPresentation
import com.gitee.planners.api.pick.PickResult
import com.gitee.planners.api.pick.PickSession
import com.gitee.planners.api.pick.PositionPickDefinition
import org.bukkit.entity.Entity
import java.util.UUID

/**
 * Planners 自建的指向会话。
 *
 * 仅负责把开始、候选变化与结束通知给表现后端，并将各类输入路由给对应校验/解析策略；
 * 预览阶段与确认阶段共用同一实体解析逻辑，保证预览与结算完全一致。
 *
 * @property context 会话固定上下文。
 * @property presentation 表现后端。
 */
class PlannersPickSession(private val context: PickContext, private val presentation: PickPresentation) : PickSession {

    /** 最近一次通知表现层的锁定实体 ID，用于避免同目标重复回调。 */
    private var lastCandidateId: UUID? = null

    /** 最近一次收到的实体指向快照，供服务端每 tick 刷新移动目标。 */
    private var lastEntityInput: PickEntityInput? = null

    /**
     * 开启会话并通知表现后端。
     */
    override fun begin() {
        presentation.open(context)
    }

    /**
     * 处理瞄准期快照：实体指向实时解析候选并在目标变化时通知表现后端。
     *
     * @param input 客户端上报快照。
     */
    override fun update(input: PickInput) {
        val definition = context.definition
        if (definition !is EntityPickDefinition || input !is PickEntityInput) {
            return
        }
        lastEntityInput = input
        val resolved = EntityPickResolver.resolve(context.player, definition, context.filter, input)
        notifyCandidateIfChanged(resolved)
    }

    /**
     * 按最近一次相机射线重新解析移动中的候选实体。
     */
    fun refreshCandidate() {
        val definition = context.definition
        if (definition !is EntityPickDefinition || definition.tolerance <= 0.0) {
            return
        }
        val input = lastEntityInput
        if (input == null) {
            return
        }
        val resolved = EntityPickResolver.resolve(context.player, definition, context.filter, input)
        notifyCandidateIfChanged(resolved)
    }

    /**
     * 按指向类型分发最终快照校验。
     *
     * @param input 客户端最终快照。
     * @return 校验成功后的指向结果；失败或未选中时返回 null。
     */
    override fun confirm(input: PickInput): PickResult? {
        val definition = context.definition
        if (definition is PositionPickDefinition && input is PickPositionInput) {
            return PositionPickValidator.validate(context.player, definition, input)
        }
        if (definition is EntityPickDefinition && input is PickEntityInput) {
            val resolved = EntityPickResolver.resolve(context.player, definition, context.filter, input)
            if (resolved == null) {
                return null
            }
            return PickEntityResult(resolved)
        }
        if (definition is DirectionPickDefinition && input is PickDirectionInput) {
            return DirectionPickValidator.validate(definition, input)
        }
        return null
    }

    /**
     * 结束会话并通知表现后端回收临时资源。
     *
     * @param reason 结束原因。
     */
    override fun close(reason: PickCloseReason) {
        lastCandidateId = null
        lastEntityInput = null
        presentation.close(context, reason)
    }

    /**
     * 仅在锁定候选变化时通知表现后端刷新预览。
     *
     * @param candidate 本次解析出的合规实体；无合规目标时为 null。
     */
    private fun notifyCandidateIfChanged(candidate: Entity?) {
        val nextId = if (candidate != null) {
            candidate.uniqueId
        } else {
            null
        }
        if (nextId == lastCandidateId) {
            return
        }
        lastCandidateId = nextId
        presentation.onCandidateChanged(context, candidate)
    }
}
