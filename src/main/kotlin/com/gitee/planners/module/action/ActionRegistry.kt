package com.gitee.planners.module.action

import com.gitee.action.api.Action as ActionFacade
import com.gitee.action.api.registry.RegistrationToken
import com.gitee.planners.module.action.rule.FilterRules
import java.util.Locale

/**
 * 技能动作、条件、目标器与触发器的统一注册门面。
 *
 * 兼容外部插件与 Nova 脚本对 `com.gitee.planners.module.action.ActionRegistry` 的调用，
 * 同时将所有非底座保留条目实时桥接同步至前置插件 `Action` 的底层注册表，
 * 由 `Action` 引擎统一承担解析、校验与执行。
 */
object ActionRegistry {

    private val actions = LinkedHashMap<String, Action>()

    private val conditions = LinkedHashMap<String, ActionCondition>()

    private val targeters = LinkedHashMap<String, ActionTargeter>()

    private val triggers = LinkedHashMap<String, ActionTrigger>()

    /** 已同步到 Action 底座的令牌表（按类别+小写主键索引），便于覆盖与重置时撤销。 */
    private val mechanismTokens = LinkedHashMap<String, RegistrationToken>()

    private val conditionTokens = LinkedHashMap<String, RegistrationToken>()

    private val targeterTokens = LinkedHashMap<String, RegistrationToken>()

    private val triggerTokens = LinkedHashMap<String, RegistrationToken>()

    /**
     * 外部插件注册的条目，按所有者分组。
     *
     * 每个所有者持有撤销自己条目的动作，插件停用时整体撤销，避免重载后残留旧实例。
     */
    private val externalOwners = LinkedHashMap<Any, MutableList<() -> Unit>>()

    private var installed = false

    /** 延迟绑定的动作引用，按配置路径去重。 */
    private val deferred = LinkedHashMap<String, DeferredAction>()

    /**
     * 安装全部内置条目；重复调用不会重复注册。
     */
    @Synchronized
    fun install() {
        if (installed) {
            return
        }
        installed = true
        if (ActionFacade.isInstalled()) {
            PlannersActionScopes.install("planners")
            PlannersQueryRoots.install("planners")
        }
        ActionBuiltins.install()
    }

    /**
     * 清空并重新安装内置条目，供测试隔离使用。
     */
    @Synchronized
    fun resetToBuiltins() {
        clearDeferred()
        revokeAllBridgeTokens()
        externalOwners.clear()
        actions.clear()
        conditions.clear()
        targeters.clear()
        triggers.clear()
        FilterRules.reset()
        installed = false
        install()
    }

    /**
     * 将当前全部已注册的技能侧条目同步到 Action 底座（幂等）。
     *
     * @param owner 注册方标识。
     */
    @Synchronized
    fun syncAllToAction(owner: Any) {
        if (!ActionFacade.isInstalled()) {
            return
        }
        install()
        val seenActions = LinkedHashSet<Action>(actions.values)
        for (action in seenActions) {
            syncActionToFacade(action, owner)
        }
        val seenConditions = LinkedHashSet<ActionCondition>(conditions.values)
        for (condition in seenConditions) {
            syncConditionToFacade(condition, owner)
        }
        val seenTargeters = LinkedHashSet<ActionTargeter>(targeters.values)
        for (targeter in seenTargeters) {
            syncTargeterToFacade(targeter, owner)
        }
        val seenTriggers = LinkedHashSet<ActionTrigger>(triggers.values)
        for (trigger in seenTriggers) {
            syncTriggerToFacade(trigger, owner)
        }
    }

    /**
     * 按主键或别名查找动作。
     *
     * @param id 动作主键或别名。
     * @return 动作实现；未注册时返回 null。
     */
    fun action(id: String): Action? {
        install()
        return actions[id.trim().lowercase(Locale.ROOT)]
    }

    /**
     * 按主键或别名查找条件。
     *
     * @param id 条件主键或别名。
     * @return 条件实现；未注册时返回 null。
     */
    fun condition(id: String): ActionCondition? {
        install()
        return conditions[id.trim().lowercase(Locale.ROOT)]
    }

    /**
     * 按主键或别名查找目标器。
     *
     * @param id 目标器主键或别名。
     * @return 目标器实现；未注册时返回 null。
     */
    fun targeter(id: String): ActionTargeter? {
        install()
        return targeters[id.trim().lowercase(Locale.ROOT)]
    }

    /**
     * 按主键或别名查找触发器。
     *
     * @param id 触发器主键或别名。
     * @return 触发器实现；未注册时返回 null。
     */
    fun trigger(id: String): ActionTrigger? {
        install()
        return triggers[id.trim().lowercase(Locale.ROOT)]
    }

    /**
     * 登记一条延迟绑定的动作引用。
     *
     * @param id 动作主键。
     * @param path 配置路径。
     * @param arguments 解析得到的参数。
     * @return 延迟绑定的动作引用。
     */
    fun defer(id: String, path: String, arguments: ActionArguments): DeferredAction {
        val existing = deferred[path]
        if (existing != null) {
            return existing
        }
        val created = DeferredAction(id, path, arguments)
        deferred[path] = created
        return created
    }

    /**
     * 启动后校验所有延迟绑定的动作引用（同时汇总 Action 底层未解析条目）。
     *
     * @return 无法解析的条目，每项形如 `路径 -> 动作主键`。
     */
    fun verifyDeferred(): List<String> {
        val unresolved = LinkedHashSet<String>()
        for (binding in deferred.values) {
            val action = action(binding.id)
            if (action == null) {
                unresolved.add(binding.path + " -> " + binding.id)
                continue
            }
            action.validate(binding.arguments)
        }
        if (ActionFacade.isInstalled()) {
            val bindings = ActionFacade.verifyDeferred()
            for (binding in bindings) {
                unresolved.add(binding.toString())
            }
        }
        return ArrayList(unresolved)
    }

    /** 清空延迟绑定登记。 */
    private fun clearDeferred() {
        deferred.clear()
    }

    /**
     * 注册动作并同步至 Action 底座。
     *
     * @param action 动作实现。
     */
    @Synchronized
    fun register(action: Action) {
        install()
        for (alias in action.aliases) {
            val key = alias.trim().lowercase(Locale.ROOT)
            if (key.isNotEmpty()) {
                actions[key] = action
            }
        }
        actions[action.id.trim().lowercase(Locale.ROOT)] = action
        syncActionToFacade(action, this)
    }

    /**
     * 注册条件并同步至 Action 底座。
     *
     * @param condition 条件实现。
     */
    @Synchronized
    fun register(condition: ActionCondition) {
        install()
        for (alias in condition.aliases) {
            val key = alias.trim().lowercase(Locale.ROOT)
            if (key.isNotEmpty()) {
                conditions[key] = condition
            }
        }
        conditions[condition.id.trim().lowercase(Locale.ROOT)] = condition
        syncConditionToFacade(condition, this)
    }

    /**
     * 注册目标器并同步至 Action 底座。
     *
     * @param targeter 目标器实现。
     */
    @Synchronized
    fun register(targeter: ActionTargeter) {
        install()
        for (alias in targeter.aliases) {
            val key = alias.trim().lowercase(Locale.ROOT)
            if (key.isNotEmpty()) {
                targeters[key] = targeter
            }
        }
        targeters[targeter.id.trim().lowercase(Locale.ROOT)] = targeter
        syncTargeterToFacade(targeter, this)
    }

    /**
     * 注册触发器并同步至 Action 底座。
     *
     * @param trigger 触发器实现。
     */
    @Synchronized
    fun register(trigger: ActionTrigger) {
        install()
        for (alias in trigger.aliases) {
            val key = alias.trim().lowercase(Locale.ROOT)
            if (key.isNotEmpty()) {
                triggers[key] = trigger
            }
        }
        triggers[trigger.id.trim().lowercase(Locale.ROOT)] = trigger
        syncTriggerToFacade(trigger, this)
    }

    /**
     * 由外部插件注册动作，登记到所有者名下并同步至 Action 底座。
     *
     * @param owner 注册方，通常是插件实例。
     * @param action 动作实现。
     */
    @Synchronized
    fun registerExternal(owner: Any, action: Action) {
        install()
        for (alias in action.aliases) {
            val key = alias.trim().lowercase(Locale.ROOT)
            if (key.isNotEmpty()) {
                actions[key] = action
            }
        }
        actions[action.id.trim().lowercase(Locale.ROOT)] = action
        val token = syncActionToFacade(action, owner)
        track(owner) {
            removeAction(action, token)
        }
    }

    /**
     * 由外部插件注册条件并同步至 Action 底座。
     *
     * @param owner 注册方。
     * @param condition 条件实现。
     */
    @Synchronized
    fun registerExternal(owner: Any, condition: ActionCondition) {
        install()
        for (alias in condition.aliases) {
            val key = alias.trim().lowercase(Locale.ROOT)
            if (key.isNotEmpty()) {
                conditions[key] = condition
            }
        }
        conditions[condition.id.trim().lowercase(Locale.ROOT)] = condition
        val token = syncConditionToFacade(condition, owner)
        track(owner) {
            removeCondition(condition, token)
        }
    }

    /**
     * 由外部插件注册目标器并同步至 Action 底座。
     *
     * @param owner 注册方。
     * @param targeter 目标器实现。
     */
    @Synchronized
    fun registerExternal(owner: Any, targeter: ActionTargeter) {
        install()
        for (alias in targeter.aliases) {
            val key = alias.trim().lowercase(Locale.ROOT)
            if (key.isNotEmpty()) {
                targeters[key] = targeter
            }
        }
        targeters[targeter.id.trim().lowercase(Locale.ROOT)] = targeter
        val token = syncTargeterToFacade(targeter, owner)
        track(owner) {
            removeTargeter(targeter, token)
        }
    }

    /**
     * 由外部插件注册触发器并同步至 Action 底座。
     *
     * @param owner 注册方。
     * @param trigger 触发器实现。
     */
    @Synchronized
    fun registerExternal(owner: Any, trigger: ActionTrigger) {
        install()
        for (alias in trigger.aliases) {
            val key = alias.trim().lowercase(Locale.ROOT)
            if (key.isNotEmpty()) {
                triggers[key] = trigger
            }
        }
        triggers[trigger.id.trim().lowercase(Locale.ROOT)] = trigger
        val token = syncTriggerToFacade(trigger, owner)
        track(owner) {
            removeTrigger(trigger, token)
        }
    }

    /**
     * 撤销某个所有者注册的全部条目（同步撤销 Action 底座注册令牌）。
     *
     * @param owner 注册方。
     */
    @Synchronized
    fun unregisterAll(owner: Any) {
        val pending = externalOwners.remove(owner)
        if (pending == null) {
            return
        }
        for (removal in pending) {
            removal()
        }
    }

    /**
     * 返回当前已登记的外部所有者数量，用于诊断输出。
     *
     * @return 所有者数量。
     */
    fun externalOwnerCount(): Int {
        return externalOwners.size
    }

    /** 登记一项撤销动作。 */
    @Synchronized
    private fun track(owner: Any, removal: () -> Unit) {
        val list = externalOwners[owner]
        if (list == null) {
            externalOwners[owner] = mutableListOf(removal)
            return
        }
        list.add(removal)
    }

    private fun syncActionToFacade(action: Action, owner: Any): RegistrationToken? {
        if (!ActionFacade.isInstalled() || PlannersActionBridges.isCoreMechanism(action.id)) {
            return null
        }
        revokeConflictingTokens(mechanismTokens, action.id, action.aliases)
        val token = PlannersActionBridges.registerMechanism(action, owner)
        if (token != null) {
            storeTokens(mechanismTokens, action.id, action.aliases, token)
        }
        return token
    }

    private fun syncConditionToFacade(condition: ActionCondition, owner: Any): RegistrationToken? {
        if (!ActionFacade.isInstalled() || PlannersActionBridges.isCoreCondition(condition.id)) {
            return null
        }
        revokeConflictingTokens(conditionTokens, condition.id, condition.aliases)
        val token = PlannersActionBridges.registerCondition(condition, owner)
        if (token != null) {
            storeTokens(conditionTokens, condition.id, condition.aliases, token)
        }
        return token
    }

    private fun syncTargeterToFacade(targeter: ActionTargeter, owner: Any): RegistrationToken? {
        if (!ActionFacade.isInstalled() || PlannersActionBridges.isCoreTargeter(targeter.id)) {
            return null
        }
        revokeConflictingTokens(targeterTokens, targeter.id, targeter.aliases)
        val token = PlannersActionBridges.registerTargeter(targeter, owner)
        if (token != null) {
            storeTokens(targeterTokens, targeter.id, targeter.aliases, token)
        }
        return token
    }

    private fun syncTriggerToFacade(trigger: ActionTrigger, owner: Any): RegistrationToken? {
        if (!ActionFacade.isInstalled() || PlannersActionBridges.isCoreTrigger(trigger.id)) {
            return null
        }
        revokeConflictingTokens(triggerTokens, trigger.id, trigger.aliases)
        val token = PlannersActionBridges.registerTrigger(trigger, owner)
        if (token != null) {
            storeTokens(triggerTokens, trigger.id, trigger.aliases, token)
        }
        return token
    }

    private fun revokeConflictingTokens(
        store: MutableMap<String, RegistrationToken>,
        id: String,
        aliases: List<String>,
    ) {
        val keys = collectNormalizedKeys(id, aliases)
        val tokensToRevoke = LinkedHashSet<RegistrationToken>()
        for (key in keys) {
            val existing = store.remove(key)
            if (existing != null) {
                tokensToRevoke.add(existing)
            }
        }
        for (token in tokensToRevoke) {
            token.revoke()
        }
    }

    private fun storeTokens(
        store: MutableMap<String, RegistrationToken>,
        id: String,
        aliases: List<String>,
        token: RegistrationToken,
    ) {
        for (key in collectNormalizedKeys(id, aliases)) {
            store[key] = token
        }
    }

    private fun revokeAllBridgeTokens() {
        val all = LinkedHashSet<RegistrationToken>()
        all.addAll(mechanismTokens.values)
        all.addAll(conditionTokens.values)
        all.addAll(targeterTokens.values)
        all.addAll(triggerTokens.values)
        mechanismTokens.clear()
        conditionTokens.clear()
        targeterTokens.clear()
        triggerTokens.clear()
        for (token in all) {
            token.revoke()
        }
    }

    private fun collectNormalizedKeys(id: String, aliases: List<String>): Set<String> {
        val result = LinkedHashSet<String>()
        val mainKey = id.trim().lowercase(Locale.ROOT)
        if (mainKey.isNotEmpty()) {
            result.add(mainKey)
        }
        for (alias in aliases) {
            val key = alias.trim().lowercase(Locale.ROOT)
            if (key.isNotEmpty()) {
                result.add(key)
            }
        }
        return result
    }

    /** 撤销一个动作的全部键及对应 Action 令牌。 */
    private fun removeAction(action: Action, token: RegistrationToken?) {
        for (key in collectNormalizedKeys(action.id, action.aliases)) {
            if (actions[key] === action) {
                actions.remove(key)
            }
            if (token != null && mechanismTokens[key] === token) {
                mechanismTokens.remove(key)
            }
        }
        if (token != null) {
            token.revoke()
        }
    }

    /** 撤销一个条件的全部键及对应 Action 令牌。 */
    private fun removeCondition(condition: ActionCondition, token: RegistrationToken?) {
        for (key in collectNormalizedKeys(condition.id, condition.aliases)) {
            if (conditions[key] === condition) {
                conditions.remove(key)
            }
            if (token != null && conditionTokens[key] === token) {
                conditionTokens.remove(key)
            }
        }
        if (token != null) {
            token.revoke()
        }
    }

    /** 撤销一个目标器的全部键及对应 Action 令牌。 */
    private fun removeTargeter(targeter: ActionTargeter, token: RegistrationToken?) {
        for (key in collectNormalizedKeys(targeter.id, targeter.aliases)) {
            if (targeters[key] === targeter) {
                targeters.remove(key)
            }
            if (token != null && targeterTokens[key] === token) {
                targeterTokens.remove(key)
            }
        }
        if (token != null) {
            token.revoke()
        }
    }

    /** 撤销一个触发器的全部键及对应 Action 令牌。 */
    private fun removeTrigger(trigger: ActionTrigger, token: RegistrationToken?) {
        for (key in collectNormalizedKeys(trigger.id, trigger.aliases)) {
            if (triggers[key] === trigger) {
                triggers.remove(key)
            }
            if (token != null && triggerTokens[key] === token) {
                triggerTokens.remove(key)
            }
        }
        if (token != null) {
            token.revoke()
        }
    }

    /**
     * 返回全部动作主键，按注册顺序。
     *
     * @return 主键集合。
     */
    fun actionIds(): Set<String> {
        install()
        val result = LinkedHashSet<String>()
        for (action in actions.values) {
            result.add(action.id)
        }
        return result
    }

    /**
     * 返回全部条件主键，按注册顺序。
     *
     * @return 主键集合。
     */
    fun conditionIds(): Set<String> {
        install()
        val result = LinkedHashSet<String>()
        for (condition in conditions.values) {
            result.add(condition.id)
        }
        return result
    }

    /**
     * 返回全部目标器主键，按注册顺序。
     *
     * @return 主键集合。
     */
    fun targeterIds(): Set<String> {
        install()
        val result = LinkedHashSet<String>()
        for (targeter in targeters.values) {
            result.add(targeter.id)
        }
        return result
    }

    /**
     * 返回全部触发器主键，按注册顺序。
     *
     * @return 主键集合。
     */
    fun triggerIds(): Set<String> {
        install()
        val result = LinkedHashSet<String>()
        for (trigger in triggers.values) {
            result.add(trigger.id)
        }
        return result
    }
}
