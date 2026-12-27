package com.gitee.planners.core.skill.pick

import com.gitee.planners.api.pick.PickFailureReason
import com.gitee.planners.api.event.player.PlayerSkillCastEvent
import com.gitee.planners.api.pick.EntityPickDefinition
import com.gitee.planners.api.pick.PickDefinition
import com.gitee.planners.api.pick.PickEntityResult
import com.gitee.planners.api.pick.PickInput
import com.gitee.planners.api.pick.PickAPI
import com.gitee.planners.api.pick.PickInputReceiver
import com.gitee.planners.api.pick.PickResult
import com.gitee.planners.api.pick.PickSession
import com.gitee.planners.api.pick.PickCloseReason
import com.gitee.planners.api.pick.PickContext
import com.gitee.planners.api.pick.PickPresentationRegistry
import com.gitee.planners.core.player.PlayerSkill
import com.gitee.planners.core.skill.ExecutableResult
import com.gitee.planners.core.skill.context.SkillExecutionContext
import com.gitee.planners.module.action.ActionScopeFactory
import com.gitee.planners.module.action.query.QueryScope
import org.bukkit.entity.Player
import org.bukkit.event.player.PlayerQuitEvent
import taboolib.common.LifeCycle
import taboolib.common.platform.Awake
import taboolib.common.platform.function.submit
import taboolib.common.platform.service.PlatformExecutor
import taboolib.common.platform.event.SubscribeEvent
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * 指向会话的唯一拥有者。
 *
 * 该管理器负责会话替换、超时、玩家离线清理和确认后恢复技能释放；provider 不直接维护玩家会话表。
 */
object PickSessionManager : PickInputReceiver {

    private val sessions = ConcurrentHashMap<UUID, Entry>()
    private val nextSessionId = AtomicLong(1L)

    /**
     * 创建一个指向会话。
     *
     * @param player 当前施法者。
     * @param skill 当前玩家技能。
     * @param sourceKey 触发本次指向的按键标识。
     * @param onConfirmed 服务端校验成功后的释放续体。
     * @return 创建成功时返回 true；未注册运行时创建器时返回 false。
     */
    fun start(
        player: Player,
        skill: PlayerSkill,
        sourceKey: String,
        onConfirmed: (PickResult) -> ExecutableResult,
    ): Boolean {
        return start(player, skill, sourceKey, null, onConfirmed)
    }

    /**
     * 按本次施法上下文创建一个指向会话。
     *
     * 动态 `pick.range` 会在创建会话前按 [execution] 一次求值，
     * 传给表现层与服务端校验的始终是带确定数值的 [PickDefinition]。
     *
     * @param player 当前施法者。
     * @param skill 当前玩家技能。
     * @param sourceKey 触发本次指向的按键标识。
     * @param execution 本次施法的执行上下文；缺少时按玩家与技能等级构建基础查询上下文。
     * @param onConfirmed 服务端校验成功后的释放续体。
     * @return 创建成功时返回 true；未注册运行时创建器时返回 false。
     */
    fun start(
        player: Player,
        skill: PlayerSkill,
        sourceKey: String,
        execution: SkillExecutionContext?,
        onConfirmed: (PickResult) -> ExecutableResult,
    ): Boolean {
        return start(player, skill, sourceKey, execution, {}, onConfirmed)
    }

    /**
     * 按本次施法上下文创建一个指向会话，并在指向失败时回调通知外层施放尝试。
     *
     * 动态 `pick.range` 会在创建会话前按 [execution] 一次求值，
     * 传给表现层与服务端校验的始终是带确定数值的 [PickDefinition]。
     *
     * @param player 当前施法者。
     * @param skill 当前玩家技能。
     * @param sourceKey 触发本次指向的按键标识。
     * @param execution 本次施法的执行上下文；缺少时按玩家与技能等级构建基础查询上下文。
     * @param onFailed 指向失败时触发的回调（玩家主动取消、被替换或离线不会触发）。
     * @param onConfirmed 服务端校验成功后的释放续体。
     * @return 创建成功时返回 true；未注册运行时创建器时返回 false。
     */
    fun start(
        player: Player,
        skill: PlayerSkill,
        sourceKey: String,
        execution: SkillExecutionContext?,
        onFailed: (PickFailureReason) -> Unit,
        onConfirmed: (PickResult) -> ExecutableResult,
    ): Boolean {
        val rawDefinition = skill.immutable.pick
        if (rawDefinition == null) {
            return false
        }
        val presentation = PickPresentationRegistry.getOrNull()
        if (presentation == null) {
            // 只有配置解析、没有运行期会话时必须明确拒绝，不能静默取消让玩家以为按键失效。
            reportFailure(player, skill, sourceKey, PickFailureReason.NO_PRESENTATION, onFailed)
            return false
        }
        val definition = resolveDefinition(player, skill, rawDefinition, execution)
        cancel(player, PickCloseReason.REPLACED)
        val sessionId = nextSessionId.getAndIncrement()
        // 过滤器按本次施法编译：目标规则可能依赖施法者、技能等级与变量，不能跨会话复用。
        val filter = PickFilterCompiler.compile(player, skill.immutable, skill.immutable.pickFilterSteps, execution)
        val context = PickContext(sessionId, player, skill, definition, sourceKey, filter)
        val session = PlannersPickSession(context, presentation)
        val entry = Entry(
            sessionId = sessionId,
            type = definition.type,
            sourceKey = sourceKey,
            skill = skill,
            player = player,
            session = session,
            onConfirmed = onConfirmed,
            onFailed = onFailed,
            fallback = resolveFallback(definition),
        )
        val previous = sessions.put(player.uniqueId, entry)
        if (previous != null) {
            previous.close(PickCloseReason.REPLACED)
        }
        entry.timeoutTask = submit(delay = definition.maxDurationTicks.toLong()) {
            timeout(player.uniqueId, entry)
        }
        if (definition is EntityPickDefinition && definition.tolerance > 0.0) {
            entry.refreshTask = submit(delay = 1L, period = 1L) {
                refresh(player.uniqueId, entry)
            }
        }
        try {
            session.begin()
        } catch (throwable: Throwable) {
            sessions.remove(player.uniqueId, entry)
            entry.close(PickCloseReason.CANCELLED)
            throw throwable
        }
        return true
    }

    /**
     * 解析本次会话使用的指向定义；静态定义原样返回，动态射程定义按当前上下文现算。
     *
     * @param player 当前施法者。
     * @param skill 当前玩家技能。
     * @param definition 技能配置上解析出的指向定义。
     * @param execution 本次施法的执行上下文。
     * @return 带确定正数射程的运行时指向定义。
     */
    internal fun resolveDefinition(
        player: Player,
        skill: PlayerSkill,
        definition: PickDefinition,
        execution: SkillExecutionContext?,
    ): PickDefinition {
        if (definition !is DynamicRangePickDefinition) {
            return definition
        }
        val scope = buildPickScope(player, skill, execution)
        return definition.resolve(scope)
    }

    /**
     * 构造指向射程求值使用的查询上下文。
     *
     * @param player 当前施法者。
     * @param skill 当前玩家技能。
     * @param execution 本次施法的执行上下文。
     * @return 查询上下文。
     */
    private fun buildPickScope(
        player: Player,
        skill: PlayerSkill,
        execution: SkillExecutionContext?,
    ): QueryScope {
        if (execution != null) {
            val variables = LinkedHashMap<String, Any?>()
            for (entry in execution.variableSnapshot().entries) {
                variables[entry.key] = entry.value
            }
            return ActionScopeFactory.forExecution(execution, variables)
        }
        return ActionScopeFactory.forPlayer(
            player,
            skill.immutable,
            skill.level,
            emptyMap(),
            null,
            "skill:" + skill.id + ".pick",
        )
    }

    /**
     * 更新当前会话的瞄准快照。
     *
     * @param player 输入所属玩家。
     * @param input provider 专属输入。
     */
    override fun update(player: Player, input: PickInput) {
        val entry = sessions[player.uniqueId]
        if (entry == null || entry.sessionId != input.sessionId || entry.type != input.type) {
            return
        }
        entry.session.update(input)
    }

    /**
     * 以最终快照确认会话。
     *
     * @param player 输入所属玩家。
     * @param input provider 专属输入。
     */
    override fun confirm(player: Player, sourceKey: String, input: PickInput) {
        val entry = sessions[player.uniqueId]
        if (entry == null || entry.sessionId != input.sessionId || entry.type != input.type || entry.sourceKey != sourceKey) {
            return
        }
        val removed = sessions.remove(player.uniqueId, entry)
        if (!removed) {
            return
        }
        entry.cancelTimeout()
        entry.cancelRefresh()
        val result: PickResult?
        try {
            result = entry.session.confirm(input)
        } catch (throwable: Throwable) {
            entry.close(PickCloseReason.CANCELLED)
            throw throwable
        }
        if (result == null) {
            // 没有选中任何合规目标时，定义了兜底策略的指向改以施法者本人为结果继续施放；
            // 兜底同样只确认一次，失败反馈只在没有任何兜底时派发。
            if (entry.fallback == EntityPickDefinition.FALLBACK_SELF) {
                entry.close(PickCloseReason.CONFIRMED)
                entry.onConfirmed(PickEntityResult(entry.player))
                return
            }
            notifyFailure(entry, PickFailureReason.INVALID_TARGET)
            entry.close(PickCloseReason.CANCELLED)
            return
        }
        entry.close(PickCloseReason.CONFIRMED)
        entry.onConfirmed(result)
    }

    /**
     * 按原因取消玩家当前会话。
     *
     * @param player 要清理的玩家。
     * @param reason 停止原因。
     */
    fun cancel(player: Player, reason: PickCloseReason) {
        cancel(player.uniqueId, reason)
    }

    /**
     * 取消当前玩家的指向会话。
     *
     * @param player 要取消会话的玩家。
     */
    override fun cancel(player: Player) {
        cancel(player, PickCloseReason.CANCELLED)
    }

    /**
     * 客户端确认时没有任何有效目标：按失败结算并关闭会话。
     *
     * 否则会话会悬挂到超时，玩家既拿不到失败反馈，技能也一直不结算。
     *
     * @param player 输入所属玩家。
     * @param reason 失败原因。
     */
    override fun fail(player: Player, reason: PickFailureReason) {
        val entry = sessions.remove(player.uniqueId)
        if (entry == null) {
            return
        }
        entry.cancelTimeout()
        notifyFailure(entry, reason)
        entry.close(PickCloseReason.CANCELLED)
    }

    /**
     * 在 Planners 核心启用时绑定公开输入入口。
     */
    @Awake(LifeCycle.ENABLE)
    fun onEnable() {
        PickAPI.bind(PickSessionManager)
    }

    /**
     * 玩家退出时停止其正在进行的指向会话。
     *
     * @param event 离线事件。
     */
    @SubscribeEvent
    fun onPlayerQuit(event: PlayerQuitEvent) {
        cancel(event.player.uniqueId, PickCloseReason.PLAYER_QUIT)
    }

    /**
     * 插件停止时释放全部 provider 临时资源。
     */
    @Awake(LifeCycle.DISABLE)
    fun onDisable() {
        val entries = ArrayList(sessions.entries)
        sessions.clear()
        for (mapEntry in entries) {
            mapEntry.value.close(PickCloseReason.PLUGIN_DISABLED)
        }
        PickAPI.unbind(PickSessionManager)
    }

    /**
     * 每 tick 刷新启用了射线宽容的实体候选，避免移动目标高亮滞后。
     *
     * @param playerId 玩家唯一标识。
     * @param entry 会话条目。
     */
    private fun refresh(playerId: UUID, entry: Entry) {
        val current = sessions[playerId]
        if (current !== entry) {
            entry.cancelRefresh()
            return
        }
        val plannersSession = entry.session as? PlannersPickSession
        if (plannersSession != null) {
            plannersSession.refreshCandidate()
        }
    }

    /**
     * 处理指定会话的超时任务。
     *
     * @param playerId 玩家唯一标识。
     * @param entry 创建任务时绑定的会话条目。
     */
    private fun timeout(playerId: UUID, entry: Entry) {
        val removed = sessions.remove(playerId, entry)
        if (!removed) {
            return
        }
        notifyFailure(entry, PickFailureReason.TIMEOUT)
        entry.close(PickCloseReason.TIMED_OUT)
    }

    /**
     * 上报一次指向失败，同一会话只报一次。
     *
     * @param entry 会话条目。
     * @param reason 失败原因。
     */
    private fun notifyFailure(entry: Entry, reason: PickFailureReason) {
        if (entry.notified) {
            return
        }
        entry.notified = true
        reportFailure(entry.player, entry.skill, entry.sourceKey, reason, entry.onFailed)
    }

    /**
     * 记录并派发一次指向失败事件，并通知外层施放尝试。
     *
     * @param player 施法者。
     * @param skill 技能。
     * @param sourceKey 本次按键标识。
     * @param reason 失败原因。
     * @param onFailed 指向失败后的外层回调。
     */
    private fun reportFailure(
        player: Player,
        skill: PlayerSkill,
        sourceKey: String,
        reason: PickFailureReason,
        onFailed: (PickFailureReason) -> Unit,
    ) {
        PlayerSkillCastEvent.emit(PlayerSkillCastEvent.PickFailed(player, skill, sourceKey, reason))
        onFailed(reason)
    }

    /**
     * 读取本次会话的兜底策略。
     *
     * 只有实体指向声明了兜底，其余类型未选中目标一律按失败结算。
     *
     * @param definition 本次生效的指向定义。
     * @return 兜底策略；未声明时返回 null。
     */
    private fun resolveFallback(definition: PickDefinition): String? {
        if (definition is EntityPickDefinition) {
            return definition.fallback
        }
        return null
    }

    /**
     * 按 UUID 移除单个会话。
     *
     * @param playerId 玩家唯一标识。
     * @param reason 停止原因。
     */
    private fun cancel(playerId: UUID, reason: PickCloseReason) {
        val entry = sessions.remove(playerId)
        if (entry == null) {
            return
        }
        entry.close(reason)
    }

    /**
     * 单个会话与其释放续体。
     */
    private class Entry(
        val sessionId: Long,
        val type: String,
        val sourceKey: String,
        val skill: PlayerSkill,
        val player: Player,
        val session: PickSession,
        val onConfirmed: (PickResult) -> ExecutableResult,
        val onFailed: (PickFailureReason) -> Unit,
        /** 本次会话的兜底策略；null 表示未选中目标直接按失败结算。 */
        val fallback: String?,
    ) {

        var timeoutTask: PlatformExecutor.PlatformTask? = null

        /** 实体宽容候选的 1-tick 刷新任务；仅在启用 `tolerance > 0` 时启动。 */
        var refreshTask: PlatformExecutor.PlatformTask? = null

        /** 是否已上报过失败，保证一轮指向只提示一次。 */
        var notified: Boolean = false

        /**
         * 取消会话超时任务。
         */
        fun cancelTimeout() {
            val task = timeoutTask
            if (task != null) {
                task.cancel()
            }
            timeoutTask = null
        }

        /**
         * 取消实体候选定时刷新任务。
         */
        fun cancelRefresh() {
            val task = refreshTask
            if (task != null) {
                task.cancel()
            }
            refreshTask = null
        }

        /**
         * 停止任务并通知 provider 会话。
         *
         * @param reason 会话停止原因。
         */
        fun close(reason: PickCloseReason) {
            cancelTimeout()
            cancelRefresh()
            session.close(reason)
        }
    }
}
