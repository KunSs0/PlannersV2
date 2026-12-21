package com.gitee.planners.module.action

import com.gitee.planners.module.action.query.QueryScope
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.entity.Entity
import org.bukkit.entity.LivingEntity
import org.bukkit.entity.Player
import org.bukkit.util.BoundingBox
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import taboolib.module.configuration.Configuration
import java.util.UUID
import java.util.function.Predicate

/**
 * 验证目标器链空输入放行语义与空间目标器 `include-self` 参数。
 *
 * 重点覆盖两类场景：
 * 1. 上游步骤返回空容器时，后续 `@include-self` 与 `mode=add` 等可接受空输入的目标器仍继续执行；
 * 2. `@range` / `@sector` / `@rect` 显式配置 `include-self=true` 时，施法者按真实几何范围参与判定，
 * 既解决独处时命中自身，又避免施法者离开固定区域后继续被纳入。
 */
class TargeterEmptyInputAndIncludeSelfTest {

    /** 每次动作执行记录到的目标实体列表。 */
    private val captured = ArrayList<LivingEntity>()

    /** 每个用例前重置注册表与记录容器。 */
    @BeforeEach
    fun reset() {
        ActionRegistry.resetToBuiltins()
        ActionRegistry.register(CaptureLivingAction(captured))
        captured.clear()
    }

    /**
     * 独处时 `@range` 返回空容器，后续 `@include-self` 仍应把施法者补入并继续通过 `@alive`。
     */
    @Test
    fun includeSelfStillRunsWhenRangeReturnsEmpty() {
        val world = Mockito.mock(World::class.java)
        val origin = Location(world, 0.0, 64.0, 0.0)
        val caster = player(origin)
        stubNearbyEntities(world, listOf(caster))
        val parsed = parseSpec(
            """
            action:
              fire:
                - 'capture-living{} @range{radius=4; height=2} @include-self @alive'
            """.trimIndent(),
        )

        val executed = ActionRunner.run(parsed, ActionSpec.FIRE, QueryScope(sender = caster, caster = caster, target = origin, label = "test"))

        assertEquals(1, executed)
        assertEquals(listOf<LivingEntity>(caster), captured)
    }

    /**
     * 前段源目标器筛选为空时，后续 `mode=add` 源目标器仍应执行并产出目标。
     */
    @Test
    fun additiveSourceTargeterRunsAfterEmptyUpstream() {
        val world = Mockito.mock(World::class.java)
        val origin = Location(world, 0.0, 64.0, 0.0)
        val caster = player(origin)
        val frontEnemy = living(Location(world, 0.0, 64.0, 5.0))
        stubNearbyEntities(world, listOf(caster, frontEnemy))
        val parsed = parseSpec(
            """
            action:
              fire:
                - 'capture-living{} @range{radius=2} @alive @sector{radius=6; angle=90; mode=add}'
            """.trimIndent(),
        )

        val executed = ActionRunner.run(parsed, ActionSpec.FIRE, QueryScope(sender = caster, caster = caster, label = "test"))

        assertEquals(1, executed)
        assertEquals(listOf(frontEnemy), captured)
    }

    /**
     * 施法者独自站在固定区域内：`@range{...; include-self=true}` 命中自身，默认配置仍排除自身。
     */
    @Test
    fun rangeIncludeSelfHitsCasterInsideAreaWhenSolo() {
        val world = Mockito.mock(World::class.java)
        val areaCenter = Location(world, 0.0, 64.0, 0.0)
        val caster = player(Location(world, 2.0, 64.0, 0.0))
        stubNearbyEntities(world, listOf(caster))
        val scope = QueryScope(sender = caster, caster = caster, target = areaCenter, label = "area")

        val defaultTargets = BuiltinTargeters.Range.resolve(
            scope,
            ActionArguments(mapOf("radius" to "4.0", "height" to "2.0"), "test.default"),
            emptyList(),
        )
        val withSelfTargets = BuiltinTargeters.Range.resolve(
            scope,
            ActionArguments(mapOf("radius" to "4.0", "height" to "2.0", "include-self" to "true"), "test.self"),
            emptyList(),
        )

        assertEquals(0, defaultTargets.size)
        assertEquals(1, withSelfTargets.size)
        assertEquals(caster, withSelfTargets[0].bukkitEntity())
    }

    /**
     * 施法者走出固定区域后，`@range{...; include-self=true}` 按几何范围排除施法者，仅命中阵内目标。
     */
    @Test
    fun rangeIncludeSelfExcludesCasterOutsideArea() {
        val world = Mockito.mock(World::class.java)
        val areaCenter = Location(world, 0.0, 64.0, 0.0)
        val casterOutside = player(Location(world, 8.0, 64.0, 0.0))
        val allyInside = living(Location(world, 2.0, 64.0, 0.0))
        stubNearbyEntities(world, listOf(casterOutside, allyInside))
        val scope = QueryScope(sender = casterOutside, caster = casterOutside, target = areaCenter, label = "area")

        val resolved = BuiltinTargeters.Range.resolve(
            scope,
            ActionArguments(mapOf("radius" to "4.0", "height" to "2.0", "include-self" to "true"), "test.area"),
            emptyList(),
        )

        assertEquals(1, resolved.size)
        assertEquals(allyInside, resolved[0].bukkitEntity())
    }

    /**
     * `@sector` 与 `@rect` 同样支持 `include-self=true` 且默认排除自身。
     */
    @Test
    fun sectorAndRectSupportIncludeSelf() {
        val world = Mockito.mock(World::class.java)
        val origin = Location(world, 0.0, 64.0, 0.0)
        val casterInFront = player(Location(world, 0.0, 64.0, 2.0))
        stubNearbyEntities(world, listOf(casterInFront))
        val scope = QueryScope(sender = casterInFront, caster = casterInFront, target = origin, label = "spatial")

        val sectorDefault = BuiltinTargeters.Sector.resolve(
            scope,
            ActionArguments(mapOf("radius" to "5.0", "angle" to "90.0"), "test.sector.default"),
            emptyList(),
        )
        val sectorWithSelf = BuiltinTargeters.Sector.resolve(
            scope,
            ActionArguments(mapOf("radius" to "5.0", "angle" to "90.0", "include-self" to "true"), "test.sector.self"),
            emptyList(),
        )
        val rectDefault = BuiltinTargeters.Rect.resolve(
            scope,
            ActionArguments(
                mapOf("width" to "3.0", "height" to "3.0", "length" to "6.0", "offsetZ" to "3.0"),
                "test.rect.default",
            ),
            emptyList(),
        )
        val rectWithSelf = BuiltinTargeters.Rect.resolve(
            scope,
            ActionArguments(
                mapOf("width" to "3.0", "height" to "3.0", "length" to "6.0", "offsetZ" to "3.0", "include-self" to "true"),
                "test.rect.self",
            ),
            emptyList(),
        )

        assertEquals(0, sectorDefault.size)
        assertEquals(1, sectorWithSelf.size)
        assertEquals(casterInFront, sectorWithSelf[0].bukkitEntity())
        assertEquals(0, rectDefault.size)
        assertEquals(1, rectWithSelf.size)
        assertEquals(casterInFront, rectWithSelf[0].bukkitEntity())
    }

    /**
     * 加载期参数校验应允许 `@range` / `@sector` / `@rect` 声明 `include-self`。
     */
    @Test
    fun parserAcceptsIncludeSelfOnSpatialTargeters() {
        val parsed = parseSpec(
            """
            action:
              fire:
                - 'capture-living{} @range{radius=4; height=2; include-self=true}'
                - 'capture-living{} @sector{radius=4; angle=90; include-self=true}'
                - 'capture-living{} @rect{width=2; height=2; length=4; include-self=true}'
            """.trimIndent(),
        )
        assertNotNull(parsed)
    }

    /**
     * 让替身世界真实执行传入的 `Predicate` 与取样包围盒，完整验证 `collectLiving` 的排己行为。
     *
     * @param world 替身世界。
     * @param all 世界中全部候选实体。
     */
    private fun stubNearbyEntities(world: World, all: List<Entity>) {
        Mockito.`when`(
            world.getNearbyEntities(Mockito.any(BoundingBox::class.java), Mockito.any()),
        ).thenAnswer { invocation ->
            val bounds = invocation.getArgument<BoundingBox>(0)
            @Suppress("UNCHECKED_CAST")
            val predicate = invocation.getArgument<Predicate<Entity>>(1)
            val matched = ArrayList<Entity>()
            for (candidate in all) {
                if (!bounds.overlaps(candidate.boundingBox)) {
                    continue
                }
                if (predicate != null && !predicate.test(candidate)) {
                    continue
                }
                matched.add(candidate)
            }
            matched
        }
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

    /** 构造存活在线的玩家替身。 */
    private fun player(where: Location): Player {
        val player = Mockito.mock(Player::class.java)
        Mockito.`when`(player.location).thenReturn(where)
        Mockito.`when`(player.uniqueId).thenReturn(UUID.randomUUID())
        Mockito.`when`(player.isOnline).thenReturn(true)
        Mockito.`when`(player.isValid).thenReturn(true)
        Mockito.`when`(player.isDead).thenReturn(false)
        Mockito.`when`(player.boundingBox).thenReturn(boxAt(where))
        return player
    }

    /** 构造存活的生物替身。 */
    private fun living(where: Location): LivingEntity {
        val entity = Mockito.mock(LivingEntity::class.java)
        Mockito.`when`(entity.location).thenReturn(where)
        Mockito.`when`(entity.uniqueId).thenReturn(UUID.randomUUID())
        Mockito.`when`(entity.isValid).thenReturn(true)
        Mockito.`when`(entity.isDead).thenReturn(false)
        Mockito.`when`(entity.boundingBox).thenReturn(boxAt(where))
        return entity
    }

    /** 构造标准人形碰撞箱。 */
    private fun boxAt(where: Location): BoundingBox {
        return BoundingBox(where.x - 0.3, where.y, where.z - 0.3, where.x + 0.3, where.y + 1.8, where.z + 0.3)
    }

    /**
     * 记录全部命中的生物目标，用于验证目标器链解析结果。
     *
     * @property captured 接收结果的列表。
     */
    private class CaptureLivingAction(private val captured: MutableList<LivingEntity>) : Action {

        override val id = "capture-living"

        override val aliases = listOf("capture-living")

        override fun validate(arguments: ActionArguments) {
            arguments.rejectUnknown()
        }

        override fun execute(scope: QueryScope, arguments: ActionArguments, targets: List<ActionTarget>) {
            for (target in targets) {
                val entity = target.bukkitEntity()
                if (entity != null) {
                    captured.add(entity)
                }
            }
        }
    }
}
