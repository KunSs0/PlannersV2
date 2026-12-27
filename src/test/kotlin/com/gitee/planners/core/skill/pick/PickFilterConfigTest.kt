package com.gitee.planners.core.skill.pick

import com.gitee.planners.module.action.ActionRegistry
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import taboolib.module.configuration.Configuration

/**
 * 验证 `pick.filter` 配置段的解析。
 *
 * 覆盖正常链、未配置、非节配置与未知字段（含已废弃的 `entity` 冗余层）。
 */
class PickFilterConfigTest {

    /**
     * 每个用例前恢复内置目标器。
     */
    @BeforeEach
    fun reset() {
        ActionRegistry.resetToBuiltins()
    }

    /**
     * 按声明顺序解析 `filter.targeters`。
     */
    @Test
    fun parsesTargetersChain() {
        val steps = PickFilterConfig.parse(
            pickSection(
                """
                type: entity
                duration: 20
                filter:
                  targeters:
                    - '@alive'
                    - '@ally'
                """,
            ),
            "test",
        )
        assertEquals(2, steps.size)
        assertEquals("alive", steps[0].targeter.id)
        assertEquals("ally", steps[1].targeter.id)
    }

    /**
     * 未配置过滤链时保持空列表，表示只做几何校验。
     */
    @Test
    fun keepsEmptyChainWhenAbsent() {
        val steps = PickFilterConfig.parse(
            pickSection(
                """
                type: entity
                duration: 20
                """,
            ),
            "test",
        )
        assertEquals(0, steps.size)
    }

    /**
     * 没有 pick 段时同样视为未配置。
     */
    @Test
    fun keepsEmptyChainWithoutPickSection() {
        assertEquals(0, PickFilterConfig.parse(null, "test").size)
    }

    /**
     * `filter` 必须写成配置段。
     */
    @Test
    fun rejectsScalarFilterSection() {
        val error = assertThrows(IllegalArgumentException::class.java) {
            PickFilterConfig.parse(
                pickSection(
                    """
                    type: entity
                    duration: 20
                    filter: alive
                    """,
                ),
                "test",
            )
        }
        val message = error.message
        if (message == null) {
            throw AssertionError("expected a message")
        }
        if (!message.contains("pick.filter must be a section")) {
            throw AssertionError("unexpected message: $message")
        }
    }

    /**
     * 未知过滤键（包括旧冗余 `entity` 层）必须直接报错，避免配置写了却被静默忽略。
     */
    @Test
    fun rejectsUnknownFilterKey() {
        val error = assertThrows(IllegalArgumentException::class.java) {
            PickFilterConfig.parse(
                pickSection(
                    """
                    type: entity
                    duration: 20
                    filter:
                      entity:
                        targeters:
                          - '@alive'
                    """,
                ),
                "test",
            )
        }
        val message = error.message
        if (message == null) {
            throw AssertionError("expected a message")
        }
        if (!message.contains("only supports 'targeters'")) {
            throw AssertionError("unexpected message: $message")
        }
    }

    /**
     * 读取 YAML 里的 `pick` 段。
     *
     * @param yaml `pick` 段正文。
     * @return 解析得到的配置段。
     */
    private fun pickSection(yaml: String): taboolib.library.configuration.ConfigurationSection? {
        val builder = StringBuilder("pick:\n")
        for (line in yaml.trimIndent().lines()) {
            if (line.isBlank()) {
                builder.append('\n')
                continue
            }
            builder.append("  ")
            builder.append(line)
            builder.append('\n')
        }
        val configuration = Configuration.loadFromString(builder.toString())
        return configuration.getConfigurationSection("pick")
    }
}
