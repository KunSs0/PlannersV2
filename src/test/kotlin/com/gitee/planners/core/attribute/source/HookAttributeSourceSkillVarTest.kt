package com.gitee.planners.core.attribute.source

import com.gitee.planners.Planners
import com.gitee.planners.api.PlayerTemplateAPI
import com.gitee.planners.core.config.ImmutableJob
import com.gitee.planners.core.config.ImmutableSkill
import com.gitee.planners.core.player.PlayerRouter
import com.gitee.planners.core.player.PlayerSkill
import com.gitee.planners.core.player.PlayerTemplate
import com.gitee.planners.module.action.AttributeExpressions
import com.gitee.planners.module.action.SkillVariableEvaluator
import com.gitee.planners.module.action.query.QueryScope
import org.bukkit.entity.Player
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.Mockito
import taboolib.module.configuration.Configuration
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/**
 * 验证 `HookAttributeSource` 在技能 `hook.attributes` 中对 `skill.var.*` 的按需惰性求值、
 * 缓存复用、跨 `job.var.*` 联动及循环依赖检测。
 */
class HookAttributeSourceSkillVarTest {

    /**
     * 注册测试所需的技能分类配置，使 `ImmutableSkill` 可在不启动 TabooLib 的单测中直接构造。
     */
    @BeforeEach
    fun setupSkillCategories() {
        val categories = Configuration.loadFromString(
            """
            passive:
              name: "被动"
            """.trimIndent(),
        )
        Planners.skillCategorySpecs.reset(categories)
    }

    /**
     * 技能 `hook.attributes` 应能读取等级表变量、衍生表达式变量以及 `job.var.*`，并按玩家当前技能等级求值。
     */
    @Test
    fun hookAttributeSourceEvaluatesSkillVariablesAcrossLevels(@TempDir tempDir: Path) {
        val job = loadJob(
            tempDir,
            "vanguard.yml",
            """
            __option__:
              name: "先锋"
              variables:
                natural_main: "10 + (profile.level - 1) * 2"
              hook:
                attributes:
                  strength: "job.var.natural_main"
            """.trimIndent(),
        )
        val skill = loadSkill(
            tempDir,
            "vanguard_heart.yml",
            """
            __option__:
              name: "先锋之心"
              category: "*"
              max-level: 3
              variables:
                castTime: 0
                defense: {1: 10, 2: 28, 3: 50}
                health: {1: 16, 2: 40, 3: 70}
                bonus_defense: "skill.var.defense + job.var.natural_main"
                unused_combat_var: "attr.strength * 2.0"
              hook:
                attributes:
                  defense: "skill.var.bonus_defense"
                  health: "skill.var.health"
            """.trimIndent(),
        )

        val playerId = UUID.randomUUID()
        val player = Mockito.mock(Player::class.java)
        Mockito.`when`(player.uniqueId).thenReturn(playerId)

        val playerSkill = Mockito.mock(PlayerSkill::class.java)
        Mockito.`when`(playerSkill.id).thenReturn(skill.id)
        Mockito.`when`(playerSkill.immutable).thenReturn(skill)

        val router = Mockito.mock(PlayerRouter::class.java)
        Mockito.`when`(router.level).thenReturn(5)
        Mockito.`when`(router.minLevel).thenReturn(1)
        Mockito.`when`(router.getCurrentJob()).thenReturn(job)
        Mockito.`when`(router.routeLine).thenReturn(emptyList())
        Mockito.`when`(router.effectiveSkills).thenReturn(linkedMapOf(skill.id to playerSkill))
        Mockito.`when`(router.getSkillOrNull(skill.id)).thenReturn(playerSkill)

        val template = PlayerTemplate(1L, player, router, emptyMap())
        PlayerTemplateAPI[playerId] = template
        try {
            val source = HookAttributeSource()

            // 等级 1：natural_main = 10 + 4 * 2 = 18；defense = 10 + 18 = 28；health = 16
            Mockito.`when`(playerSkill.level).thenReturn(1)
            val lv1 = source.getAttributes(player)
            assertEquals(18.0, lv1["strength"]!!, 1.0E-9)
            assertEquals(28.0, lv1["defense"]!!, 1.0E-9)
            assertEquals(16.0, lv1["health"]!!, 1.0E-9)

            // 等级 3：defense = 50 + 18 = 68；health = 70
            Mockito.`when`(playerSkill.level).thenReturn(3)
            val lv3 = source.getAttributes(player)
            assertEquals(18.0, lv3["strength"]!!, 1.0E-9)
            assertEquals(68.0, lv3["defense"]!!, 1.0E-9)
            assertEquals(70.0, lv3["health"]!!, 1.0E-9)

            // 未学习（等级 0）时只计职业属性，不计技能属性。
            Mockito.`when`(playerSkill.level).thenReturn(0)
            val lv0 = source.getAttributes(player)
            assertEquals(18.0, lv0["strength"]!!, 1.0E-9)
            assertEquals(null, lv0["defense"])
            assertEquals(null, lv0["health"])
        } finally {
            PlayerTemplateAPI.remove(playerId)
        }
    }

    /**
     * 技能变量惰性求值器只计算被 `hook.attributes` 实际引用的变量，不误触发无关的 `attr.*` 变量，且同作用域内复用缓存。
     */
    @Test
    fun evaluatorIsLazyAndCachesResolvedSkillVariables(@TempDir tempDir: Path) {
        val skill = loadSkill(
            tempDir,
            "lazy_passive.yml",
            """
            __option__:
              name: "惰性被动"
              category: "*"
              max-level: 3
              variables:
                castTime: 0
                base: {1: 10, 2: 20, 3: 30}
                doubled: "skill.var.base * 2"
                combat_only: "attr.strength * 0.5"
              hook:
                attributes:
                  agility: "skill.var.base"
                  crit: "skill.var.doubled + skill.var.base"
            """.trimIndent(),
        )

        var attrReads = 0
        var levelReads = 0
        val skillFieldReader: (Any, String) -> Any? = { value, field ->
            if (value is ImmutableSkill && field == "level") {
                levelReads += 1
                2L
            } else {
                null
            }
        }
        val attrReader: (String) -> Double? = {
            attrReads += 1
            100.0
        }
        val evaluator = SkillVariableEvaluator(skill) { variableReader ->
            QueryScope(
                skill = skill,
                variables = emptyMap(),
                skillFieldReader = skillFieldReader,
                skillVariableReader = variableReader,
                attrReader = attrReader,
                label = "skill:" + skill.id + ":attribute",
            )
        }
        val scope = QueryScope(
            skill = skill,
            variables = emptyMap(),
            skillFieldReader = skillFieldReader,
            skillVariableReader = { name -> evaluator.resolve(name) },
            attrReader = attrReader,
            label = "skill:" + skill.id + ":attribute",
        )

        val agility = AttributeExpressions.evaluate(skill.attributeExpressions["agility"]!!, scope)
        val crit = AttributeExpressions.evaluate(skill.attributeExpressions["crit"]!!, scope)

        assertEquals(20.0, agility!!, 1.0E-9)
        assertEquals(60.0, crit!!, 1.0E-9)
        // 未引用的 combat_only 不得触发 attrReader。
        assertEquals(0, attrReads)
        // base 虽被多次引用，但只按等级表求值一次。
        assertEquals(1, levelReads)
    }

    /**
     * 技能变量存在循环引用时应抛出明确异常，而非栈溢出。
     */
    @Test
    fun detectsSkillVariableCycles(@TempDir tempDir: Path) {
        val skill = loadSkill(
            tempDir,
            "cyclic_passive.yml",
            """
            __option__:
              name: "循环被动"
              category: "*"
              max-level: 1
              variables:
                castTime: 0
                a: "skill.var.b + 1"
                b: "skill.var.a + 1"
              hook:
                attributes:
                  defense: "skill.var.a"
            """.trimIndent(),
        )

        val evaluator = SkillVariableEvaluator(skill) { variableReader ->
            QueryScope(
                skill = skill,
                variables = emptyMap(),
                skillVariableReader = variableReader,
                label = "skill:" + skill.id + ":attribute",
            )
        }
        val scope = QueryScope(
            skill = skill,
            variables = emptyMap(),
            skillVariableReader = { name -> evaluator.resolve(name) },
            label = "skill:" + skill.id + ":attribute",
        )

        val exception = assertThrows(IllegalStateException::class.java) {
            AttributeExpressions.evaluate(skill.attributeExpressions["defense"]!!, scope)
        }
        assertTrue(exception.message!!.contains("variable cycle detected"))
    }

    /**
     * 从临时目录加载测试用职业定义。
     *
     * @param tempDir 临时目录。
     * @param fileName 文件名。
     * @param content YAML 内容。
     * @return 职业定义。
     */
    private fun loadJob(tempDir: Path, fileName: String, content: String): ImmutableJob {
        val file = tempDir.resolve(fileName)
        Files.writeString(file, content)
        val config = Configuration.loadFromFile(file.toFile())
        return ImmutableJob(config)
    }

    /**
     * 从临时目录加载测试用技能定义。
     *
     * @param tempDir 临时目录。
     * @param fileName 文件名。
     * @param content YAML 内容。
     * @return 技能定义。
     */
    private fun loadSkill(tempDir: Path, fileName: String, content: String): ImmutableSkill {
        val file = tempDir.resolve(fileName)
        Files.writeString(file, content)
        val config = Configuration.loadFromFile(file.toFile())
        return ImmutableSkill(config)
    }
}
