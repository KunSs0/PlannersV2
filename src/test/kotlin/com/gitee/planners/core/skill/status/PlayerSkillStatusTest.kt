package com.gitee.planners.core.skill.status

import com.gitee.planners.api.event.player.BackpackPageSwitchEvent
import com.gitee.planners.api.event.player.PlayerMagicPointEvent
import com.gitee.planners.api.event.player.PlayerProfileLoadedEvent
import com.gitee.planners.api.event.player.PlayerSkillCooldownEvent
import com.gitee.planners.core.skill.condition.SkillCastConditionRegistry
import com.gitee.planners.module.compat.zaphkiel.ItemChangeListener
import org.bukkit.entity.Player
import org.bukkit.event.entity.EntityPickupItemEvent
import org.bukkit.event.inventory.InventoryClickEvent
import org.bukkit.event.player.PlayerDropItemEvent
import org.bukkit.event.player.PlayerItemConsumeEvent
import org.bukkit.event.player.PlayerItemHeldEvent
import org.bukkit.event.player.PlayerSwapHandItemsEvent
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import java.util.UUID

/**
 * 验证技能可用性状态服务：原因分类、变更 diff 派发、合并窗口、冷却到期及物品/法力切入点。
 */
class PlayerSkillStatusTest {

    /** 延迟调度记录。 */
    private val scheduledTasks = ArrayList<ScheduledTask>()

    /** 已派发的状态变更事件记录。 */
    private val changeEvents = ArrayList<ChangeRecord>()

    /** 每个用例前重置状态服务并注入假调度器。 */
    @BeforeEach
    fun setUp() {
        PlayerSkillStatus.resetForTest()
        scheduledTasks.clear()
        changeEvents.clear()
        PlayerSkillStatus.enabledProvider = { true }
        PlayerSkillStatus.mergeTicksProvider = { 1L }
        PlayerSkillStatus.delayScheduler = { delayTicks, task ->
            scheduledTasks.add(ScheduledTask(delayTicks, task))
        }
        PlayerSkillStatus.checkEventDispatcher = { _, _, _ -> }
        PlayerSkillStatus.changeEventDispatcher = { player, changed, current ->
            changeEvents.add(ChangeRecord(player.uniqueId, LinkedHashMap(changed), LinkedHashMap(current)))
        }
    }

    /** 用例结束后恢复默认钩子。 */
    @AfterEach
    fun tearDown() {
        PlayerSkillStatus.resetForTest()
    }

    /** `item_cost` 归为 `item`，未注册条件归为 `unknown`，其余自定义条件归为 `condition`。 */
    @Test
    fun mapsCastConditionFailureToExpectedReason() {
        val itemFailure = PlayerSkillStatus.statusOfCastConditionFailure(
            SkillCastConditionRegistry.Failure("item_cost", "缺少圣徽"),
            true,
        )
        assertFalse(itemFailure.ready)
        assertEquals("item", itemFailure.reason)
        assertEquals("item_cost", itemFailure.detail["condition"])

        val unknownFailure = PlayerSkillStatus.statusOfCastConditionFailure(
            SkillCastConditionRegistry.Failure("missing_cond", "未注册技能释放条件：missing_cond"),
            false,
        )
        assertFalse(unknownFailure.ready)
        assertEquals("unknown", unknownFailure.reason)

        val genericFailure = PlayerSkillStatus.statusOfCastConditionFailure(
            SkillCastConditionRegistry.Failure("sage_graceward_safe", "交战中不可施放"),
            true,
        )
        assertFalse(genericFailure.ready)
        assertEquals("condition", genericFailure.reason)
    }

    /** 仅当技能的 `ready` 或 `reason` 相对缓存发生变化时才派发变更事件，且只携带变化子集。 */
    @Test
    fun dispatchesChangeEventOnlyWhenStatusActuallyChanges() {
        val player = mockPlayer()
        var currentResults = linkedMapOf(
            "sage_prayer_rite_graceward" to PlayerSkillStatus.Status(true, null),
            "knight_skill_8" to PlayerSkillStatus.Status(false, "item"),
        )
        PlayerSkillStatus.checkEvaluator = {
            Pair(emptyList(), LinkedHashMap(currentResults))
        }

        // 1. 首次检查：全量视为变化。
        PlayerSkillStatus.check(player)
        assertEquals(1, changeEvents.size)
        assertEquals(setOf("sage_prayer_rite_graceward", "knight_skill_8"), changeEvents[0].changed.keys)

        // 2. 再次检查且状态一致：不派发变更事件。
        PlayerSkillStatus.check(player)
        assertEquals(1, changeEvents.size)

        // 3. 仅一个技能恢复可用：变更事件只携带该技能。
        currentResults = linkedMapOf(
            "sage_prayer_rite_graceward" to PlayerSkillStatus.Status(true, null),
            "knight_skill_8" to PlayerSkillStatus.Status(true, null),
        )
        PlayerSkillStatus.check(player)
        assertEquals(2, changeEvents.size)
        assertEquals(setOf("knight_skill_8"), changeEvents[1].changed.keys)
        assertTrue(changeEvents[1].changed["knight_skill_8"]!!.ready)
        assertEquals(2, changeEvents[1].current.size)
    }

    /** 业务在 `PlayerSkillStatusCheckEvent` 覆写环境型条件后，变更事件应反映覆写结果。 */
    @Test
    fun honorsOverrideFromCheckEventBeforeDiffing() {
        val player = mockPlayer()
        PlayerSkillStatus.checkEvaluator = {
            Pair(
                emptyList(),
                linkedMapOf("sage_prayer_rite_graceward" to PlayerSkillStatus.Status(true, null)),
            )
        }
        PlayerSkillStatus.check(player)
        assertEquals(1, changeEvents.size)
        assertTrue(PlayerSkillStatus.current(player)["sage_prayer_rite_graceward"]!!.ready)

        PlayerSkillStatus.checkEventDispatcher = { _, _, results ->
            results["sage_prayer_rite_graceward"] = PlayerSkillStatus.Status(false, "condition")
        }
        PlayerSkillStatus.check(player)
        assertEquals(2, changeEvents.size)
        assertFalse(changeEvents[1].changed["sage_prayer_rite_graceward"]!!.ready)
        assertEquals("condition", changeEvents[1].changed["sage_prayer_rite_graceward"]!!.reason)
    }

    /** 物品与武器切换事件均触发失效并在合并窗口内只重算一次。 */
    @Test
    fun itemAndWeaponEventsInvalidateAndMergeIntoSingleCheck() {
        val player = mockPlayer()
        var evaluations = 0
        PlayerSkillStatus.playerResolver = { id ->
            if (id == player.uniqueId) {
                player
            } else {
                null
            }
        }
        PlayerSkillStatus.checkEvaluator = {
            evaluations += 1
            Pair(
                emptyList(),
                linkedMapOf("knight_skill_8" to PlayerSkillStatus.Status(false, "item")),
            )
        }

        val click = Mockito.mock(InventoryClickEvent::class.java)
        Mockito.`when`(click.whoClicked).thenReturn(player)
        val drop = Mockito.mock(PlayerDropItemEvent::class.java)
        Mockito.`when`(drop.player).thenReturn(player)
        val pickup = Mockito.mock(EntityPickupItemEvent::class.java)
        Mockito.`when`(pickup.entity).thenReturn(player)
        val consume = Mockito.mock(PlayerItemConsumeEvent::class.java)
        Mockito.`when`(consume.player).thenReturn(player)
        val held = Mockito.mock(PlayerItemHeldEvent::class.java)
        Mockito.`when`(held.player).thenReturn(player)
        val swap = Mockito.mock(PlayerSwapHandItemsEvent::class.java)
        Mockito.`when`(swap.player).thenReturn(player)

        ItemChangeListener.onInventoryClick(click)
        ItemChangeListener.onDrop(drop)
        ItemChangeListener.onPickup(pickup)
        ItemChangeListener.onConsume(consume)
        ItemChangeListener.onItemHeld(held)
        ItemChangeListener.onSwapHand(swap)

        assertEquals(1, scheduledTasks.size)
        assertEquals(1L, scheduledTasks[0].delayTicks)

        scheduledTasks[0].task.invoke()
        assertEquals(1, evaluations)
        assertEquals(1, changeEvents.size)
    }

    /** 冷却写入预约到期重算，清缓存后旧到期任务自动失效；法力与档案加载也触发失效。 */
    @Test
    fun cooldownExpiryManaAndProfileEventsTriggerInvalidation() {
        val player = mockPlayer()
        var evaluations = 0
        PlayerSkillStatus.playerResolver = { id ->
            if (id == player.uniqueId) {
                player
            } else {
                null
            }
        }
        PlayerSkillStatus.checkEvaluator = {
            evaluations += 1
            Pair(
                emptyList(),
                linkedMapOf("knight_skill_8" to PlayerSkillStatus.Status(evaluations > 1, if (evaluations > 1) null else "cooldown")),
            )
        }

        val cooldownEvent = Mockito.mock(PlayerSkillCooldownEvent.Set::class.java)
        Mockito.`when`(cooldownEvent.player).thenReturn(player)
        Mockito.`when`(cooldownEvent.ticks).thenReturn(40)
        SkillStatusListener.onCooldown(cooldownEvent)

        // 应安排两条任务：1 tick 合并重算 + 41 tick 冷却到期失效。
        assertEquals(2, scheduledTasks.size)
        assertEquals(1L, scheduledTasks[0].delayTicks)
        assertEquals(41L, scheduledTasks[1].delayTicks)

        scheduledTasks[0].task.invoke()
        assertEquals(1, evaluations)
        assertEquals("cooldown", PlayerSkillStatus.current(player)["knight_skill_8"]!!.reason)

        // 到期回调触发新一轮合并重算，状态转为可用并派发变更。
        scheduledTasks[1].task.invoke()
        assertEquals(3, scheduledTasks.size)
        scheduledTasks[2].task.invoke()
        assertEquals(2, evaluations)
        assertTrue(PlayerSkillStatus.current(player)["knight_skill_8"]!!.ready)
        assertEquals(2, changeEvents.size)

        // 清理后再触发旧到期回调不会重算。
        scheduledTasks.clear()
        PlayerSkillStatus.scheduleCooldownExpiry(player, 20L)
        assertEquals(1, scheduledTasks.size)
        PlayerSkillStatus.clear(player)
        scheduledTasks[0].task.invoke()
        assertEquals(1, scheduledTasks.size)

        // 法力变化与档案加载均触发失效。
        scheduledTasks.clear()
        val magicEvent = Mockito.mock(PlayerMagicPointEvent.Increase::class.java)
        Mockito.`when`(magicEvent.player).thenReturn(player)
        val profileEvent = Mockito.mock(PlayerProfileLoadedEvent::class.java)
        Mockito.`when`(profileEvent.player).thenReturn(player)
        SkillStatusListener.onMagicPoint(magicEvent)
        SkillStatusListener.onProfileLoaded(profileEvent)
        assertEquals(1, scheduledTasks.size)
    }

    /** 切换技能栏页后立即同步重算当前页技能状态并派发变更，不等待合并延迟。 */
    @Test
    fun backpackPageSwitchRecomputesStatusImmediately() {
        val player = mockPlayer()
        var activePage = 0
        PlayerSkillStatus.checkEvaluator = {
            val skills = if (activePage == 0) {
                linkedMapOf("main_skill" to PlayerSkillStatus.Status(true, null))
            } else {
                linkedMapOf("alt_skill" to PlayerSkillStatus.Status(false, "mana"))
            }
            Pair(emptyList(), skills)
        }

        PlayerSkillStatus.check(player)
        assertEquals(1, changeEvents.size)
        assertEquals(setOf("main_skill"), PlayerSkillStatus.current(player).keys)

        activePage = 1
        val switchEvent = Mockito.mock(BackpackPageSwitchEvent.Post::class.java)
        Mockito.`when`(switchEvent.player).thenReturn(player)
        SkillStatusListener.onBackpackPageSwitch(switchEvent)

        assertEquals(0, scheduledTasks.size)
        assertEquals(2, changeEvents.size)
        assertEquals(setOf("alt_skill"), PlayerSkillStatus.current(player).keys)
        assertEquals("mana", PlayerSkillStatus.current(player)["alt_skill"]!!.reason)
    }

    /** 构造在线玩家替身。 */
    private fun mockPlayer(): Player {
        val player = Mockito.mock(Player::class.java)
        Mockito.`when`(player.uniqueId).thenReturn(UUID.randomUUID())
        Mockito.`when`(player.isOnline).thenReturn(true)
        return player
    }

    /**
     * 记录延迟调度项。
     *
     * @property delayTicks 延迟 tick。
     * @property task 回调体。
     */
    private class ScheduledTask(
        val delayTicks: Long,
        val task: () -> Unit,
    )

    /**
     * 记录一次状态变更派发。
     *
     * @property playerId 玩家 UUID。
     * @property changed 变更子集。
     * @property current 全量快照。
     */
    private class ChangeRecord(
        val playerId: UUID,
        val changed: Map<String, PlayerSkillStatus.Status>,
        val current: Map<String, PlayerSkillStatus.Status>,
    )
}
