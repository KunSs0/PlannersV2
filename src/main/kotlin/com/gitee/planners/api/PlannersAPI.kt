package com.gitee.planners.api

import com.gitee.planners.api.PlayerTemplateAPI.plannersTemplate
import com.gitee.planners.api.pick.PickResult
import com.gitee.planners.api.event.player.PlayerSkillCastEvent
import com.gitee.planners.api.event.player.PlayerSkillCastEvent.Check
import com.gitee.planners.api.job.target.ProxyTarget
import com.gitee.planners.core.config.ImmutableSkill
import com.gitee.planners.core.player.PlayerSkill
import com.gitee.planners.core.skill.ExecutableResult
import com.gitee.planners.core.skill.context.SkillExecutionContext
import com.gitee.planners.core.skill.condition.SkillCastCondition
import com.gitee.planners.core.skill.condition.SkillCastConditionRegistry
import com.gitee.planners.core.skill.timing.SkillCastingSessions
import com.gitee.planners.core.skill.timing.SkillTimingService
import com.gitee.planners.core.skill.pick.PickSessionManager
import com.gitee.planners.core.skill.precondition.CastPreCondition
import com.gitee.planners.core.skill.precondition.CastPreConditionResult
import com.gitee.planners.core.skill.precondition.builtin.CooldownPreCondition
import com.gitee.planners.core.skill.precondition.builtin.MagicPointPreCondition
import com.gitee.planners.core.skilltree.SkillTreeNodeEffectService
import org.bukkit.entity.Player
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

object PlannersAPI {

    private val skillInputExecHooks = CopyOnWriteArrayList<SkillInputExecHook>()

    /** 释放前条件列表 */
    private val castPreConditions = CopyOnWriteArrayList<CastPreCondition>()

    init {
        // 注册内置释放前条件
        castPreConditions.add(CooldownPreCondition())
        castPreConditions.add(MagicPointPreCondition())
    }

    fun registerSkillInputExecHook(hook: SkillInputExecHook) {
        skillInputExecHooks.add(hook)
    }

    /**
     * 注册释放前条件。
     *
     * @param condition 条件实现
     */
    fun registerCastPreCondition(condition: CastPreCondition) {
        castPreConditions.add(condition)
    }

    /**
     * 当前注册的释放前条件。
     *
     * 供状态检查复用同一批条件，保证「灰着一定能解释、亮着一定能放」。
     *
     * @return 按注册顺序排列的只读快照。
     */
    fun castPreConditions(): List<CastPreCondition> {
        return ArrayList(castPreConditions)
    }

    fun registerCastCondition(id: String, condition: SkillCastCondition) {
        SkillCastConditionRegistry.register(id, condition)
    }

    /**
     * 上报一次释放前条件失败：先发默认聊天提示，再派发 [PlayerSkillCastEvent.PreConditionFailed]
     * 与统一 [PlayerSkillCastEvent.Denied] 事件。
     *
     * @param player 玩家。
     * @param skill 技能。
     * @param failure 失败的校验与上下文。
     * @param attempt 本次施放尝试上下文。
     */
    private fun reportPreConditionFailure(
        player: Player,
        skill: PlayerSkill,
        failure: CastPreConditionResult.Failure,
        attempt: CastAttempt,
    ) {
        var message = failure.condition.hint(player, failure)
        for (entry in failure.context.entries) {
            message = message.replace("{${entry.key}}", entry.value.toString())
        }
        player.sendMessage("§c$message")
        PlayerSkillCastEvent.emit(PlayerSkillCastEvent.PreConditionFailed(player, skill, failure))
        emitDenied(player, skill, attempt, failure.condition.key, message)
    }

    /**
     * 派发一次统一的技能释放失败事件；同一次 [CastAttempt] 最多派发一次。
     *
     * @param player 施法者。
     * @param skill 技能。
     * @param attempt 本次施放尝试上下文。
     * @param reason 稳定失败原因键。
     * @param rawMessage 原始拒绝提示文本；无附加消息时为 null。
     */
    private fun emitDenied(
        player: Player,
        skill: PlayerSkill,
        attempt: CastAttempt,
        reason: String,
        rawMessage: String?,
    ) {
        if (!attempt.markDenied()) {
            return
        }
        PlayerSkillCastEvent.emit(
            PlayerSkillCastEvent.Denied(
                player = player,
                skill = skill,
                castAttemptId = attempt.id,
                sourceKey = attempt.sourceKey,
                reason = reason,
                rawMessage = rawMessage,
            ),
        )
    }

    /**
     * 释放技能（无冷却版，直接执行脚本）。
     *
     * @param player 玩家
     * @param skill 技能
     * @return 释放结果
     */
    fun cast(player: Player, skill: ImmutableSkill, level: Int): CompletableFuture<Any?> {
        return skill.execute(ProxyTarget.BukkitEntity(player), level)
    }

    /**
     * 创建技能选项
     */
    fun newExecution(player: Player, skill: ImmutableSkill): SkillExecutionContext {
        val level = SkillTreeNodeEffectService.getSkillLevel(player.plannersTemplate, skill.id)
        return newExecution(player, skill, level)
    }

    /**
     * 创建技能选项
     */
    fun newExecution(player: Player, skill: PlayerSkill): SkillExecutionContext {
        val level = SkillTreeNodeEffectService.getSkillLevel(player.plannersTemplate, skill.id)
        return newExecution(player, skill.immutable, level)
    }

    /**
     * 创建技能选项
     */
    fun newExecution(player: Player, skill: ImmutableSkill, level: Int): SkillExecutionContext {
        val execution = SkillExecutionContext.create(ProxyTarget.BukkitEntity(player), level, skill)
        val values = skill.evaluateDisplayVariables(execution)
        for ((id, value) in values) {
            execution.setVariable(id, value)
        }
        return execution
    }

    /**
     * 执行玩家技能 action 中定义的回调函数。
     *
     * 回调沿用调用方给出的施放指向结果，`@target`、`<target.*>` 与 `<skill.pick>` 因此
     * 继续解析到施放确认的目标或落点，不会退化成施放者自己。
     *
     * @param player 玩家
     * @param skill 玩家技能
     * @param method 回调函数名
     * @param variables 额外上下文变量
     * @param payload 回调负载
     * @param pick 本次施放已确认的指向结果；无指向时为 null
     * @return 函数存在并完成调用时返回 true，函数不存在时返回 false
     */
    fun executeSkillCallback(player: Player, skill: PlayerSkill, method: String, variables: Map<String, Any>, payload: Map<String, Any>, pick: PickResult?): Boolean {
        val extraVariables = LinkedHashMap<String, Any>()
        extraVariables.putAll(variables)
        val level = SkillTreeNodeEffectService.getSkillLevel(player.plannersTemplate, skill.id)
        val execution = newExecution(player, skill.immutable, level)
        // 指向结果必须在动作执行前写入上下文，回调里的目标器与查询根都从这里读取。
        execution.context.pick = pick
        for ((id, value) in extraVariables) {
            execution.setVariable(id, value)
        }
        val result = skill.immutable.invokeActionFunction(method, execution, payload)
        return result != null
    }

    /**
     * 释放技能，会记录冷却。
     *
     * 流程: Check事件 → 释放前条件校验(按priority排序) → Pre事件 → (interceptor?) → 最终校验 → 消耗资源 → execute → Post
     *
     * @param player 玩家
     * @param skill 技能
     * @return 释放结果
     */
    fun cast(player: Player, skill: PlayerSkill): ExecutableResult {
        return cast(player, skill, "")
    }

    /**
     * 以物理按键来源释放玩家技能。
     *
     * 在主线程捕获唯一时间快照；施法等待与动画Hook结束后再次校验资源并统一提交。
     *
     * @param player 当前施法者。
     * @param skill 当前玩家技能。
     * @param sourceKey 触发本次释放的物理按键标识；非按键调用传入空字符串。
     * @return 当前释放结果。
     * @throws IllegalArgumentException 时间配置或基础变量非法时抛出。
     * @throws IllegalStateException 非主线程或外部时间Provider缺失时抛出。
     */
    fun cast(player: Player, skill: PlayerSkill, sourceKey: String): ExecutableResult {
        val attempt = CastAttempt(sourceKey = sourceKey)
        // 等待施法完成期间禁止再次发起技能，避免重复安排资源提交。
        if (SkillCastingSessions.isCasting(player)) {
            emitDenied(player, skill, attempt, "casting", null)
            return ExecutableResult.cancelledWithEvent()
        }
        if (!Check(player, skill).call()) {
            emitDenied(player, skill, attempt, "cancelled", null)
            return ExecutableResult.cancelledWithEvent()
        }
        val execution = newExecution(player, skill)
        // 在条件读取最终时间前准备快照，后续延迟和最终校验不会重复应用急速。
        SkillTimingService.prepare(player, execution)
        val sortedConditions = castPreConditions.sortedBy { it.priority }
        val preFailure = verifyCastConditions(player, skill, execution, sortedConditions, attempt)
        if (preFailure != null) {
            return preFailure
        }
        val pick = skill.immutable.pick
        if (pick != null) {
            if (sourceKey.isEmpty()) {
                emitDenied(player, skill, attempt, "pick:NO_KEY", null)
                return ExecutableResult.cancelledWithEvent()
            }
            val started = PickSessionManager.start(
                player = player,
                skill = skill,
                sourceKey = sourceKey,
                execution = execution,
                onFailed = { reason ->
                    emitDenied(player, skill, attempt, "pick:${reason.name}", null)
                },
            ) { result ->
                continueAfterPick(player, skill, execution, sortedConditions, result, attempt)
            }
            if (!started) {
                emitDenied(player, skill, attempt, "pick:START_FAILED", null)
                return ExecutableResult.cancelledWithEvent()
            }
            return ExecutableResult.intercepted("pick:${pick.type}")
        }
        if (!PlayerSkillCastEvent.Pre(player, skill).call()) {
            emitDenied(player, skill, attempt, "cancelled", null)
            return ExecutableResult.cancelledWithEvent()
        }
        return beginCasting(player, skill, execution, sortedConditions, null, attempt)
    }

    /**
     * 指向确认后进入常规释放后半段。
     *
     * 指向结果会先写入执行上下文，并重新校验 `castConditions` 与释放前条件；
     * 任一条件拒绝时直接中止，不进入 Pre 事件、施法等待或外部动作 Hook。
     *
     * @param player 当前施法者。
     * @param skill 当前玩家技能。
     * @param execution 已在按下时计算变量和时间快照的执行上下文。
     * @param sortedConditions 已排序的释放前条件。
     * @param pick 已确认的指向性结果。
     * @return 最终释放结果。
     */
    internal fun continueAfterPick(
        player: Player,
        skill: PlayerSkill,
        execution: SkillExecutionContext,
        sortedConditions: List<CastPreCondition>,
        pick: PickResult,
    ): ExecutableResult {
        return continueAfterPick(player, skill, execution, sortedConditions, pick, CastAttempt())
    }

    /**
     * 携带施放尝试身份的指向确认后续流程。
     *
     * @param player 当前施法者。
     * @param skill 当前玩家技能。
     * @param execution 已准备变量和时间快照的执行上下文。
     * @param sortedConditions 已排序的释放前条件。
     * @param pick 已确认的指向性结果。
     * @param attempt 本次施放尝试上下文。
     * @return 最终释放结果。
     */
    private fun continueAfterPick(
        player: Player,
        skill: PlayerSkill,
        execution: SkillExecutionContext,
        sortedConditions: List<CastPreCondition>,
        pick: PickResult,
        attempt: CastAttempt,
    ): ExecutableResult {
        // 指向结果先写入执行上下文，确保依赖目标快照的条件能在动作锁之前拒绝施放。
        execution.context.pick = pick
        execution.setVariable("pick", pick)
        val failure = verifyCastConditions(player, skill, execution, sortedConditions, attempt)
        if (failure != null) {
            return failure
        }
        if (!PlayerSkillCastEvent.Pre(player, skill).call()) {
            emitDenied(player, skill, attempt, "cancelled", null)
            return ExecutableResult.cancelledWithEvent()
        }
        return beginCasting(player, skill, execution, sortedConditions, pick, attempt)
    }

    /**
     * 在指向确认与Pre事件通过后，先完成独立施法等待，再进入既有动画Hook。
     *
     * @param player 当前施放者。
     * @param skill 当前玩家技能。
     * @param execution 已捕获最终时间的执行上下文。
     * @param sortedConditions 已排序的最终资源条件。
     * @param pick 本次指向结果，非指向技能为null。
     * @param attempt 本次施放尝试上下文。
     * @return 瞬发、等待或Hook接管的释放结果。
     */
    private fun beginCasting(
        player: Player,
        skill: PlayerSkill,
        execution: SkillExecutionContext,
        sortedConditions: List<CastPreCondition>,
        pick: PickResult?,
        attempt: CastAttempt,
    ): ExecutableResult {
        // 不缩短招式动画；施法等待与动画衔接是两个独立阶段。
        val timing = execution.timing
        check(timing != null) { "技能时间尚未准备：${skill.id}" }
        var enteredContinuation = false
        val result = SkillCastingSessions.begin(player, timing.castTimeTicks) {
            enteredContinuation = true
            if (timing.castTimeTicks > 0) {
                // 施法等待期间状态可能变化，在进入外部动作 Hook 前先复核一次条件。
                val failure = verifyCastConditions(player, skill, execution, sortedConditions, attempt)
                if (failure != null) {
                    return@begin failure
                }
            }
            executeInputHook(player, skill, execution, sortedConditions, pick, attempt)
        }
        if (!enteredContinuation && !result.success && result is ExecutableResult.CancelledWithEvent) {
            emitDenied(player, skill, attempt, "casting", null)
        }
        return result
    }

    /**
     * 施法等待完成后进入原有输入Hook与最终提交链。
     *
     * @param player 当前施放者。
     * @param skill 当前玩家技能。
     * @param execution 已准备时间的执行上下文。
     * @param sortedConditions 已排序的资源条件。
     * @param pick 本次指向结果。
     * @param attempt 本次施放尝试上下文。
     * @return Hook拦截结果或最终释放结果。
     */
    private fun executeInputHook(
        player: Player,
        skill: PlayerSkill,
        execution: SkillExecutionContext,
        sortedConditions: List<CastPreCondition>,
        pick: PickResult?,
        attempt: CastAttempt,
    ): ExecutableResult {
        // 每个释放入口均复用原执行上下文，Hook恢复不重新计算变量和急速。
        val interceptor = skillInputExecHooks.firstOrNull()
        if (interceptor != null) {
            // 施放确认的指向结果随上下文交给 Hook，Hook 直接恢复时据此绑定 `@target` 的目标或落点。
            val context = SkillInputExec.Context(
                player = player,
                skill = skill,
                pick = pick,
                continuation = { resumePick ->
                    continueCast(player, skill, execution, sortedConditions, resumePick, attempt)
                },
                castAttemptId = attempt.id,
                sourceKey = attempt.sourceKey,
                onCancel = { reason, rawMessage ->
                    emitDenied(player, skill, attempt, reason, rawMessage)
                },
            )
            interceptor.intercept(context)
            return ExecutableResult.intercepted(interceptor.javaClass.simpleName)
        }
        return continueCast(player, skill, execution, sortedConditions, pick, attempt)
    }

    /**
     * 执行最终校验、资源消耗和技能脚本。
     *
     * @param player 当前施法者。
     * @param skill 当前玩家技能。
     * @param execution 已准备变量和唯一时间快照的执行上下文。
     * @param sortedConditions 已排序的释放前条件。
     * @param pick 已确认的指向性结果；普通技能为 null。
     * @param attempt 本次施放尝试上下文。
     * @return 最终释放结果。
     */
    private fun continueCast(
        player: Player,
        skill: PlayerSkill,
        execution: SkillExecutionContext,
        sortedConditions: List<CastPreCondition>,
        pick: PickResult?,
        attempt: CastAttempt,
    ): ExecutableResult {
        // 指向结果在最终校验前写入执行上下文：条件可以据此复核目标并在扣费前拒绝。
        if (pick != null) {
            execution.context.pick = pick
            execution.setVariable("pick", pick)
        }
        val failure = verifyCastConditions(player, skill, execution, sortedConditions, attempt)
        if (failure != null) {
            return failure
        }
        for (condition in sortedConditions) {
            condition.consume(player, skill, execution)
        }
        SkillCastConditionRegistry.consume(
            player = player,
            skill = skill,
            execution = execution,
            configs = skill.immutable.castConditions,
        ) { conditionId, rawMessage ->
            val effectiveReason = if (conditionId.isBlank()) {
                "cast-condition"
            } else {
                conditionId
            }
            emitDenied(player, skill, attempt, effectiveReason, rawMessage)
        }
        skill.immutable.execute(execution)
        PlayerSkillCastEvent.Post(player, skill).call()
        return ExecutableResult.successful()
    }

    /**
     * 统一校验技能的 `castConditions` 与已排序的释放前条件，并在拒绝时派发反馈。
     *
     * @param player 当前施法者。
     * @param skill 当前玩家技能。
     * @param execution 当前执行上下文。
     * @param sortedConditions 已排序的释放前条件。
     * @param attempt 本次施放尝试上下文。
     * @return 全部通过时返回 null；任一条件拒绝时返回对应的失败结果。
     */
    private fun verifyCastConditions(
        player: Player,
        skill: PlayerSkill,
        execution: SkillExecutionContext,
        sortedConditions: List<CastPreCondition>,
        attempt: CastAttempt,
    ): ExecutableResult? {
        val castConditionFailure = SkillCastConditionRegistry.verifyDetailed(
            player,
            skill,
            execution,
            skill.immutable.castConditions,
        )
        if (castConditionFailure != null) {
            player.sendMessage(castConditionFailure.message)
            emitDenied(player, skill, attempt, castConditionFailure.id, castConditionFailure.message)
            return ExecutableResult.cancelledWithEvent()
        }
        for (condition in sortedConditions) {
            val result = condition.verify(player, skill, execution)
            if (result is CastPreConditionResult.Failure) {
                reportPreConditionFailure(player, skill, result, attempt)
                return ExecutableResult.preConditionFailed(result)
            }
        }
        return null
    }

    /**
     * 单次技能施放尝试的追踪上下文，用于串联异步阶段的身份、按键与单次失败派发守卫。
     *
     * @property id 本次施放尝试的唯一标识。
     * @property sourceKey 触发本次施放的物理按键标识。
     */
    private class CastAttempt(
        val id: UUID = UUID.randomUUID(),
        val sourceKey: String = "",
    ) {
        private val deniedEmitted = AtomicBoolean(false)

        /**
         * 标记本次尝试已派发最终失败事件；仅首次调用返回 true。
         */
        fun markDenied(): Boolean {
            return deniedEmitted.compareAndSet(false, true)
        }
    }

    /**
     * 编译一段独立的技能条件表达式。
     *
     * 供外部插件在加载期预编译 `hook` 里的条件文本；表达式走 Planners 的查询引擎，
     * 支持查询路径、事件变量与普通运算，不再依赖脚本编译。
     *
     * @param expression 条件表达式文本。
     * @return 已编译的条件引用。
     * @throws IllegalArgumentException 语法非法时抛出。
     */
    fun compileSkillCondition(expression: String): Any {
        return com.gitee.planners.module.action.query.QueryRef.parseVariableExpression(
            expression,
            "skill-condition",
        )
    }

    /**
     * 在给定执行上下文里求值技能条件。
     *
     * 执行上下文里的技能变量会作为查询变量注入，因此条件可以直接写 `<skill.xxx>`。
     *
     * @param compiled [compileSkillCondition] 的返回值。
     * @param execution 已准备变量的执行上下文。
     * @return 条件成立时返回 true；编译结果不是条件引用时返回 false。
     */
    fun evaluateSkillCondition(compiled: Any?, execution: SkillExecutionContext): Boolean {
        if (compiled !is com.gitee.planners.module.action.query.QueryRef) {
            return false
        }
        val variables = LinkedHashMap<String, Any?>()
        for (entry in execution.variableSnapshot().entries) {
            variables[entry.key] = entry.value
        }
        val scope = com.gitee.planners.module.action.ActionScopeFactory.forExecution(execution, variables)
        return toBoolean(compiled.resolve(scope))
    }

    /**
     * 按真值规则转换条件结果。
     *
     * @param value 求值结果。
     * @return 对应的布尔结果。
     */
    private fun toBoolean(value: Any?): Boolean {
        if (value == null) {
            return false
        }
        if (value is Boolean) {
            return value
        }
        if (value is Number) {
            return value.toDouble() != 0.0
        }
        if (value is String) {
            return value.isNotEmpty()
        }
        return true
    }

}
