package com.gitee.planners.module.action

import com.gitee.action.api.model.ActionContext
import com.gitee.action.api.scope.AttributeKey
import com.gitee.action.api.scope.Visibility
import com.gitee.action.api.spi.ValueRoot

/**
 * 技能数值求值专用的迭代等级取值根（`level`）。
 *
 * 仅在 [PlannersActionScopes.VALUE] 作用域内可见，供技能点等按等级迭代求值的配置读取当前等级。
 */
class PlannersLevelValueRoot : ValueRoot {

    override fun getId(): String {
        return ID
    }

    override fun getAliases(): List<String> {
        return listOf(ID)
    }

    override fun getVisibility(): Visibility {
        return Visibility.SCOPED
    }

    override fun getScopes(): Set<String> {
        return SCOPES
    }

    override fun resolve(path: String, context: ActionContext): Any? {
        if (path.isNotEmpty()) {
            throw IllegalArgumentException("level 取值根不支持子路径 'level.$path'")
        }
        val level = context.getAttributes().get(LEVEL_KEY)
        if (level == null) {
            throw IllegalStateException("planners:value 上下文缺少迭代等级属性")
        }
        return level
    }

    companion object {

        /** 取值根主键。 */
        const val ID = "level"

        /** 上下文类型袋键：当前正在计算的等级。 */
        val LEVEL_KEY = AttributeKey<Int>("planners.value.level")

        private val SCOPES = setOf(PlannersActionScopes.VALUE)
    }
}
