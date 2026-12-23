package com.gitee.planners.module.action

import com.gitee.action.api.model.ActionSource
import taboolib.library.configuration.ConfigurationSection

/**
 * 将技能与状态配置节点（TabooLib [ConfigurationSection]、`Map` 或顶层行列表）适配为 [ActionSource]。
 *
 * 顶层动作行列表与顶层 `conditions`/`actions` 块统一按 [defaultFlow] 包装成流程表，
 * 以便统一走 `Action.parse` 与流程表引用校验。
 */
class PlannersActionSource private constructor(
    private val map: Map<String, Any?>,
) : ActionSource {

    override fun keys(): Set<String> {
        return map.keys
    }

    override fun scalar(key: String): String? {
        val value = map[key]
        if (value == null || value is ConfigurationSection || value is Map<*, *> || value is List<*>) {
            return null
        }
        return value.toString()
    }

    override fun scalars(key: String): List<String>? {
        val value = map[key]
        if (value !is List<*>) {
            return null
        }
        val result = ArrayList<String>(value.size)
        for (item in value) {
            if (item !is String) {
                throw IllegalArgumentException("$key must be a list of strings.")
            }
            result.add(item)
        }
        return result
    }

    override fun section(key: String): ActionSource? {
        val value = map[key]
        if (value is ConfigurationSection) {
            return fromSection(value)
        }
        if (value is Map<*, *>) {
            return fromMap(value)
        }
        return null
    }

    override fun bool(key: String, fallback: Boolean): Boolean {
        val value = map[key]
        if (value == null) {
            return fallback
        }
        if (value is Boolean) {
            return value
        }
        val text = value.toString().trim()
        if (text.equals("true", true)) {
            return true
        }
        if (text.equals("false", true)) {
            return false
        }
        throw IllegalArgumentException("$key must be true or false, got '$text'.")
    }

    companion object {

        /**
         * 从技能 `action` 原始节点构造 [ActionSource]。
         *
         * @param raw 原始节点，可为行列表或 [ConfigurationSection]。
         * @param path 配置路径，用于错误信息。
         * @param defaultFlow 行列表或顶层块对应的默认流程名。
         * @return 适配后的配置源。
         */
        fun ofActionNode(raw: Any, path: String, defaultFlow: String): ActionSource {
            if (raw is List<*>) {
                if (raw.isEmpty()) {
                    throw IllegalArgumentException("$path cannot be empty.")
                }
                val wrapped = LinkedHashMap<String, Any?>()
                wrapped[defaultFlow] = raw
                return PlannersActionSource(wrapped)
            }
            if (raw is ConfigurationSection) {
                if (isFlowBlock(raw)) {
                    val wrapped = LinkedHashMap<String, Any?>()
                    wrapped[defaultFlow] = raw
                    return PlannersActionSource(wrapped)
                }
                return fromSection(raw)
            }
            if (raw is Map<*, *>) {
                val mapped = toStringMap(raw)
                if (isFlowBlockKeys(mapped.keys)) {
                    val wrapped = LinkedHashMap<String, Any?>()
                    wrapped[defaultFlow] = mapped
                    return PlannersActionSource(wrapped)
                }
                return PlannersActionSource(mapped)
            }
            throw IllegalArgumentException("$path must be an action flow object or an action line list.")
        }

        /**
         * 从命名流程配置节构造 [ActionSource]，可按白名单筛选流程名。
         *
         * @param section 配置节。
         * @param keys 仅保留这些流程名；为空集合时保留全部。
         * @return 适配后的配置源。
         */
        fun ofNamedFlows(section: ConfigurationSection, keys: Set<String>): ActionSource {
            val result = LinkedHashMap<String, Any?>()
            for (key in section.getKeys(false)) {
                if (keys.isNotEmpty() && !keys.contains(key)) {
                    continue
                }
                result[key] = section.get(key)
            }
            return PlannersActionSource(result)
        }

        private fun fromSection(section: ConfigurationSection): PlannersActionSource {
            val result = LinkedHashMap<String, Any?>()
            for (key in section.getKeys(false)) {
                result[key] = section.get(key)
            }
            return PlannersActionSource(result)
        }

        private fun fromMap(raw: Map<*, *>): PlannersActionSource {
            return PlannersActionSource(toStringMap(raw))
        }

        private fun toStringMap(raw: Map<*, *>): LinkedHashMap<String, Any?> {
            val result = LinkedHashMap<String, Any?>()
            for (entry in raw.entries) {
                val key = entry.key
                if (key != null) {
                    result[key.toString()] = entry.value
                }
            }
            return result
        }

        private fun isFlowBlock(section: ConfigurationSection): Boolean {
            return isFlowBlockKeys(section.getKeys(false))
        }

        private fun isFlowBlockKeys(keys: Set<String>): Boolean {
            for (key in keys) {
                val normalized = key.trim().lowercase(java.util.Locale.ROOT)
                if (normalized == "conditions" || normalized == "actions") {
                    return true
                }
            }
            return false
        }
    }
}
