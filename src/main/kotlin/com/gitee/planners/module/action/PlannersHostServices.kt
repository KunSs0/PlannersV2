package com.gitee.planners.module.action

import com.gitee.action.api.model.ActionContext
import com.gitee.action.api.model.ActionTarget
import com.gitee.action.api.spi.HostServices
import com.gitee.action.api.spi.ScheduledHandle
import org.bukkit.entity.Player
import org.bukkit.plugin.Plugin
import taboolib.common.platform.function.warning
import java.util.Locale

/**
 * 技能动作的宿主服务。
 *
 * 延迟任务沿用技能侧原有的调度器与代际语义：重载或停服后旧续体在真正执行前失效。
 * 同时向引擎提供带目标器 `call` 的技能作用域派生与裸变量解析。
 *
 * @property plugin 可选插件实例，用于日志输出；为空时走 TabooLib warning
 * @property ownerKey 定时器命名空间键；按施法者传入，使同一技能对不同玩家的定时器互不覆盖
 * @property sender 可选施法者玩家，用于定时器活性判断（离线或死亡自动失效）
 */
class PlannersHostServices(
    private val plugin: Plugin? = null,
    private val ownerKey: Any = Any(),
    private val sender: Player? = null,
) : HostServices {

    override fun schedule(delayTicks: Long, task: Runnable): ScheduledHandle {
        if (!ActionScheduler.isInstalled()) {
            throw IllegalStateException("Action uses delay/timer but no scheduler is installed.")
        }
        val generation = ActionScheduler.currentGeneration()
        val scheduled = ActionScheduler.schedule(delayTicks, generation, Runnable { task.run() })
        return ScheduledHandle { scheduled.cancel() }
    }

    override fun getOwnerKey(): Any {
        return ownerKey
    }

    override fun isActive(): Boolean {
        // 代际校验由 ActionScheduler 在续体执行前完成；单次同步/死亡事件派发不因实体状态中止。
        return true
    }

    override fun warn(path: String, message: String) {
        val currentPlugin = plugin
        if (currentPlugin != null) {
            currentPlugin.logger.warning(path + " " + message)
            return
        }
        warning(path + " " + message)
    }

    override fun withCallTarget(context: ActionContext, target: ActionTarget): ActionContext {
        val scope = PlannersActionContexts.scopeOf(context)
        val location = target.getLocation()
        if (location != null) {
            return PlannersActionContexts.withScope(context, scope.withTarget(location), target)
        }
        val player = target.getPlayer()
        if (player != null) {
            if (scope.sender == null) {
                val plannersSpec = PlannersActionContexts.plannersSpecOf(context)
                if (plannersSpec != null) {
                    val childCaster = if (scope.caster == null) {
                        player
                    } else {
                        scope.caster
                    }
                    val rebuilt = ActionRunner.playerScopeFactory(plannersSpec, player, scope.payload, childCaster)
                        .withTarget(player)
                    return PlannersActionContexts.withScope(context, rebuilt, target)
                }
            }
            return PlannersActionContexts.withScope(context, scope.withTarget(player), target)
        }
        val entity = target.getEntity()
        if (entity != null) {
            return PlannersActionContexts.withScope(context, scope.withTarget(entity), target)
        }
        return context.withOrigin(target)
    }

    override fun resolveBareValue(name: String, context: ActionContext): Any? {
        val scope = PlannersActionContexts.scopeOf(context)
        if (scope.variables.containsKey(name)) {
            return scope.variables[name]
        }
        val lower = name.lowercase(Locale.ROOT)
        if (scope.variables.containsKey(lower)) {
            return scope.variables[lower]
        }
        if (scope.payload.containsKey(name)) {
            return scope.payload[name]
        }
        if (scope.payload.containsKey(lower)) {
            return scope.payload[lower]
        }
        val skill = scope.skill
        if (skill != null && (lower == "level" || lower == "id" || lower == "name")) {
            return scope.skillFieldReader(skill, lower)
        }
        return scope.skillVariableReader(name)
    }
}
