package com.gitee.planners.module.action

import com.gitee.action.api.Action as ActionFacade
import com.gitee.action.api.model.ActionContext
import com.gitee.action.api.model.ActionTarget as ApiTarget
import com.gitee.action.api.scope.AttributeKey
import com.gitee.action.api.statement.TriggerFacts
import com.gitee.planners.module.action.query.QueryScope
import org.bukkit.entity.Player

/**
 * 动作执行入口。
 *
 * 全部流程推进、条件短路、目标器链解析、事件派发、延迟续体与调用深度保护
 * 均统一委托给前置插件 `Action` 的底层执行引擎（`Action.engine()`），
 * 本类只负责装配 `PlannersHostServices` 与 `ActionContext`。
 */
object ActionRunner {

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
     * @return 引擎报告的已处理行数。
     * @throws IllegalArgumentException 流程不存在时抛出。
     */
    fun run(spec: ActionSpec, flowId: String, scope: QueryScope): Int {
        if (!spec.hasFlow(flowId)) {
            throw IllegalArgumentException("Unknown action flow '$flowId' in skill '${spec.skillId}'.")
        }
        val apiSpec = requireCompiledSpec(spec)
        val context = createContext(spec, scope)
        return ActionFacade.engine().run(apiSpec, flowId, context)
    }

    /**
     * 派发一次事件触发。
     *
     * @param spec 所属 Action 结构。
     * @param triggerId 触发器主键。
     * @param scope 执行上下文。
     * @return 实际执行的动作行数。
     */
    fun fire(spec: ActionSpec, triggerId: String, scope: QueryScope): Int {
        val apiSpec = requireCompiledSpec(spec)
        val context = createContext(spec, scope)
        val facts = PlannersTriggerFacts(triggerId, scope)
        return ActionFacade.engine().fire(apiSpec, triggerId, context, facts)
    }

    /**
     * 执行一条带触发器的动作行。
     *
     * 供定时器与事件派发复用：先校验所属流程的条件，再交给 Action 引擎执行该行。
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
        val apiSpec = requireCompiledSpec(spec)
        val apiLine = line.compiled
        if (apiLine == null) {
            throw IllegalStateException("ActionLine '${line.path}' is not compiled by Action engine.")
        }
        val context = createContext(spec, scope)
        if (!ActionFacade.engine().matches(apiSpec, flow.id, context)) {
            return false
        }
        return ActionFacade.engine().executeLine(apiLine, context.withSpec(apiSpec))
    }

    private fun requireCompiledSpec(spec: ActionSpec): com.gitee.action.api.model.ActionSpec {
        val compiled = spec.compiled
        if (compiled == null) {
            throw IllegalStateException(
                "ActionSpec '${spec.skillId}' is not compiled by Action engine.",
            )
        }
        return compiled
    }

    private fun createContext(spec: ActionSpec, scope: QueryScope): ActionContext {
        ActionRegistry.install()
        val senderPlayer = scope.sender as? Player
        val ownerKey = scope.caster ?: scope.sender ?: scope
        val host = PlannersHostServices(
            plugin = null,
            ownerKey = ownerKey,
            sender = senderPlayer,
        )
        return PlannersActionContexts.of(scope, host, spec)
    }

    /**
     * 技能侧事件触发事实通道实现。
     */
    private class PlannersTriggerFacts(
        private val triggerId: String,
        private val scope: QueryScope,
    ) : TriggerFacts {

        private val targets = LinkedHashMap<String, ApiTarget>()

        private var stopped = false

        init {
            for (entry in scope.payload.entries) {
                val mapped = PlannersActionTargets.toAction(entry.value)
                if (mapped != null) {
                    targets[entry.key] = mapped
                }
            }
        }

        override fun getTriggerId(): String {
            return triggerId
        }

        override fun isCancelable(): Boolean {
            return false
        }

        override fun cancel() {
            throw IllegalStateException("Trigger '$triggerId' does not support cancel.")
        }

        override fun cancelReason(reason: String) {
        }

        override fun payload(key: String): ApiTarget? {
            return targets[key]
        }

        override fun putPayload(key: String, target: ApiTarget) {
            targets[key] = target
        }

        override fun <T> attribute(key: AttributeKey<T>): T? {
            return null
        }

        override fun once(key: String): Boolean {
            return scope.onceKeys.add(key)
        }

        override fun isStopped(): Boolean {
            return stopped
        }

        override fun stop() {
            stopped = true
        }
    }
}
