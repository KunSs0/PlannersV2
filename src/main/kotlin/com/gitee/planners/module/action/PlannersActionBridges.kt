package com.gitee.planners.module.action

import com.gitee.action.api.Action as ActionFacade
import com.gitee.action.api.model.ActionArguments as ApiArguments
import com.gitee.action.api.model.ActionContext as ApiContext
import com.gitee.action.api.model.ActionOutcome as ApiOutcome
import com.gitee.action.api.model.ActionTarget as ApiTarget
import com.gitee.action.api.registry.RegistrationToken
import com.gitee.action.api.spi.ActionCondition as ApiCondition
import com.gitee.action.api.spi.ActionMechanism as ApiMechanism
import com.gitee.action.api.spi.ActionTargeter as ApiTargeter
import com.gitee.action.api.spi.ActionTrigger as ApiTrigger
import com.gitee.action.api.statement.TriggerFacts
import com.gitee.action.api.statement.TriggerKind
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * 技能动作到 Action 的适配层。
 *
 * 技能侧的业务机制、目标器、条件与触发器通过适配器注册进 Action 注册表；
 * 与 Action 内置 `core` 重名的通用条目（`message`/`command`/`log`/`delay`/`call`/`if`/
 * `timer.start`/`timer.stop`/`expr`/`chance`/`permission`/`sender`/`this`/`timer`）
 * 直接由 Action 底座承担，不再重复注册。
 */
object PlannersActionBridges {

    /** 由 Action 底座直接提供的通用机制主键，不重复桥接。 */
    private val CORE_MECHANISMS: Set<String> = setOf(
        "message",
        "title",
        "actionbar",
        "sound",
        "particle",
        "command",
        "log",
        "delay",
        "call",
        "if",
        "timer.start",
        "timer.stop",
    )

    /** 由 Action 底座直接提供的通用条件主键。 */
    private val CORE_CONDITIONS: Set<String> = setOf(
        "expr",
        "chance",
        "permission",
    )

    /** 由 Action 底座直接提供的通用目标器主键。 */
    private val CORE_TARGETERS: Set<String> = setOf(
        "sender",
        "members",
        "player",
        "nearest",
        "this",
        "actor",
    )

    /** 由 Action 底座直接提供的通用触发器主键。 */
    private val CORE_TRIGGERS: Set<String> = setOf(
        "timer",
    )

    /**
     * 判断机制主键是否属于 Action 底座内置机制。
     *
     * @param id 机制主键。
     * @return 由底座提供时返回 true。
     */
    fun isCoreMechanism(id: String): Boolean {
        val key = id.trim().lowercase(Locale.ROOT)
        return CORE_MECHANISMS.contains(key) || key.startsWith("calc.")
    }

    /**
     * 判断条件主键是否属于 Action 底座内置条件。
     *
     * @param id 条件主键。
     * @return 由底座提供时返回 true。
     */
    fun isCoreCondition(id: String): Boolean {
        return CORE_CONDITIONS.contains(id.trim().lowercase(Locale.ROOT))
    }

    /**
     * 判断目标器主键是否属于 Action 底座内置目标器。
     *
     * @param id 目标器主键。
     * @return 由底座提供时返回 true。
     */
    fun isCoreTargeter(id: String): Boolean {
        return CORE_TARGETERS.contains(id.trim().lowercase(Locale.ROOT))
    }

    /**
     * 判断触发器主键是否属于 Action 底座内置触发器。
     *
     * @param id 触发器主键。
     * @return 由底座提供时返回 true。
     */
    fun isCoreTrigger(id: String): Boolean {
        return CORE_TRIGGERS.contains(id.trim().lowercase(Locale.ROOT))
    }

    /**
     * 把技能注册表中已有的条目整体登记到 Action。
     *
     * @param owner 注册方，用于重载时撤销
     */
    fun installRegistry(owner: Any) {
        ActionRegistry.syncAllToAction(owner)
    }

    /**
     * 注册技能动作机制。
     *
     * @param delegate 技能动作
     * @param owner 注册方，用于重载时撤销
     * @return 注册令牌；若由底座提供而跳过则返回 null
     */
    fun registerMechanism(delegate: Action, owner: Any): RegistrationToken? {
        if (isCoreMechanism(delegate.id)) {
            return null
        }
        return ActionFacade.mechanisms().register(MechanismBridge(delegate), owner)
    }

    /**
     * 注册技能条件。
     *
     * @param delegate 技能条件
     * @param owner 注册方
     * @return 注册令牌；若由底座提供而跳过则返回 null
     */
    fun registerCondition(delegate: ActionCondition, owner: Any): RegistrationToken? {
        if (isCoreCondition(delegate.id)) {
            return null
        }
        return ActionFacade.conditions().register(ConditionBridge(delegate), owner)
    }

    /**
     * 注册技能目标器。
     *
     * @param delegate 技能目标器
     * @param owner 注册方
     * @return 注册令牌；若由底座提供而跳过则返回 null
     */
    fun registerTargeter(delegate: ActionTargeter, owner: Any): RegistrationToken? {
        if (isCoreTargeter(delegate.id)) {
            return null
        }
        return ActionFacade.targeters().register(TargeterBridge(delegate), owner)
    }

    /**
     * 注册技能触发器。
     *
     * @param delegate 技能触发器
     * @param owner 注册方
     * @return 注册令牌；若由底座提供而跳过则返回 null
     */
    fun registerTrigger(delegate: ActionTrigger, owner: Any): RegistrationToken? {
        if (isCoreTrigger(delegate.id)) {
            return null
        }
        return ActionFacade.triggers().register(TriggerBridge(delegate), owner)
    }

    private const val MAX_ARGUMENTS_CACHE_SIZE = 4096

    /** 按已编译 Action 参数对象缓存 Planners 侧参数视图，避免运行期重复解析。 */
    private val argumentsCache = ConcurrentHashMap<ApiArguments, ActionArguments>()

    /**
     * 清空参数转换缓存（供重载或测试使用）。
     */
    internal fun clearArgumentsCache() {
        argumentsCache.clear()
    }

    /**
     * 把 Action 参数转换为技能参数，命中缓存时直接复用不可变解析结果。
     *
     * @param arguments Action 参数
     * @return 技能参数
     */
    internal fun convert(arguments: ApiArguments): ActionArguments {
        val cached = argumentsCache[arguments]
        if (cached != null) {
            return cached
        }
        val converted = ActionArguments(arguments.all(), arguments.getPath())
        if (argumentsCache.size >= MAX_ARGUMENTS_CACHE_SIZE) {
            argumentsCache.clear()
        }
        argumentsCache[arguments] = converted
        return converted
    }

    /**
     * 过滤掉与 Action 底座冲突的别名，仅保留可安全注册的别名。
     */
    private fun safeAliases(aliases: List<String>, conflictCheck: (String) -> Boolean): List<String> {
        val result = ArrayList<String>()
        for (alias in aliases) {
            val trimmed = alias.trim().lowercase(Locale.ROOT)
            if (trimmed.isEmpty()) {
                continue
            }
            if (conflictCheck(trimmed)) {
                continue
            }
            result.add(trimmed)
        }
        return result
    }

    /**
     * 动作机制适配器。
     *
     * @property delegate 技能动作
     */
    private class MechanismBridge(private val delegate: Action) : ApiMechanism {

        override fun getId(): String {
            return delegate.id
        }

        override fun getAliases(): List<String> {
            return safeAliases(delegate.aliases) { key -> isCoreMechanism(key) }
        }

        override fun acceptsEmptyTargets(): Boolean {
            return delegate.acceptsEmptyTargets
        }

        override fun validate(arguments: ApiArguments) {
            delegate.validate(convert(arguments))
        }

        override fun execute(
            context: ApiContext,
            arguments: ApiArguments,
            targets: List<ApiTarget>,
        ): ApiOutcome {
            val baseScope = PlannersActionContexts.scopeOf(context)
            val plannersTargets = PlannersActionTargets.toPlannersAll(targets)
            if (plannersTargets.isEmpty() && !delegate.acceptsEmptyTargets) {
                return ApiOutcome.none()
            }
            val apiSpec = context.getSpec()
            val plannersSpec = PlannersActionContexts.plannersSpecOf(context)
            val scoped = if (apiSpec != null) {
                baseScope.withFlowRunner { flowId, childScope ->
                    val childContext = PlannersActionContexts.of(childScope, context.getHost(), plannersSpec)
                        .withDepth(context.getDepth() + 1)
                        .withSpec(apiSpec)
                    ActionFacade.engine().run(apiSpec, flowId, childContext)
                }.withLineTargets(plannersTargets)
            } else {
                baseScope.withLineTargets(plannersTargets)
            }
            delegate.execute(scoped, convert(arguments), plannersTargets)
            return ApiOutcome.none()
        }
    }

    /**
     * 条件适配器。
     *
     * @property delegate 技能条件
     */
    private class ConditionBridge(private val delegate: ActionCondition) : ApiCondition {

        override fun getId(): String {
            return delegate.id
        }

        override fun getAliases(): List<String> {
            return safeAliases(delegate.aliases) { key -> isCoreCondition(key) }
        }

        override fun validate(arguments: ApiArguments) {
            delegate.validate(convert(arguments))
        }

        override fun compile(arguments: ApiArguments): Any? {
            return delegate.compile(convert(arguments))
        }

        override fun test(context: ApiContext, arguments: ApiArguments, compiled: Any?): Boolean {
            return delegate.test(PlannersActionContexts.scopeOf(context), convert(arguments), compiled)
        }
    }

    /**
     * 目标器适配器。
     *
     * @property delegate 技能目标器
     */
    private class TargeterBridge(private val delegate: ActionTargeter) : ApiTargeter {

        override fun getId(): String {
            return delegate.id
        }

        override fun getAliases(): List<String> {
            return safeAliases(delegate.aliases) { key -> isCoreTargeter(key) }
        }

        override fun isSource(): Boolean {
            return PlannersActionSources.isSource(delegate.id) || delegate.acceptsEmptyInput
        }

        override fun acceptsEmptyInput(): Boolean {
            return delegate.acceptsEmptyInput
        }

        override fun validate(arguments: ApiArguments) {
            delegate.validate(convert(arguments))
        }

        override fun resolve(
            context: ApiContext,
            arguments: ApiArguments,
            input: List<ApiTarget>,
        ): List<ApiTarget> {
            val resolved = delegate.resolve(
                PlannersActionContexts.scopeOf(context),
                convert(arguments),
                PlannersActionTargets.toPlannersAll(input),
            )
            return PlannersActionTargets.toActionAll(resolved)
        }
    }

    /**
     * 触发器适配器。
     *
     * @property delegate 技能触发器
     */
    private class TriggerBridge(private val delegate: ActionTrigger) : ApiTrigger {

        override fun getId(): String {
            return delegate.id
        }

        override fun getAliases(): List<String> {
            return safeAliases(delegate.aliases) { key -> isCoreTrigger(key) }
        }

        override fun getKind(): TriggerKind {
            if (PlannersActionSources.isTimer(delegate.id) || delegate.id == BuiltinTriggers.Timer.id) {
                return TriggerKind.TIMER
            }
            return TriggerKind.EVENT
        }

        override fun validate(arguments: ApiArguments) {
            delegate.validate(convert(arguments))
        }

        override fun matches(context: ApiContext, arguments: ApiArguments, facts: TriggerFacts): Boolean {
            return delegate.matches(PlannersActionContexts.scopeOf(context), convert(arguments))
        }

        override fun getProvidedTargets(): Set<String> {
            return delegate.providedTargets
        }

        override fun getInterval(arguments: ApiArguments): Int? {
            return delegate.interval(convert(arguments))
        }

        override fun getIdentifier(arguments: ApiArguments): String? {
            return delegate.identifier(convert(arguments))
        }

        override fun getDelay(arguments: ApiArguments): Int {
            return delegate.delay(convert(arguments))
        }

        override fun getTimes(arguments: ApiArguments): Int {
            return delegate.times(convert(arguments))
        }
    }
}
