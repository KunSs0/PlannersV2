package com.gitee.planners.module.action

import com.gitee.planners.module.action.query.QueryScope
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.entity.Player
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import taboolib.module.configuration.Configuration
import java.util.UUID

/**
 * 验证 `call` 展开到玩家目标时的作用域语义与 `AreaScopes` 透传契约。
 *
 * 1. 调用方已有施法者时，`call ... @target` 指向玩家必须保留调用方的 `sender`、`variables`、
 *    `area` 与缓存，仅把 `target` 绑定为该玩家；
 * 2. 系统无施法者入口（如 `pl.ontimer`）指向玩家时，按目标玩家重建技能上下文并同步绑定 `target`；
 * 3. `AreaScopes.tick` 与 `AreaScopes.damaged` 完整透传职业与全部变量读取器。
 */
class CallPlayerScopePreservationTest {

    /** 最近一次在子流程中捕获到的作用域。 */
    private var capturedScope: QueryScope? = null

    /** 最近一次在子流程中由 `@target` 解析出的目标实体。 */
    private var capturedLineTarget: Any? = null

    /** 默认的玩家作用域工厂，用于用例结束后恢复。 */
    private lateinit var defaultPlayerScopeFactory: (ActionSpec, Player, Map<String, Any?>, Any?) -> QueryScope

    /** 每个用例前恢复内置注册表并注册测试动作。 */
    @BeforeEach
    fun reset() {
        defaultPlayerScopeFactory = ActionRunner.playerScopeFactory
        ActionRegistry.resetToBuiltins()
        ActionRegistry.register(InspectScopeAction(this))
        capturedScope = null
        capturedLineTarget = null
    }

    /** 每个用例结束后恢复默认玩家作用域工厂。 */
    @AfterEach
    fun tearDown() {
        ActionRunner.playerScopeFactory = defaultPlayerScopeFactory
    }

    /**
     * 已有施法者时，`call` 展开到玩家目标应保留原 `sender`、运行时变量（如 `damage`）与 `area`。
     */
    @Test
    fun activeCallerCallToPlayerPreservesSenderVariablesAndArea() {
        val world = Mockito.mock(World::class.java)
        val caster = onlinePlayer(world, "knight")
        val allyVictim = onlinePlayer(world, "ally")
        val area = AreaInstance(
            UUID.randomUUID(),
            "bulwark",
            caster.uniqueId,
            5.0,
            2.0,
            Location(world, 0.0, 64.0, 0.0),
            null,
            System.currentTimeMillis() + 10_000L,
        )
        val parsed = parseSpec(
            """
            action:
              memberDamaged:
                - 'call{func=recordAllyDamage} @target'
              recordAllyDamage:
                - 'inspect-scope{} @target'
            """.trimIndent(),
        )
        val scope = QueryScope(
            sender = caster,
            caster = caster,
            target = allyVictim,
            variables = mapOf("damage" to 42.5, "ratio" to 0.5),
            area = area,
            label = "knight_skill_9:damaged",
        )

        var factoryCalled = false
        ActionRunner.playerScopeFactory = { _, _, _, _ ->
            factoryCalled = true
            throw AssertionError("active caller must not rebuild player scope")
        }

        val executed = ActionRunner.run(parsed, "memberDamaged", scope)

        assertEquals(1, executed)
        assertFalse(factoryCalled)
        val child = capturedScope!!
        assertSame(caster, child.sender)
        assertSame(caster, child.caster)
        assertSame(allyVictim, child.target)
        assertSame(allyVictim, capturedLineTarget)
        assertEquals(42.5, child.variables["damage"])
        assertEquals(0.5, child.variables["ratio"])
        assertSame(area, child.area)
        assertSame(scope.targetCache, child.targetCache)
        assertSame(scope.onceKeys, child.onceKeys)
    }

    /**
     * 系统无施法者入口（`sender == null`）向玩家目标 `call` 时，切换到该玩家为 `sender` 且绑定 `target`。
     */
    @Test
    fun systemCallerCallToPlayerBuildsPlayerScopeAndBindsTarget() {
        val world = Mockito.mock(World::class.java)
        val player = onlinePlayer(world, "passive-holder")
        val parsed = parseSpec(
            """
            action:
              onTimer:
                - 'call{func=refresh} @target'
              refresh:
                - 'inspect-scope{} @target'
            """.trimIndent(),
        )
        val systemScope = QueryScope(
            sender = null,
            caster = null,
            target = player,
            payload = mapOf("flag" to "ok"),
            label = "skill:test.timer",
        )

        var factoryCalled = false
        ActionRunner.playerScopeFactory = { _, targetPlayer, payload, caster ->
            factoryCalled = true
            // 模拟 ActionScopeFactory.forSpecWithVariables 返回 target=null 的上下文，验证 Runner 会补绑 target。
            QueryScope(
                sender = targetPlayer,
                caster = caster,
                target = null,
                variables = LinkedHashMap<String, Any?>(payload),
                payload = payload,
                label = "trigger:test",
            )
        }

        val executed = ActionRunner.run(parsed, "onTimer", systemScope)

        assertEquals(1, executed)
        assertTrue(factoryCalled)
        val child = capturedScope!!
        assertSame(player, child.sender)
        assertSame(player, child.caster)
        assertSame(player, child.target)
        assertSame(player, capturedLineTarget)
        assertEquals("ok", child.variables["flag"])
    }

    /**
     * `AreaScopes.tick` 与 `AreaScopes.damaged` 应透传 `job`、`jobFieldReader`、`jobVariableReader` 与 `skillVariableReader`。
     */
    @Test
    fun areaScopesPreserveJobAndVariableReaders() {
        val world = Mockito.mock(World::class.java)
        val caster = onlinePlayer(world, "knight")
        val victim = onlinePlayer(world, "ally")
        val fakeJob = Any()
        val area = AreaInstance(
            UUID.randomUUID(),
            "guard-field",
            caster.uniqueId,
            4.0,
            2.0,
            Location(world, 0.0, 64.0, 0.0),
            null,
            System.currentTimeMillis() + 10_000L,
        )
        val captured = QueryScope(
            sender = caster,
            caster = caster,
            job = fakeJob,
            skillVariableReader = { key -> if (key == "lazyVar") 99.0 else null },
            jobFieldReader = { _, field -> if (field == "id") "knight" else null },
            jobVariableReader = { key -> if (key == "guardPower") 12.5 else null },
            label = "skill:knight_skill_6",
        )

        val tickScope = AreaScopes.tick(captured, area)!!
        val damagedScope = AreaScopes.damaged(captured, area, victim, null, 30.0, "skill")

        assertSame(fakeJob, tickScope.job)
        assertEquals(99.0, tickScope.skillVariableReader("lazyVar"))
        assertEquals("knight", tickScope.jobFieldReader(fakeJob, "id"))
        assertEquals(12.5, tickScope.jobVariableReader("guardPower"))

        assertSame(fakeJob, damagedScope.job)
        assertEquals(99.0, damagedScope.skillVariableReader("lazyVar"))
        assertEquals("knight", damagedScope.jobFieldReader(fakeJob, "id"))
        assertEquals(12.5, damagedScope.jobVariableReader("guardPower"))
        assertEquals(30.0, damagedScope.variables["damage"])
        assertSame(victim, damagedScope.target)
    }

    /** 解析测试 YAML 为动作结构。 */
    private fun parseSpec(yaml: String): ActionSpec {
        val configuration = Configuration.loadFromString(yaml)
        val parsed = ActionParser.parse("test", configuration.getConfigurationSection("action"), "action")
        if (parsed == null) {
            throw IllegalStateException("action spec must not be null")
        }
        return parsed
    }

    /** 构造在线玩家替身。 */
    private fun onlinePlayer(world: World, name: String): Player {
        val player = Mockito.mock(Player::class.java)
        Mockito.`when`(player.uniqueId).thenReturn(UUID.randomUUID())
        Mockito.`when`(player.name).thenReturn(name)
        Mockito.`when`(player.isOnline).thenReturn(true)
        Mockito.`when`(player.isValid).thenReturn(true)
        Mockito.`when`(player.isDead).thenReturn(false)
        Mockito.`when`(player.location).thenReturn(Location(world, 0.0, 64.0, 0.0))
        return player
    }

    /**
     * 记录子流程作用域与行目标的测试动作。
     *
     * @property owner 所属测试用例实例。
     */
    private class InspectScopeAction(private val owner: CallPlayerScopePreservationTest) : Action {

        override val id = "inspect-scope"

        override val aliases = listOf("inspect-scope")

        override fun validate(arguments: ActionArguments) {
            arguments.rejectUnknown()
        }

        override fun execute(scope: QueryScope, arguments: ActionArguments, targets: List<ActionTarget>) {
            owner.capturedScope = scope
            if (targets.isNotEmpty()) {
                owner.capturedLineTarget = targets[0].bukkitEntity()
            }
        }
    }
}
