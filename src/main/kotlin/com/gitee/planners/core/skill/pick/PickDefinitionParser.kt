package com.gitee.planners.core.skill.pick

import com.gitee.planners.api.pick.DirectionPickDefinition
import com.gitee.planners.api.pick.EntityPickDefinition
import com.gitee.planners.api.pick.PickConfig
import com.gitee.planners.api.pick.PickDefinition
import com.gitee.planners.api.pick.PositionPickDefinition
import com.gitee.planners.module.action.query.QueryRef
import com.gitee.planners.module.action.query.QueryTemplate
import com.gitee.planners.module.action.query.QueryText

/**
 * `__option__.pick` 配置解析。
 *
 * 三种内置类型由 Planners 解析与严格校验：未知类型、缺失字段、未知字段或越界数值直接报错，不做静默降级。
 */
object PickDefinitionParser {

    /** `position` 允许的字段。 */
    private val POSITION_KEYS = setOf("type", "duration", "range", "placement", "sight")

    /** `entity` 允许的字段。 */
    private val ENTITY_KEYS = setOf("type", "duration", "range", "angle", "sight", "tolerance", "filter", "fallback")

    /** `direction` 允许的字段。 */
    private val DIRECTION_KEYS = setOf("type", "duration", "pitch")

    /**
     * 解析一个 pick 配置段。
     *
     * @param config 配置段。
     * @param path 配置路径，用于报错定位。
     * @return 不可变指向定义。
     * @throws IllegalArgumentException 配置缺失、含未知字段或数值越界时抛出。
     */
    fun parse(config: PickConfig, path: String): PickDefinition {
        val type = config.getString("type")
        if (type == null || type.isBlank()) {
            throw IllegalArgumentException("$path.type 不能为空")
        }
        val duration = readPositiveInt(config, "duration", path)
        return when (type.trim()) {
            PositionPickDefinition.TYPE -> {
                parsePosition(config, path, duration)
            }
            EntityPickDefinition.TYPE -> {
                parseEntity(config, path, duration)
            }
            DirectionPickDefinition.TYPE -> {
                parseDirection(config, path, duration)
            }
            else -> {
                throw IllegalArgumentException("$path.type 未内置：$type（可用 position / entity / direction）")
            }
        }
    }

    /**
     * 解析 `position` 类型定义。
     *
     * @param config 配置段。
     * @param path 配置路径。
     * @param duration 会话最长时长（tick）。
     * @return 位置指向定义。
     */
    private fun parsePosition(config: PickConfig, path: String, duration: Int): PickDefinition {
        rejectUnknown(config, POSITION_KEYS, path)
        val rangeRef = readRangeRef(config, path)
        val placement = config.getString("placement")
        if (placement == null || placement.isBlank()) {
            throw IllegalArgumentException("$path.placement 不能为空")
        }
        val trimmedPlacement = placement.trim()
        if (trimmedPlacement != PositionPickDefinition.PLACEMENT_SURFACE) {
            throw IllegalArgumentException("$path.placement 未内置：$placement（可用 surface）")
        }
        val sight = readBoolean(config, "sight", path)
        val staticRange = literalPositiveDouble(rangeRef)
        if (staticRange != null) {
            return PositionPickDefinition(duration, staticRange, trimmedPlacement, sight)
        }
        return DynamicRangePickDefinition(
            type = PositionPickDefinition.TYPE,
            maxDurationTicks = duration,
            rangeRef = rangeRef,
            rangePath = "$path.range",
            builder = { resolvedRange ->
                PositionPickDefinition(duration, resolvedRange, trimmedPlacement, sight)
            },
        )
    }

    /**
     * 解析 `entity` 类型定义。
     *
     * @param config 配置段。
     * @param path 配置路径。
     * @param duration 会话最长时长（tick）。
     * @return 实体指向定义。
     */
    private fun parseEntity(config: PickConfig, path: String, duration: Int): PickDefinition {
        rejectUnknown(config, ENTITY_KEYS, path)
        val rangeRef = readRangeRef(config, path)
        val angle = readPositiveDouble(config, "angle", path)
        if (angle > 180.0) {
            throw IllegalArgumentException("$path.angle 必须在 0..180 之间")
        }
        val sight = readBoolean(config, "sight", path)
        val tolerance = readOptionalNonNegativeDouble(config, "tolerance", path)
        val fallback = readFallback(config, path)
        val staticRange = literalPositiveDouble(rangeRef)
        if (staticRange != null) {
            return EntityPickDefinition(duration, staticRange, angle, sight, fallback, tolerance)
        }
        return DynamicRangePickDefinition(
            type = EntityPickDefinition.TYPE,
            maxDurationTicks = duration,
            rangeRef = rangeRef,
            rangePath = "$path.range",
            builder = { resolvedRange ->
                EntityPickDefinition(duration, resolvedRange, angle, sight, fallback, tolerance)
            },
        )
    }

    /**
     * 读取可选的兜底策略。
     *
     * @param config 配置段。
     * @param path 配置路径。
     * @return 兜底策略；未声明时返回 null。
     * @throws IllegalArgumentException 声明了未内置策略时抛出。
     */
    private fun readFallback(config: PickConfig, path: String): String? {
        if (!config.contains("fallback")) {
            return null
        }
        val raw = config.getString("fallback")
        if (raw == null) {
            throw IllegalArgumentException("$path.fallback 不能为空")
        }
        val value = raw.trim()
        if (value == EntityPickDefinition.FALLBACK_SELF) {
            return value
        }
        throw IllegalArgumentException("$path.fallback 未内置：$raw（可用 self）")
    }

    /**
     * 解析 `direction` 类型定义。
     *
     * @param config 配置段。
     * @param path 配置路径。
     * @param duration 会话最长时长（tick）。
     * @return 方向指向定义。
     */
    private fun parseDirection(config: PickConfig, path: String, duration: Int): PickDefinition {
        rejectUnknown(config, DIRECTION_KEYS, path)
        val pitch = readPositiveDouble(config, "pitch", path)
        if (pitch > 90.0) {
            throw IllegalArgumentException("$path.pitch 必须在 0..90 之间")
        }
        return DirectionPickDefinition(duration, pitch)
    }

    /**
     * 校验未知字段。
     *
     * @param config 配置段。
     * @param allowed 允许的字段集合。
     * @param path 配置路径。
     * @throws IllegalArgumentException 存在未知字段时抛出。
     */
    private fun rejectUnknown(config: PickConfig, allowed: Set<String>, path: String) {
        for (key in config.keys()) {
            if (allowed.contains(key)) {
                continue
            }
            throw IllegalArgumentException("$path 存在未知字段 '$key'，允许的字段：$allowed")
        }
    }

    /**
     * 读取必填正整数。
     *
     * @param config 配置段。
     * @param key 字段名。
     * @param path 配置路径。
     * @return 正整数值。
     * @throws IllegalArgumentException 缺失或非正时抛出。
     */
    private fun readPositiveInt(config: PickConfig, key: String, path: String): Int {
        if (!config.contains(key)) {
            throw IllegalArgumentException("$path.$key 不能为空")
        }
        val value = config.getInt(key)
        if (value <= 0) {
            throw IllegalArgumentException("$path.$key 必须大于 0")
        }
        return value
    }

    /**
     * 读取射程字段，兼容静态正数与动态查询/数值表达式。
     *
     * @param config 配置段。
     * @param path 配置路径。
     * @return 已通过语法与静态数值校验的取值引用。
     * @throws IllegalArgumentException 射程为空、非法或非正数时抛出。
     */
    private fun readRangeRef(config: PickConfig, path: String): QueryRef {
        val fieldPath = "$path.range"
        if (!config.contains("range")) {
            throw IllegalArgumentException("$fieldPath 不能为空")
        }
        val raw = config.getString("range")
        if (raw == null || raw.isBlank()) {
            throw IllegalArgumentException("$fieldPath 不能为空")
        }
        val trimmed = raw.trim()
        if (!QueryText.isWrapped(trimmed) && QueryTemplate.looksLikeTemplate(trimmed)) {
            throw IllegalArgumentException("$fieldPath 不能使用文本模板，请写数字或数值表达式：$raw")
        }
        val ref = QueryRef.parse(trimmed, fieldPath)
        if (ref.isLiteral()) {
            val number = literalPositiveDouble(ref)
            if (number == null) {
                throw IllegalArgumentException("$fieldPath 必须为有限正数或合法数值表达式：$raw")
            }
        }
        return ref
    }

    /**
     * 当取值引用为字面量且是有限正数时提取其数值。
     *
     * @param ref 已解析的取值引用。
     * @return 有限正数；动态引用或非法字面量返回 null。
     */
    private fun literalPositiveDouble(ref: QueryRef): Double? {
        if (!ref.isLiteral()) {
            return null
        }
        val literal = ref.literalValue()
        if (literal !is Number) {
            return null
        }
        val value = literal.toDouble()
        if (!value.isFinite() || value <= 0.0) {
            return null
        }
        return value
    }

    /**
     * 读取必填正小数。
     *
     * @param config 配置段。
     * @param key 字段名。
     * @param path 配置路径。
     * @return 有限正小数。
     * @throws IllegalArgumentException 缺失或非正时抛出。
     */
    private fun readPositiveDouble(config: PickConfig, key: String, path: String): Double {
        if (!config.contains(key)) {
            throw IllegalArgumentException("$path.$key 不能为空")
        }
        val value = config.getDouble(key)
        if (!value.isFinite() || value <= 0.0) {
            throw IllegalArgumentException("$path.$key 必须为有限正数")
        }
        return value
    }

    /**
     * 读取可选非负小数，未配置时返回 0.0。
     *
     * @param config 配置段。
     * @param key 字段名。
     * @param path 配置路径。
     * @return 非负有限小数。
     * @throws IllegalArgumentException 数值非法或为负时抛出。
     */
    private fun readOptionalNonNegativeDouble(config: PickConfig, key: String, path: String): Double {
        if (!config.contains(key)) {
            return 0.0
        }
        val raw = config.getString(key)
        if (raw == null || raw.isBlank()) {
            throw IllegalArgumentException("$path.$key 不能为空")
        }
        val parsed = raw.trim().toDoubleOrNull()
        if (parsed == null || !parsed.isFinite() || parsed < 0.0) {
            throw IllegalArgumentException("$path.$key 必须为有限非负数：$raw")
        }
        return parsed
    }

    /**
     * 读取必填布尔值。
     *
     * @param config 配置段。
     * @param key 字段名。
     * @param path 配置路径。
     * @return 布尔值。
     * @throws IllegalArgumentException 缺失时抛出。
     */
    private fun readBoolean(config: PickConfig, key: String, path: String): Boolean {
        if (!config.contains(key)) {
            throw IllegalArgumentException("$path.$key 不能为空")
        }
        return config.getBoolean(key)
    }
}
