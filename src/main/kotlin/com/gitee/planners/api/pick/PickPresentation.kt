package com.gitee.planners.api.pick

import org.bukkit.entity.Entity

/**
 * 指向表现后端。
 *
 * Planners 只负责类型、会话、候选解析与结果校验；客户端瞄准交互、预览特效与输入上报由实现方负责。
 */
interface PickPresentation {

    /**
     * 开启一次表现。
     *
     * @param context 本次会话的固定上下文。
     */
    fun open(context: PickContext)

    /**
     * 实体指向候选目标发生变化时通知表现层更新预览。
     *
     * @param context 本次会话的固定上下文。
     * @param candidate 当前锁定的合规实体；无锁定目标时为 null。
     */
    fun onCandidateChanged(context: PickContext, candidate: Entity?) {
    }

    /**
     * 结束一次表现。
     *
     * @param context 本次会话的固定上下文。
     * @param reason 会话结束原因。
     */
    fun close(context: PickContext, reason: PickCloseReason)
}
