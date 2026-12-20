package com.gitee.planners.module.action.query

import com.gitee.planners.core.config.ImmutableJob
import com.gitee.planners.module.action.AttributeExpressions
import com.gitee.planners.module.action.JobVariableEvaluator
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import taboolib.module.configuration.Configuration
import java.nio.file.Files
import java.nio.file.Path

/**
 * 验证 `job.*` 与 `job.var.*` 路径校验、惰性求值、链式依赖、缓存与循环依赖保护。
 */
class JobVariableQueryTest {

    @Test
    fun parsesValidJobPathsAndRejectsInvalidOnes() {
        val varPath = QueryPath.parse("job.var.main_scale", "test")
        assertEquals(QueryRoot.JOB, varPath.root)
        assertEquals(listOf("var", "main_scale"), varPath.segments)

        val idPath = QueryPath.parse("job.id", "test")
        assertEquals(QueryRoot.JOB, idPath.root)
        assertEquals(listOf("id"), idPath.segments)

        val namePath = QueryPath.parse("job.name", "test")
        assertEquals(QueryRoot.JOB, namePath.root)
        assertEquals(listOf("name"), namePath.segments)

        assertThrows(IllegalArgumentException::class.java) {
            QueryPath.parse("job", "test")
        }
        assertThrows(IllegalArgumentException::class.java) {
            QueryPath.parse("job.var", "test")
        }
        assertThrows(IllegalArgumentException::class.java) {
            QueryPath.parse("job.var.a.b", "test")
        }
        assertThrows(IllegalArgumentException::class.java) {
            QueryPath.parse("job.unknown", "test")
        }
    }

    @Test
    fun evaluatesChainedJobVariablesLazilyAndSupportsHookAttributes(@TempDir tempDir: Path) {
        val job = loadJob(
            tempDir,
            "warder.yml",
            """
            __option__:
              name: "卫士"
              variables:
                natural_main: "10 + (profile.level - 1) * 1"
                extra_main: "attr.strength - job.var.natural_main"
                raw_main_scale: "1.0 + job.var.extra_main * 0.006"
                main_scale: "job.var.raw_main_scale < 0.0 ? 0.0 : job.var.raw_main_scale"
              hook:
                attributes:
                  strength: "job.var.natural_main"
            """.trimIndent(),
        )

        // 1. 职业 hook.attributes 只读 job.var.natural_main 时，不得触发依赖 attr.* 的 extra_main / main_scale。
        var attrReads = 0
        val attrScope = buildScope(
            job = job,
            level = 10,
            totalStrength = 999.0,
            onAttrRead = { attrReads += 1 },
        )
        val strengthExpr = job.attributeExpressions["strength"]
        assertEquals(19.0, AttributeExpressions.evaluate(strengthExpr!!, attrScope)!!, 1.0E-9)
        assertEquals(0, attrReads)

        // 2. 技能表达式引用 job.var.main_scale：裸装（19）-> 1.0；装备+50（69）-> 1.3；减属性-10（9）-> 0.94；极低负值（-200）-> 0.0。
        val scaleRef = QueryRef.parse("<job.var.main_scale>", "skill.test")
        val nakedScope = buildScope(job = job, level = 10, totalStrength = 19.0)
        assertEquals(1.0, scaleRef.resolveDouble(nakedScope), 1.0E-9)

        var gearedAttrReads = 0
        val gearedScope = buildScope(
            job = job,
            level = 10,
            totalStrength = 69.0,
            onAttrRead = { gearedAttrReads += 1 },
            skillVariables = mapOf("natural_main" to 9999.0),
        )
        // 技能侧同名变量 natural_main 不得污染职业变量求值，且同作用域内重复读取走缓存只读一次属性。
        assertEquals(1.3, scaleRef.resolveDouble(gearedScope), 1.0E-9)
        assertEquals(1.3, scaleRef.resolveDouble(gearedScope), 1.0E-9)
        assertEquals(1, gearedAttrReads)

        val debuffedScope = buildScope(job = job, level = 10, totalStrength = 9.0)
        assertEquals(0.94, scaleRef.resolveDouble(debuffedScope), 1.0E-9)

        val clampedScope = buildScope(job = job, level = 10, totalStrength = -200.0)
        assertEquals(0.0, scaleRef.resolveDouble(clampedScope), 1.0E-9)

        // 3. 支持 job.id、job.name、大小写不敏感查找及缺省返回 null。
        assertEquals("warder", QueryRef.parse("<job.id>", "test").resolve(nakedScope))
        assertEquals("卫士", QueryRef.parse("<job.name>", "test").resolve(nakedScope))
        assertEquals(1.0, QueryRef.parse("<job.var.MAIN_SCALE>", "test").resolveDouble(nakedScope), 1.0E-9)
        assertNull(QueryRef.parse("<job.var.not_exists>", "test").resolve(nakedScope))
    }

    @Test
    fun detectsJobVariableCycles(@TempDir tempDir: Path) {
        val job = loadJob(
            tempDir,
            "cyclic.yml",
            """
            __option__:
              name: "循环测试"
              variables:
                a: "job.var.b + 1"
                b: "job.var.a + 1"
            """.trimIndent(),
        )
        val scope = buildScope(job = job, level = 1, totalStrength = 10.0)
        val exception = assertThrows(IllegalStateException::class.java) {
            QueryRef.parse("<job.var.a>", "test").resolve(scope)
        }
        assertEquals(true, exception.message!!.contains("variable cycle detected"))
    }

    private fun loadJob(tempDir: Path, fileName: String, content: String): ImmutableJob {
        val file = tempDir.resolve(fileName)
        Files.writeString(file, content)
        val config = Configuration.loadFromFile(file.toFile())
        return ImmutableJob(config)
    }

    private fun buildScope(
        job: ImmutableJob,
        level: Int,
        totalStrength: Double,
        onAttrRead: () -> Unit = {},
        skillVariables: Map<String, Any?> = emptyMap(),
    ): QueryScope {
        val profileFieldReader: (Any, String) -> Any? = { _, field ->
            if (field == "level") {
                level.toLong()
            } else {
                null
            }
        }
        val attrReader: (String) -> Double? = { key ->
            onAttrRead()
            if (key == "strength") {
                totalStrength
            } else {
                null
            }
        }
        val jobFieldReader: (Any, String) -> Any? = { value, field ->
            if (value is ImmutableJob) {
                when (field) {
                    "id" -> value.id
                    "name" -> value.name
                    else -> null
                }
            } else {
                null
            }
        }
        val evaluator = JobVariableEvaluator(job) { variableReader ->
            QueryScope(
                job = job,
                profile = Any(),
                variables = emptyMap(),
                jobFieldReader = jobFieldReader,
                jobVariableReader = variableReader,
                profileFieldReader = profileFieldReader,
                attrReader = attrReader,
                label = "job:" + job.id,
            )
        }
        return QueryScope(
            job = job,
            profile = Any(),
            variables = skillVariables,
            jobFieldReader = jobFieldReader,
            jobVariableReader = { name -> evaluator.resolve(name) },
            profileFieldReader = profileFieldReader,
            attrReader = attrReader,
            label = "skill:test",
        )
    }
}
