package com.gitee.planners.module.action

import com.gitee.planners.api.PlayerTemplateAPI.plannersTemplate
import com.gitee.planners.module.action.query.QueryScope
import org.bukkit.Location
import org.bukkit.entity.LivingEntity
import org.bukkit.entity.Player
import taboolib.common.platform.function.warning

/**
 * 动作执行器。
 *
 * 先求值流程条件，再按声明顺序执行动作行；带触发器的行在普通流程执行时被跳过，
 * 只等事件派发或定时器到期后执行。运行期异常只记录配置路径并中止当前流程，
 * 不向事件总线抛出。
 */
object ActionRunner {

    /**
     * 流程调用的最大嵌套深度，防止 `call` 循环引用。
     */
    private const val MAX_DEPTH = 16

    /**
     * 系统无施法者入口为玩家目标构造子作用域的工厂。
     *
     * 生产实现委托给 [ActionScopeFactory.forSpecWithVariables]；单测可替换为纯内存工厂，
     * 避免无宿主环境下触发 TabooLib 与全局技能注册表初始化。
     */
    @Volatile
    internal var playerScopeFactory: (ActionSpec, Player, Map<String, Any?>, Any?) -> QueryScope =
        { spec, player, payload, caster ->
            ActionScopeFactory.forSpecWithVariables(spec, player, payload, caster)
        }

    /**
     * 执行一个命名流程。
     *
     * @param spec 所属 Action 结构。
     * @param flowId 流程名。
     * @param scope 执行上下文。
     * @return 实际执行的动作行数。
     * @throws IllegalArgumentException 流程不存在时抛出。
     */
    fun run(spec: ActionSpec, flowId: String, scope: QueryScope): Int {
        return runFlow(spec, flowId, scope, 0)
    }

    /**
     * 派发一次事件触发。
     *
     * 扫描全部流程中匹配该触发器且流程条件成立的行动作。
     *
     * @param spec 所属 Action 结构。
     * @param triggerId 触发器主键。
     * @param scope 执行上下文。
     * @return 实际执行的动作行数。
     */
    fun fire(spec: ActionSpec, triggerId: String, scope: QueryScope): Int {
        var executed = 0
        for (flow in spec.flows.values) {
            if (!conditionsMatch(flow, scope)) {
                continue
            }
            for (line in flow.actions) {
                if (!line.matchesTrigger(triggerId, scope)) {
                    continue
                }
                if (executeLine(line, spec, scope, 0) == LineOutcome.EXECUTED) {
                    executed += 1
                }
            }
        }
        return executed
    }

    /**
     * 执行一条带触发器的动作行。
     *
     * 供定时器与事件派发复用：先校验所属流程的条件，再执行该行。
     *
     * @param spec 所属 Action 结构。
     * @param flow 该行所属流程。
     * @param line 待执行的动作行。
     * @param scope 执行上下文。
     * @return 已执行时返回 true。
     */
    fun runTriggeredLine(
        spec: ActionSpec,
        flow: ActionFlow,
        line: ActionLine,
        scope: QueryScope,
    ): Boolean {
        if (!conditionsMatch(flow, scope)) {
            return false
        }
        return executeLine(line, spec, scope, 0) == LineOutcome.EXECUTED
    }

    /**
     * 执行一个流程，受嵌套深度限制。
     *
     * @param spec 所属 Action 结构。
     * @param flowId 流程名。
     * @param scope 执行上下文。
     * @param depth 当前调用深度。
     * @return 实际执行的动作行数。
     */
    private fun runFlow(spec: ActionSpec, flowId: String, scope: QueryScope, depth: Int): Int {
        val flow = spec.flow(flowId)
        if (flow == null) {
            throw IllegalArgumentException("Unknown action flow '$flowId' in skill '${spec.skillId}'.")
        }
        if (depth > MAX_DEPTH) {
            throw IllegalStateException("Action call depth exceeded at flow '$flowId'.")
        }
        if (!conditionsMatch(flow, scope)) {
            return 0
        }
        return runLines(flow, spec, scope, 0, depth)
    }

    /**
     * 从指定下标开始执行流程中的立即动作。
     *
     * @param flow 当前流程。
     * @param spec 所属 Action 结构。
     * @param scope 执行上下文。
     * @param start 起始下标。
     * @param depth 当前调用深度。
     * @return 实际执行的动作行数。
     */
    private fun runLines(flow: ActionFlow, spec: ActionSpec, scope: QueryScope, start: Int, depth: Int): Int {
        var executed = 0
        var index = start
        while (index < flow.actions.size) {
            val line = flow.actions[index]
            if (line.hasTrigger()) {
                index += 1
                continue
            }
            if (line.action.id == BuiltinActions.Delay.id) {
                val ticks = line.arguments.requireInteger(scope, "ticks", "t")
                if (ticks <= 0) {
                    index += 1
                    continue
                }
                scheduleNext(flow, spec, scope, index + 1, ticks)
                return executed
            }
            // 空目标属于正常无副作用跳过，继续执行后续动作；仅在运行期失败时中止当前流程。
            val outcome = executeLine(line, spec, scope, depth)
            if (outcome == LineOutcome.ABORTED) {
                return executed
            }
            if (outcome == LineOutcome.EXECUTED) {
                executed += 1
            }
            index += 1
        }
        return executed
    }

    /**
     * 安排延迟后继续执行剩余动作。
     *
     * 延迟续体按新的执行根处理（调用深度归零）：自循环流程靠 `delay` + `call` 反复进入自身，
     * 若续体继承同步调用深度，第 [MAX_DEPTH] 次就会误报深度超限。同步嵌套仍受深度保护，
     * 因此自循环的终止条件必须写在流程条件里（计数器或次数）。
     *
     * @param flow 当前流程。
     * @param spec 所属 Action 结构。
     * @param scope 执行上下文。
     * @param next 下一个待执行下标。
     * @param ticks 延迟 tick。
     */
    private fun scheduleNext(
        flow: ActionFlow,
        spec: ActionSpec,
        scope: QueryScope,
        next: Int,
        ticks: Int,
    ) {
        if (!ActionScheduler.isInstalled()) {
            throw IllegalStateException(
                "Action '${flow.path}' uses delay but no scheduler is installed.",
            )
        }
        val generation = ActionScheduler.currentGeneration()
        ActionScheduler.schedule(ticks.toLong(), generation, Runnable {
            runLines(flow, spec, scope, next, 0)
        })
    }

    /**
     * 执行单行动作。
     *
     * 流程调用属于编排语义，其错误（未知流程、深度超限）直接抛出，便于加载期
     * 之外的配置问题立即暴露；其余动作的运行期异常只记录并中止当前流程。
     *
     * @param line 动作行。
     * @param spec 所属 Action 结构。
     * @param scope 执行上下文。
     * @param depth 当前调用深度。
     * @return 单行执行结果：正常执行返回 [LineOutcome.EXECUTED]，目标为空跳过返回 [LineOutcome.SKIPPED]，
     * 出现异常或无效上下文时返回 [LineOutcome.ABORTED]。
     */
    private fun executeLine(line: ActionLine, spec: ActionSpec, scope: QueryScope, depth: Int): LineOutcome {
        if (line.action.id == BuiltinActions.Call.id) {
            return executeCall(line, spec, scope, depth)
        }
        // 跨技能编排单独成两条机制：run 走 API 直调，cast 走完整释放
        if (line.action.id == BuiltinActions.SkillRun.id) {
            return executeSkillRun(line, scope, depth)
        }
        if (line.action.id == BuiltinActions.SkillCast.id) {
            return executeSkillCast(line, scope)
        }
        try {
            val targets = resolveTargets(line, scope)
            if (targets.isEmpty() && !line.action.acceptsEmptyTargets) {
                // 目标容器为空且动作不接受空目标：跳过当前行，不打断同流程的后续动作。
                return LineOutcome.SKIPPED
            }
            val scoped = scope.withFlowRunner { flowId, child ->
                runFlow(spec, flowId, child, depth + 1)
            }.withLineTargets(targets)
            line.action.execute(scoped, line.arguments, targets)
            return LineOutcome.EXECUTED
        } catch (exception: Exception) {
            warning("Action ${line.path} failed in skill '${spec.skillId}': ${exception.message}")
            return LineOutcome.ABORTED
        }
    }

    /**
     * 执行一条流程调用。
     *
     * 没有目标器时整段只跑一次；写了目标器就按容器逐目标展开，每个目标都在
     * 绑定该目标的子上下文里执行子流程，因此子流程里的 `target.*` 就是当前元素。
     *
     * @param line 动作行。
     * @param spec 所属 Action 结构。
     * @param scope 执行上下文。
     * @param depth 当前调用深度。
     * @return 执行过至少一次时返回 [LineOutcome.EXECUTED]；目标容器为空时返回 [LineOutcome.SKIPPED]。
     */
    private fun executeCall(line: ActionLine, spec: ActionSpec, scope: QueryScope, depth: Int): LineOutcome {
        val flowId = line.arguments.requireText(scope, "func", "f")
        if (line.targeters.isEmpty()) {
            runFlow(spec, flowId, scope, depth + 1)
            return LineOutcome.EXECUTED
        }
        val targets = resolveTargets(line, scope)
        if (targets.isEmpty()) {
            // 带目标器的流程调用未匹配到任何目标：仅跳过本行调用，不影响后续动作。
            return LineOutcome.SKIPPED
        }
        for (target in targets) {
            val entity = target.bukkitEntity()
            if (entity == null) {
                // 坐标目标：把该坐标绑定给子流程，子流程里的 @this 即这个坐标。
                val location = if (target is ActionTarget.LocationTarget) target.location else null
                if (location == null) {
                    runFlow(spec, flowId, scope, depth + 1)
                    continue
                }
                runFlow(spec, flowId, scope.withTarget(location), depth + 1)
                continue
            }
            if (entity is Player && scope.sender == null) {
                // 系统无施法者入口（如 pl.ontimer + @online-players）：按目标玩家重算技能等级与变量，并绑定当前目标。
                val childCaster = if (scope.caster == null) {
                    entity
                } else {
                    scope.caster
                }
                val child = playerScopeFactory(spec, entity, scope.payload, childCaster)
                    .withTarget(entity)
                runFlow(spec, flowId, child, depth + 1)
                continue
            }
            // 已有施法者的上下文：保留调用方 sender、variables、area 与缓存，仅将当前目标切换为该实体。
            runFlow(spec, flowId, scope.withTarget(entity), depth + 1)
        }
        return LineOutcome.EXECUTED
    }

    /**
     * 执行一次跨技能流程调用。
     *
     * 与同技能调用的区别是「谁提供上下文」：这里**保持原施法者**，
     * 只把技能换成目标技能，因此 `<skill.*>` 读的是施法者在该技能下的值，
     * 而每个目标通过 `target` 绑定，用于「技能 7 落点给友方回血」这类联动。
     *
     * @param line 动作行。
     * @param scope 当前执行上下文。
     * @param depth 当前调用深度。
     * @return 执行过至少一次时返回 [LineOutcome.EXECUTED]；目标为空时返回 [LineOutcome.SKIPPED]；
     * 目标技能无效或施法者不是玩家时返回 [LineOutcome.ABORTED]。
     */
    private fun executeSkillRun(line: ActionLine, scope: QueryScope, depth: Int): LineOutcome {
        val skillId = line.arguments.requireText(scope, "skill")
        // 未指定流程时执行目标技能的入口流程
        val explicitFlow = line.arguments.text(scope, "func", "f")
        val flowId = if (explicitFlow == null) ActionSpec.FIRE else explicitFlow
        val other = com.gitee.planners.api.Registries.SKILL.getOrNull(skillId)
        val otherSpec = if (other == null) null else other.actionSpec
        if (otherSpec == null) {
            warning("Action ${line.path} references skill '$skillId' without a structured action.")
            return LineOutcome.ABORTED
        }
        val caster = scope.sender
        if (caster !is Player) {
            return LineOutcome.ABORTED
        }
        val base = ActionScopeFactory.forSpecWithVariables(otherSpec, caster, scope.payload, scope.caster)
        if (line.targeters.isEmpty()) {
            runFlow(otherSpec, flowId, base, depth + 1)
            return LineOutcome.EXECUTED
        }
        val targets = resolveTargets(line, scope)
        if (targets.isEmpty()) {
            return LineOutcome.SKIPPED
        }
        var ran = false
        for (target in targets) {
            val entity = target.bukkitEntity()
            if (entity == null) {
                continue
            }
            runFlow(otherSpec, flowId, base.withTarget(entity), depth + 1)
            ran = true
        }
        if (ran) {
            return LineOutcome.EXECUTED
        }
        return LineOutcome.SKIPPED
    }

    /**
     * 释放另一个技能：走目标技能自己的冷却、消耗、释放条件与入口流程。
     *
     * @param line 动作行。
     * @param scope 执行上下文。
     * @return 释放请求被接受时返回 [LineOutcome.EXECUTED]；施法者不是玩家时返回 [LineOutcome.ABORTED]。
     */
    private fun executeSkillCast(line: ActionLine, scope: QueryScope): LineOutcome {
        val skillId = line.arguments.requireText(scope, "skill")
        val caster = scope.sender
        if (caster !is Player) {
            return LineOutcome.ABORTED
        }
        val template = caster.plannersTemplate
        // 技能查询是异步的，释放必须在主线程进行
        template.getSkill(skillId).thenAccept { skill ->
            if (org.bukkit.Bukkit.isPrimaryThread()) {
                com.gitee.planners.api.PlannersAPI.cast(caster, skill)
            } else {
                org.bukkit.Bukkit.getScheduler().runTask(
                    taboolib.platform.BukkitPlugin.getInstance(),
                    Runnable { com.gitee.planners.api.PlannersAPI.cast(caster, skill) },
                )
            }
        }.exceptionally { failure ->
            warning("Action ${line.path} failed to cast skill '$skillId': ${failure.message}")
            null
        }
        return LineOutcome.EXECUTED
    }

    /**
     * 按书写顺序解析目标容器。
     *
     * 无目标器时使用施法者自身作为默认目标。
     *
     * @param line 动作行。
     * @param scope 执行上下文。
     * @return 目标容器；过滤后为空时返回空列表。
     */
    private fun resolveTargets(line: ActionLine, scope: QueryScope): List<ActionTarget> {
        if (line.targeters.isEmpty()) {
            return defaultTargets(scope)
        }
        var container: List<ActionTarget> = emptyList()
        for (index in line.targeters.indices) {
            val step = line.targeters[index]
            // 中间步骤产出空容器时不直接短路整条链：纯过滤/排序跳过，但允许 @include-self 或 mode=add 等步骤继续增补。
            if (index > 0 && container.isEmpty() && !step.targeter.acceptsEmptyInput) {
                continue
            }
            container = step.apply(scope, container)
        }
        return container
    }

    /**
     * 生成无目标器时的默认目标。
     *
     * @param scope 执行上下文。
     * @return 施法者对应的目标；非实体施法者返回空列表。
     */
    private fun defaultTargets(scope: QueryScope): List<ActionTarget> {
        val sender = scope.sender
        if (sender is Player) {
            return listOf(ActionTarget.PlayerTarget(sender))
        }
        if (sender is LivingEntity) {
            return listOf(ActionTarget.EntityTarget(sender))
        }
        if (sender is Location) {
            return listOf(ActionTarget.LocationTarget(sender))
        }
        return emptyList()
    }

    /**
     * 判断流程条件是否全部成立。
     *
     * @param flow 当前流程。
     * @param scope 执行上下文。
     * @return 全部成立时返回 true。
     */
    private fun conditionsMatch(flow: ActionFlow, scope: QueryScope): Boolean {
        for (condition in flow.conditions) {
            if (!condition.matches(scope)) {
                return false
            }
        }
        return true
    }

    /**
     * 单行动作的执行结果分类。
     *
     * 用于在 [runLines] 中明确区分「正常执行」「空目标跳过」与「运行期失败中止」，
     * 避免某一行未匹配到目标时静默短路同流程的后续无关动作。
     */
    private enum class LineOutcome {

        /** 动作行已正常执行，计入已执行行数并继续推进。 */
        EXECUTED,

        /** 动作行因目标容器为空被跳过，不计入已执行行数，流程继续执行下一行。 */
        SKIPPED,

        /** 动作行因运行期异常或无效执行上下文失败，中止当前流程。 */
        ABORTED,
    }
}
