package com.gitee.planners.core.skill.pick

import com.gitee.planners.api.pick.EntityPickDefinition
import com.gitee.planners.api.pick.PickDefinition
import com.gitee.planners.api.pick.PositionPickDefinition
import com.gitee.planners.core.config.ImmutableSkill
import com.gitee.planners.core.player.PlayerSkill
import com.gitee.planners.core.skill.context.SkillExecutionContext
import com.gitee.planners.module.action.query.QueryScope
import org.bukkit.entity.Player
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import taboolib.module.configuration.Configuration

/**
 * 验证 `__option__.pick.range` 的静态兼容、动态表达式求值与非法配置拒绝。
 */
class PickDynamicRangeTest {

    /**
     * 静态正数射程直接返回具体定义，不引入动态包装。
     */
    @Test
    fun parsesStaticNumericRangeDirectly() {
        val entity = parse(
            """
            type: entity
            max-duration-ticks: 20
            range: 20
            max-angle-degrees: 35
            require-line-of-sight: true
            fallback: self
            """,
        )
        assertTrue(entity is EntityPickDefinition)
        val entityDef = entity as EntityPickDefinition
        assertEquals(20.0, entityDef.range)
        assertEquals(20.0, entityDef.fields()["range"])
        assertEquals(EntityPickDefinition.FALLBACK_SELF, entityDef.fallback)

        val position = parse(
            """
            type: position
            max-duration-ticks: 60
            range: 12.5
            placement: block-surface
            require-line-of-sight: false
            """,
        )
        assertTrue(position is PositionPickDefinition)
        val positionDef = position as PositionPickDefinition
        assertEquals(12.5, positionDef.range)
        assertEquals(12.5, positionDef.fields()["range"])
    }

    /**
     * 实体指向支持 `<skill.var.pickRange>`，并在会话启动解析阶段生成带具体射程的 `EntityPickDefinition`。
     */
    @Test
    fun resolvesDynamicEntityRangeFromExecutionVariable() {
        val definition = parse(
            """
            type: entity
            max-duration-ticks: 20
            range: "<skill.var.pickRange>"
            max-angle-degrees: 35
            require-line-of-sight: true
            fallback: self
            """,
        )
        assertEquals(EntityPickDefinition.TYPE, definition.type)
        assertEquals(20, definition.maxDurationTicks)
        assertThrows(IllegalStateException::class.java) {
            definition.fields()
        }

        val player = Mockito.mock(Player::class.java)
        val immutable = Mockito.mock(ImmutableSkill::class.java)
        Mockito.`when`(immutable.id).thenReturn("sage_prayer_purifying_prayer")
        val skill = Mockito.mock(PlayerSkill::class.java)
        Mockito.`when`(skill.id).thenReturn("sage_prayer_purifying_prayer")
        Mockito.`when`(skill.immutable).thenReturn(immutable)
        val execution = SkillExecutionContext.create(Any(), 1, immutable, mapOf("pickRange" to 23.0))

        val resolved = PickSessionManager.resolveDefinition(player, skill, definition, execution)
        assertTrue(resolved is EntityPickDefinition)
        val entityDef = resolved as EntityPickDefinition
        assertEquals(23.0, entityDef.range)
        assertEquals(23.0, entityDef.fields()["range"])
        assertEquals(35.0, entityDef.maxAngleDegrees)
        assertTrue(entityDef.requireLineOfSight)
        assertEquals(EntityPickDefinition.FALLBACK_SELF, entityDef.fallback)
    }

    /**
     * 实体指向支持直接写含技能树节点的表达式（对应 `sage-F-03_a` 的 +3 格扩展）。
     */
    @Test
    fun resolvesDynamicEntityRangeFromNodeExpression() {
        val definition = parse(
            """
            type: entity
            max-duration-ticks: 20
            range: "20 + (node.sage_base.sage-F-03_a > 0 ? 3 : 0)"
            max-angle-degrees: 35
            require-line-of-sight: true
            """,
        )
        val dynamic = definition as DynamicRangePickDefinition

        val baseScope = QueryScope(
            nodeReader = { tree, node ->
                if (tree == "sage_base" && node == "sage-F-03_a") {
                    0
                } else {
                    0
                }
            },
            label = "test",
        )
        val upgradedScope = QueryScope(
            nodeReader = { tree, node ->
                if (tree == "sage_base" && node == "sage-F-03_a") {
                    1
                } else {
                    0
                }
            },
            label = "test",
        )

        val baseDef = dynamic.resolve(baseScope) as EntityPickDefinition
        val upgradedDef = dynamic.resolve(upgradedScope) as EntityPickDefinition
        assertEquals(20.0, baseDef.range)
        assertEquals(23.0, upgradedDef.range)
    }

    /**
     * 位置指向同样支持动态射程并保留落点与视线字段。
     */
    @Test
    fun resolvesDynamicPositionRange() {
        val definition = parse(
            """
            type: position
            max-duration-ticks: 60
            range: "skill.var.pickRange"
            placement: block-surface
            require-line-of-sight: true
            """,
        )
        val dynamic = definition as DynamicRangePickDefinition
        val scope = QueryScope(variables = mapOf("pickRange" to 18), label = "test")

        val resolved = dynamic.resolve(scope) as PositionPickDefinition
        assertEquals(18.0, resolved.range)
        assertEquals(18.0, resolved.fields()["range"])
        assertEquals("block-surface", resolved.placement)
        assertTrue(resolved.requireLineOfSight)
    }

    /**
     * 加载期必须拒绝空值、非正字面量、非法文本与文本插值模板。
     */
    @Test
    fun rejectsInvalidRangeAtParseTime() {
        val invalidRanges = listOf(
            "0",
            "-5",
            "\"\"",
            "\"abc\"",
            "true",
            "\"20 + )\"",
            "\"20 + <skill.var.bonus>\"",
        )
        for (raw in invalidRanges) {
            assertThrows(IllegalArgumentException::class.java, {
                parse(
                    """
                    type: entity
                    max-duration-ticks: 20
                    range: $raw
                    max-angle-degrees: 35
                    require-line-of-sight: true
                    """,
                )
            }, "expected parse failure for range=$raw")
        }
    }

    /**
     * 运行期动态求值结果为非正数或缺失时必须显式报错，不得静默回落。
     */
    @Test
    fun rejectsNonPositiveOrMissingRangeAtRuntime() {
        val definition = parse(
            """
            type: entity
            max-duration-ticks: 20
            range: "<skill.var.pickRange>"
            max-angle-degrees: 35
            require-line-of-sight: true
            """,
        ) as DynamicRangePickDefinition

        assertThrows(IllegalArgumentException::class.java) {
            definition.resolve(QueryScope(variables = mapOf("pickRange" to 0.0), label = "test"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            definition.resolve(QueryScope(variables = mapOf("pickRange" to -4.0), label = "test"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            definition.resolve(QueryScope(variables = emptyMap(), label = "test"))
        }
    }

    /**
     * 解析一段 `pick` 配置。
     *
     * @param yaml `pick` 段正文。
     * @return 解析后的定义。
     */
    private fun parse(yaml: String): PickDefinition {
        val builder = StringBuilder("pick:\n")
        for (line in yaml.trimIndent().lines()) {
            builder.append("  ")
            builder.append(line)
            builder.append('\n')
        }
        val configuration = Configuration.loadFromString(builder.toString())
        val section = configuration.getConfigurationSection("pick")
        if (section == null) {
            throw AssertionError("pick section missing")
        }
        return PickDefinitionParser.parse(PickSection(section), "test")
    }
}
