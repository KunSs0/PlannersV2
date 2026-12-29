package com.gitee.planners.module.action

import com.gitee.action.api.model.ActionArguments as ApiArguments
import com.gitee.planners.module.action.query.QueryRef
import com.gitee.planners.module.action.query.QueryScope
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.Mockito

/**
 * 验证触发器热路径中的参数转换缓存、字面量无异常解析与惰性技能变量回落语义。
 */
class ActionTriggerHotPathTest {

    @Test
    fun convertCachesConvertedActionArgumentsForSameApiArguments() {
        PlannersActionBridges.clearArgumentsCache()
        val apiArgs = Mockito.mock(ApiArguments::class.java)
        Mockito.`when`(apiArgs.all()).thenReturn(
            mapOf(
                "source" to "planners.knight_skill_10",
                "category" to "passive",
                "relation" to "enemy",
            ),
        )
        Mockito.`when`(apiArgs.getPath()).thenReturn("test.condition")
        val first = PlannersActionBridges.convert(apiArgs)
        val second = PlannersActionBridges.convert(apiArgs)

        assertSame(first, second)
        assertEquals("planners.knight_skill_10", first.literalText("source"))
        assertEquals("passive", first.literalText("category"))
        assertEquals("enemy", first.literalText("relation"))
        Mockito.verify(apiArgs, Mockito.times(1)).all()
    }

    @Test
    fun queryRefParsesCommonLiteralsAndResolvesLazySkillVariables() {
        val literal = QueryRef.parse("planners.knight_skill_10", "test.source")
        assertTrue(literal.isLiteral())
        assertEquals("planners.knight_skill_10", literal.literalValue())

        val boolLiteral = QueryRef.parse("true", "test.flag")
        assertTrue(boolLiteral.isLiteral())
        assertEquals(true, boolLiteral.literalValue())

        var readerCalls = 0
        val scope = QueryScope(
            variables = mapOf("damage" to 50.0),
            skillVariableReader = { name ->
                readerCalls += 1
                if (name == "reductionPercent") 15.0 else null
            },
        )
        // 事件载荷字段优先，不触发惰性技能变量求值。
        val damageRef = QueryRef.parse("<skill.var.damage>", "test.damage")
        assertEquals(50.0, damageRef.resolveDouble(scope))
        assertEquals(0, readerCalls)

        // 读取未在事件载荷中的技能变量时才按需触发惰性读取器。
        val skillVarRef = QueryRef.parse("<skill.var.reductionPercent>", "test.reduction")
        assertEquals(15.0, skillVarRef.resolveDouble(scope))
        assertEquals(1, readerCalls)

        // 裸变量表达式同样回落到惰性技能变量读取器。
        val bareExpr = QueryRef.parseVariableExpression("reductionPercent * 2", "test.expr")
        assertEquals(30.0, bareExpr.resolveDouble(scope))
        assertEquals(2, readerCalls)
    }
}
