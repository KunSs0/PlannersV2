package com.gitee.planners.module.action

import com.gitee.planners.core.config.ImmutableSkill
import com.gitee.planners.core.config.ImmutableVariable
import com.gitee.planners.module.action.query.QueryScope
import java.util.Locale

/**
 * 技能变量的按需惰性求值器。
 *
 * 在单次查询作用域内缓存已求值的技能变量，避免重复计算；
 * 同时按需触发，确保 `hook.attributes` 只引用基础等级变量时不误触发依赖 `attr.*` 的战斗变量，
 * 并检测循环依赖避免栈溢出。
 *
 * @property skill 当前技能定义。
 * @property scopeFactory 构建技能变量求值用上下文的工厂；接收本求值器提供的读取函数。
 */
internal class SkillVariableEvaluator(
    private val skill: ImmutableSkill,
    scopeFactory: ((String) -> Any?) -> QueryScope,
) {

    private val cache = LinkedHashMap<String, Any?>()

    private val evaluating = LinkedHashSet<String>()

    private val evalScope: QueryScope

    init {
        evalScope = scopeFactory { name -> resolve(name) }
    }

    /**
     * 按变量名读取技能变量值，优先精确匹配，其次大小写不敏感匹配。
     *
     * @param name 变量名。
     * @return 求值结果；未声明时返回 null。
     * @throws IllegalStateException 检测到变量循环引用时抛出。
     */
    fun resolve(name: String): Any? {
        val variable = findVariable(name)
        if (variable == null) {
            return null
        }
        val key = variable.id
        if (cache.containsKey(key)) {
            return cache[key]
        }
        if (!evaluating.add(key)) {
            val chain = evaluating.joinToString(" -> ") + " -> " + key
            throw IllegalStateException("Skill '${skill.id}' variable cycle detected: $chain")
        }
        try {
            val value = variable.evaluate(evalScope)
            cache[key] = value
            return value
        } finally {
            evaluating.remove(key)
        }
    }

    /**
     * 在当前技能的预设变量表中查找目标变量。
     *
     * @param name 请求的变量名。
     * @return 命中的变量定义；不存在时返回 null。
     */
    private fun findVariable(name: String): ImmutableVariable? {
        val exact = skill.immutableVariables[name]
        if (exact != null) {
            return exact
        }
        val lowered = name.lowercase(Locale.ROOT)
        for (entry in skill.immutableVariables) {
            if (entry.key.lowercase(Locale.ROOT) == lowered) {
                return entry.value
            }
        }
        return null
    }
}
