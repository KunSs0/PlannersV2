package com.gitee.planners.module.action

import com.gitee.action.api.Action
import com.gitee.action.api.policy.ActionDialect
import com.gitee.action.api.policy.ActionProfile
import com.gitee.action.api.policy.UnknownIdPolicy
import com.gitee.action.api.scope.BasicScope
import com.gitee.action.api.value.ValueProfiles
import com.gitee.action.api.value.ValueScopes

/**
 * 技能动作作用域。
 *
 * 一个作用域承载全部技能动作：目标器链、触发派发与条件判断都在同一域内，
 * 因此策略一次性覆盖深度、空目标、未知条目与触发器开关；
 * 数值求值使用独立的 [VALUE] 作用域，与常规技能动作隔离。
 */
object PlannersActionScopes {

    /** 技能动作作用域标识。 */
    const val SKILL = "planners:skill"

    /** 数值求值作用域标识（继承 `action:value`）。 */
    const val VALUE = "planners:value"

    /**
     * 技能动作语法方言：允许驼峰与下划线流程名、目标器链与触发器。
     */
    val DIALECT: ActionDialect = ActionDialect.builder()
        .acceptLineList(true)
        .acceptRootBlock(true)
        .acceptFlowTable(true)
        .acceptSingleLine(false)
        .acceptEnableKey(false)
        .allowTargeter(true)
        .allowTrigger(true)
        .flowIdPattern("[A-Za-z_][A-Za-z0-9_.-]*")
        .build()

    /**
     * 注册作用域。
     *
     * @param owner 注册方，通常是插件实例
     */
    fun install(owner: Any) {
        val scopes = Action.scopes()
        if (scopes.get(SKILL) == null) {
            scopes.register(
                BasicScope.builder(SKILL)
                    .owner("planners")
                    .profile(profile())
                    .build()
            )
        }
        installValueScope(owner)
    }

    /**
     * 注册数值求值作用域与专用 `level` 取值根（幂等）。
     *
     * @param owner 注册方
     */
    fun installValueScope(owner: Any) {
        val scopes = Action.scopes()
        if (scopes.get(VALUE) == null) {
            scopes.register(
                BasicScope.builder(VALUE)
                    .parent(ValueScopes.BASE)
                    .owner("planners")
                    .profile(ValueProfiles.strict())
                    .build()
            )
        }
        if (Action.values().get(PlannersLevelValueRoot.ID) == null) {
            Action.values().register(PlannersLevelValueRoot(), owner)
        }
    }

    /**
     * 技能域策略。
     *
     * 深度沿用技能历史的 16，空目标即跳过本行，外部插件晚于本插件注册的动作先留延迟绑定，
     * 命名流程允许由宿主按名直调，允许事件载荷裸变量与 `delay + call` 自循环。
     *
     * @return 策略
     */
    private fun profile(): ActionProfile {
        return ActionProfile.builder()
            .maxDepth(16)
            .emptyTargets(com.gitee.action.api.policy.EmptyTargets.SKIP_LINE)
            .defaultTargeter("sender")
            .allowUnreachableFlows(true)
            .unknownId(UnknownIdPolicy.DEFER)
            .strictTargeterChain(false)
            .strictValueRoots(false)
            .allowCyclicFlows(true)
            .build()
    }
}
