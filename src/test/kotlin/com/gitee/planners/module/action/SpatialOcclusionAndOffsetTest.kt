package com.gitee.planners.module.action

import com.gitee.planners.module.action.query.QueryScope
import org.bukkit.FluidCollisionMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.World
import org.bukkit.block.Block
import org.bukkit.entity.Entity
import org.bukkit.entity.LivingEntity
import org.bukkit.entity.Player
import org.bukkit.util.BoundingBox
import org.bukkit.util.RayTraceResult
import org.bukkit.util.Vector
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import taboolib.module.configuration.Configuration
import java.util.UUID

/**
 * 验证空间目标器的 `occlusion` 开关与 `@range` 的 `offsetY` 参数。
 *
 * 地面法阵与范围光环显式配置 `occlusion=false` 后应忽略方块遮挡并严格按几何与高度判定；
 * 默认 `occlusion=true` 保持既有防穿墙行为不变。
 */
class SpatialOcclusionAndOffsetTest {

    /** 每个用例前恢复内置目标器。 */
    @BeforeEach
    fun reset() {
        ActionRegistry.resetToBuiltins()
    }

    /**
     * 存在实心遮挡时，`@range` 默认 `occlusion=true` 过滤掉被挡目标；
     * 显式传入 `occlusion=false` 后跳过遮挡并命中范围内目标。
     */
    @Test
    fun rangeOcclusionFalseBypassesBlockRaytrace() {
        val world = worldBlockedByStone()
        val areaCenter = Location(world, 0.0, 70.0, 0.0)
        val targetOnStep = living(Location(world, 3.0, 71.0, 0.0))
        stubNearby(world, listOf(targetOnStep))
        val scope = QueryScope(target = areaCenter, label = "glyph")

        val defaultBlocked = BuiltinTargeters.Range.resolve(
            scope,
            ActionArguments(mapOf("radius" to "4.0", "height" to "2.0"), "test.range.default"),
            emptyList(),
        )
        val noOcclusion = BuiltinTargeters.Range.resolve(
            scope,
            ActionArguments(mapOf("radius" to "4.0", "height" to "2.0", "occlusion" to "false"), "test.range.open"),
            emptyList(),
        )

        assertEquals(0, defaultBlocked.size)
        assertEquals(1, noOcclusion.size)
        assertEquals(targetOnStep, noOcclusion[0].bukkitEntity())
    }

    /**
     * `@sector` 与 `@rect` 同样支持 `occlusion=false` 跳过实心遮挡，且默认保持防穿墙。
     */
    @Test
    fun sectorAndRectSupportOcclusionFlag() {
        val world = worldBlockedByStone()
        val origin = Location(world, 0.0, 64.0, 0.0)
        val caster = player(origin)
        val target = living(Location(world, 0.0, 64.0, 3.0))
        stubNearby(world, listOf(target))
        val scope = QueryScope(sender = caster, caster = caster, label = "spatial")

        val sectorBlocked = BuiltinTargeters.Sector.resolve(
            scope,
            ActionArguments(mapOf("radius" to "5.0", "angle" to "90.0"), "test.sector.default"),
            emptyList(),
        )
        val sectorOpen = BuiltinTargeters.Sector.resolve(
            scope,
            ActionArguments(mapOf("radius" to "5.0", "angle" to "90.0", "occlusion" to "false"), "test.sector.open"),
            emptyList(),
        )
        val rectBlocked = BuiltinTargeters.Rect.resolve(
            scope,
            ActionArguments(
                mapOf("width" to "3.0", "height" to "3.0", "length" to "6.0", "offsetZ" to "3.0"),
                "test.rect.default",
            ),
            emptyList(),
        )
        val rectOpen = BuiltinTargeters.Rect.resolve(
            scope,
            ActionArguments(
                mapOf(
                    "width" to "3.0",
                    "height" to "3.0",
                    "length" to "6.0",
                    "offsetZ" to "3.0",
                    "occlusion" to "false",
                ),
                "test.rect.open",
            ),
            emptyList(),
        )

        assertEquals(0, sectorBlocked.size)
        assertEquals(1, sectorOpen.size)
        assertEquals(target, sectorOpen[0].bukkitEntity())
        assertEquals(0, rectBlocked.size)
        assertEquals(1, rectOpen.size)
        assertEquals(target, rectOpen[0].bukkitEntity())
    }

    /**
     * `@range` 配置 `offsetY` 后应垂直平移圆柱/球形选区中心。
     */
    @Test
    fun rangeOffsetYShiftsCenterVertically() {
        val world = Mockito.mock(World::class.java)
        val origin = Location(world, 0.0, 64.0, 0.0)
        val lowTarget = living(Location(world, 2.0, 62.0, 0.0))
        val elevatedTarget = living(Location(world, 2.0, 67.5, 0.0))
        stubNearby(world, listOf(lowTarget, elevatedTarget))
        val scope = QueryScope(target = origin, label = "range-offset")

        // 原点抬高到 y=67.0、半高 1.0 -> 覆盖 [66.0, 68.0]，命中 y=67.5、排除 y=62.0..63.8。
        val resolved = BuiltinTargeters.Range.resolve(
            scope,
            ActionArguments(mapOf("radius" to "4.0", "height" to "1.0", "offsetY" to "3.0"), "test.offset"),
            emptyList(),
        )

        assertEquals(1, resolved.size)
        assertEquals(elevatedTarget, resolved[0].bukkitEntity())
    }

    /**
     * 加载期参数白名单应接受 `@range` 的 `offsetY` 与三个空间目标器的 `occlusion`。
     */
    @Test
    fun parserAcceptsOcclusionAndRangeOffsetY() {
        val yaml = """
            action:
              fire:
                - 'log{text="r"} @range{radius=4; height=2; offsetY=0.5; occlusion=false}'
                - 'log{text="s"} @sector{radius=4; angle=90; occlusion=false}'
                - 'log{text="b"} @rect{width=2; height=2; length=4; occlusion=false}'
        """.trimIndent()
        val configuration = Configuration.loadFromString(yaml)
        val parsed = ActionParser.parse("test", configuration.getConfigurationSection("action"), "action")
        assertNotNull(parsed)
    }

    /** 构造任意射线都会命中石砖墙的替身世界。 */
    private fun worldBlockedByStone(): World {
        val world = Mockito.mock(World::class.java)
        val wallBlock = Mockito.mock(Block::class.java)
        Mockito.`when`(wallBlock.type).thenReturn(Material.STONE_BRICKS)
        val hitResult = Mockito.mock(RayTraceResult::class.java)
        Mockito.`when`(hitResult.hitBlock).thenReturn(wallBlock)
        Mockito.`when`(
            world.rayTraceBlocks(
                Mockito.any(Location::class.java),
                Mockito.any(Vector::class.java),
                Mockito.anyDouble(),
                Mockito.any(FluidCollisionMode::class.java),
                Mockito.anyBoolean(),
            ),
        ).thenReturn(hitResult)
        return world
    }

    /** 为替身世界配置候选生物集合。 */
    private fun stubNearby(world: World, entities: List<Entity>) {
        Mockito.`when`(
            world.getNearbyEntities(Mockito.any(BoundingBox::class.java), Mockito.any()),
        ).thenReturn(entities)
    }

    /** 构造玩家替身。 */
    private fun player(where: Location): Player {
        val player = Mockito.mock(Player::class.java)
        Mockito.`when`(player.location).thenReturn(where)
        Mockito.`when`(player.uniqueId).thenReturn(UUID.randomUUID())
        Mockito.`when`(player.boundingBox).thenReturn(
            BoundingBox(where.x - 0.3, where.y, where.z - 0.3, where.x + 0.3, where.y + 1.8, where.z + 0.3),
        )
        return player
    }

    /** 构造生物替身。 */
    private fun living(where: Location): LivingEntity {
        val entity = Mockito.mock(LivingEntity::class.java)
        Mockito.`when`(entity.location).thenReturn(where)
        Mockito.`when`(entity.uniqueId).thenReturn(UUID.randomUUID())
        Mockito.`when`(entity.boundingBox).thenReturn(
            BoundingBox(where.x - 0.3, where.y, where.z - 0.3, where.x + 0.3, where.y + 1.8, where.z + 0.3),
        )
        return entity
    }
}
