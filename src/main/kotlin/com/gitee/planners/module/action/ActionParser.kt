package com.gitee.planners.module.action

import com.gitee.action.api.Action as ActionFacade
import com.gitee.action.api.model.ActionFlow as ApiFlow
import com.gitee.action.api.model.ActionLine as ApiLine
import com.gitee.action.api.model.ActionSpec as ApiSpec
import taboolib.library.configuration.ConfigurationSection

/**
 * 技能与状态动作配置解析门面。
 *
 * 所有语法、参数、条件、目标器、触发器与流程引用编译均统一委托给前置插件 `Action`
 * 的 `Action.parse(...)` 引擎完成；本类仅负责将 TabooLib 配置节点适配为 `ActionSource`，
 * 补齐技能域专属校验（`server` 流程作用域限制与事件载荷目标器校验），并构造只读视图。
 */
object ActionParser {

    /**
     * 解析一个技能的 `action` 节点。
     *
     * @param skillId 所属技能 ID。
     * @param raw `action` 节点原始值；为空表示该技能没有动作。
     * @param path 当前配置路径。
     * @param defaultFlow 行列表或顶层块对应的默认流程名。
     * @return 解析结果；未配置时返回 null。
     * @throws IllegalArgumentException 结构或语法非法时抛出。
     */
    fun parse(
        skillId: String,
        raw: Any?,
        path: String,
        defaultFlow: String = ActionSpec.FIRE,
    ): ActionSpec? {
        if (raw == null) {
            return null
        }
        ActionRegistry.install()
        if (raw !is List<*> && raw !is ConfigurationSection && raw !is Map<*, *>) {
            throw IllegalArgumentException("$path must be an action flow object or an action line list.")
        }
        val source = PlannersActionSource.ofActionNode(raw, path, defaultFlow)
        if (source.keys().isEmpty()) {
            return null
        }
        val result = ActionFacade.parse(source, PlannersActionScopes.SKILL, PlannersActionScopes.DIALECT)
        if (result.hasErrors()) {
            throw IllegalArgumentException(formatDiagnostics(path, result))
        }
        val apiSpec = result.getSpec()
        if (apiSpec == null) {
            return null
        }
        return wrapSpec(skillId, apiSpec, path)
    }

    /**
     * 解析一组命名流程，不限定流程名。
     *
     * @param section 流程所在节点；为空表示没有流程。
     * @param path 当前配置路径。
     * @param keys 只解析这些流程名；为空表示解析全部键。
     * @return 流程名到已编译流程的映射；未配置时返回空映射。
     * @throws IllegalArgumentException 结构或语法非法时抛出。
     */
    fun parseNamedFlows(
        section: ConfigurationSection?,
        path: String,
        keys: Set<String> = emptySet(),
    ): Map<String, ActionFlow> {
        if (section == null) {
            return emptyMap()
        }
        ActionRegistry.install()
        val source = PlannersActionSource.ofNamedFlows(section, keys)
        if (source.keys().isEmpty()) {
            return emptyMap()
        }
        val result = ActionFacade.parse(source, PlannersActionScopes.SKILL, PlannersActionScopes.DIALECT)
        if (result.hasErrors()) {
            throw IllegalArgumentException(formatDiagnostics(path, result))
        }
        val apiSpec = result.getSpec()
        if (apiSpec == null) {
            return emptyMap()
        }
        val wrapped = wrapSpec(path, apiSpec, path)
        return wrapped.flows
    }

    /**
     * 解析单条条件（供独立条件测试与工具调用）。
     *
     * @param raw 条件文本。
     * @param path 当前配置路径。
     * @return 已编译条件。
     */
    fun parseCondition(raw: String, path: String): ActionConditionEntry {
        ActionRegistry.install()
        var text = raw.trim()
        if (text.isEmpty()) {
            throw IllegalArgumentException("$path cannot be blank.")
        }
        var expected = true
        val lastSpace = text.lastIndexOf(' ')
        if (lastSpace > 0) {
            val tail = text.substring(lastSpace + 1)
            if (tail.equals("true", true)) {
                expected = true
                text = text.substring(0, lastSpace).trim()
            } else if (tail.equals("false", true)) {
                expected = false
                text = text.substring(0, lastSpace).trim()
            }
        }
        val open = text.indexOf('{')
        val name: String
        val arguments: ActionArguments
        if (open < 0) {
            name = text.trim()
            if (name.isEmpty()) {
                throw IllegalArgumentException("$path requires a condition name.")
            }
            arguments = ActionArguments(emptyMap(), path)
        } else {
            name = text.substring(0, open).trim()
            if (name.isEmpty()) {
                throw IllegalArgumentException("$path requires a condition name before the argument block.")
            }
            val block = ActionTextScanner.readBlock(text, open, path)
            val trailing = text.substring(block.end).trim()
            if (trailing.isNotEmpty()) {
                throw IllegalArgumentException("$path contains unsupported text '$trailing'.")
            }
            arguments = ActionArguments(ActionTextScanner.parseArguments(block.content, path), path)
        }
        val condition = ActionRegistry.condition(name)
        if (condition == null) {
            throw IllegalArgumentException(
                "$path references unknown condition '$name', expected one of: " +
                    ActionRegistry.conditionIds().toString(),
            )
        }
        condition.validate(arguments)
        val compiled = condition.compile(arguments)
        return ActionConditionEntry(condition, arguments, expected, path, compiled)
    }

    /**
     * 解析单行动作（通过 Action 引擎单流程解析）。
     *
     * @param raw 动作行文本。
     * @param path 当前配置路径。
     * @return 已编译动作行。
     */
    fun parseLine(raw: String, path: String): ActionLine {
        val spec = parse(path, listOf(raw), path, ActionSpec.FIRE)
        if (spec == null) {
            throw IllegalArgumentException("$path cannot be blank.")
        }
        val flow = spec.flow(ActionSpec.FIRE)
        if (flow == null || flow.actions.isEmpty()) {
            throw IllegalArgumentException("$path cannot be blank.")
        }
        return flow.actions[0]
    }

    /**
     * 将 Action 引擎编译结果包装为 Planners 只读视图，并补齐技能域专属校验。
     */
    private fun wrapSpec(skillId: String, apiSpec: ApiSpec, rootPath: String): ActionSpec {
        val flows = LinkedHashMap<String, ActionFlow>()
        for (entry in apiSpec.getFlows().entries) {
            val flowId = entry.key
            val apiFlow = entry.value
            val wrapped = wrapFlow(flowId, apiFlow, "$rootPath.$flowId")
            if (flowId == ActionSpec.SERVER) {
                rejectSkillScopedEntries(wrapped)
            }
            flows[flowId] = wrapped
        }
        return ActionSpec(skillId, flows, apiSpec)
    }

    private fun wrapFlow(flowId: String, apiFlow: ApiFlow, flowPath: String): ActionFlow {
        val conditions = ArrayList<ActionConditionEntry>(apiFlow.getConditions().size)
        for (apiCondition in apiFlow.getConditions()) {
            val id = apiCondition.getCondition().getId()
            val localCondition = ActionRegistry.condition(id)
            if (localCondition != null) {
                val args = ActionArguments(apiCondition.getArguments().all(), apiCondition.getPath())
                conditions.add(
                    ActionConditionEntry(
                        condition = localCondition,
                        arguments = args,
                        expected = apiCondition.isExpected(),
                        path = apiCondition.getPath(),
                        compiled = apiCondition.getCompiled(),
                    ),
                )
            }
        }
        val lines = ArrayList<ActionLine>(apiFlow.getLines().size)
        for (apiLine in apiFlow.getLines()) {
            lines.add(wrapLine(apiLine))
        }
        return ActionFlow(flowId, conditions, lines, flowPath)
    }

    private fun wrapLine(apiLine: ApiLine): ActionLine {
        val mechId = apiLine.getMechanism().getId()
        val args = ActionArguments(apiLine.getArguments().all(), apiLine.getPath())
        val registeredAction = ActionRegistry.action(mechId)
        val action: Action = if (registeredAction != null) {
            registeredAction
        } else {
            DeferredAction(mechId, apiLine.getPath(), args)
        }
        val steps = ArrayList<ActionTargeterStep>(apiLine.getTargeters().size)
        for (apiStep in apiLine.getTargeters()) {
            val targeterId = apiStep.getTargeter().getId()
            val localTargeter = ActionRegistry.targeter(targeterId)
            if (localTargeter != null) {
                val stepArgs = ActionArguments(apiStep.getArguments().all(), apiStep.getArguments().getPath())
                steps.add(ActionTargeterStep(localTargeter, stepArgs, apiStep.getArguments().getPath()))
            }
        }
        val apiTrigger = apiLine.getTrigger()
        val localTrigger: ActionTrigger? = if (apiTrigger == null) {
            null
        } else {
            val found = ActionRegistry.trigger(apiTrigger.getId())
            if (found != null) {
                found
            } else if (apiTrigger.getId() == "timer") {
                BuiltinTriggers.Timer
            } else {
                null
            }
        }
        val apiTriggerArgs = apiLine.getTriggerArguments()
        val triggerArgs: ActionArguments? = if (apiTriggerArgs == null) {
            null
        } else {
            ActionArguments(apiTriggerArgs.all(), apiTriggerArgs.getPath())
        }
        verifyPayloadTargeters(steps, localTrigger, apiLine.getPath())
        return ActionLine(
            action = action,
            arguments = args,
            targeters = steps,
            trigger = localTrigger,
            triggerArguments = triggerArgs,
            path = apiLine.getPath(),
            source = apiLine.getSource(),
            compiled = apiLine,
        )
    }

    /** 拒绝 `server` 流程中依赖运行期技能上下文的条目。 */
    private fun rejectSkillScopedEntries(flow: ActionFlow) {
        for (condition in flow.conditions) {
            if (condition.condition.scope == ActionScope.SKILL) {
                throw IllegalArgumentException(
                    "${condition.path} is skill-scoped and cannot run in '${ActionSpec.SERVER}' flow.",
                )
            }
        }
        for (line in flow.actions) {
            for (step in line.targeters) {
                if (step.targeter.scope == ActionScope.SKILL) {
                    throw IllegalArgumentException(
                        "${step.path} is skill-scoped and cannot run in '${ActionSpec.SERVER}' flow.",
                    )
                }
            }
        }
    }

    /** 校验事件实体选择器与触发器匹配。 */
    private fun verifyPayloadTargeters(
        targeters: List<ActionTargeterStep>,
        trigger: ActionTrigger?,
        path: String,
    ) {
        if (trigger == null) {
            return
        }
        val provided = trigger.providedTargets
        for (step in targeters) {
            val key = step.payloadKey()
            if (key == null) {
                continue
            }
            if (provided.contains(key)) {
                continue
            }
            throw IllegalArgumentException(
                "$path uses '@$key' but trigger '${trigger.id}' does not provide it; " +
                    "available: " + provided.toList().toString(),
            )
        }
    }

    private fun formatDiagnostics(path: String, result: com.gitee.action.api.model.ParseResult): String {
        val builder = StringBuilder()
        builder.append(path).append(" 解析失败: ")
        var first = true
        for (diagnostic in result.getDiagnostics()) {
            if (!diagnostic.isError()) {
                continue
            }
            if (!first) {
                builder.append("; ")
            }
            builder.append(diagnostic.getPath()).append(": ").append(diagnostic.getMessage())
            first = false
        }
        return builder.toString()
    }
}
