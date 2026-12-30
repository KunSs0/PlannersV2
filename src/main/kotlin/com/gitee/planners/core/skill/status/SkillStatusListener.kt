package com.gitee.planners.core.skill.status

import com.gitee.planners.api.event.player.BackpackEquipEvent
import com.gitee.planners.api.event.player.BackpackPageSwitchEvent
import com.gitee.planners.api.event.player.PlayerMagicPointEvent
import com.gitee.planners.api.event.player.PlayerProfileLoadedEvent
import com.gitee.planners.api.event.player.PlayerRouteClearedEvent
import com.gitee.planners.api.event.player.PlayerSetRouteEvent
import com.gitee.planners.api.event.player.PlayerSkillCastEvent
import com.gitee.planners.api.event.player.PlayerSkillCooldownEvent
import com.gitee.planners.api.event.player.PlayerSkillTreeNodeEvent
import org.bukkit.Bukkit
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerQuitEvent

/**
 * 技能状态失效监听。
 *
 * 只在"玩家状态可能变化"时打脏标记，具体计算统一由 [PlayerSkillStatus] 合并后执行：
 * 释放成功（资源已扣）、冷却写入与到期、法力变化、档案加载、装备/卸下、职业与技能树变化、退出清理。
 */
object SkillStatusListener : Listener {

    private var registered = false

    /** 注册到 Bukkit 事件总线，重复调用幂等。 */
    fun register() {
        if (registered) {
            return
        }
        val plugin = Bukkit.getPluginManager().getPlugin("Planners")
        if (plugin == null) {
            return
        }
        Bukkit.getPluginManager().registerEvents(this, plugin)
        registered = true
    }

    /**
     * 档案加载完成，预热玩家初始技能可用性缓存。
     *
     * @param event 档案加载事件。
     */
    @EventHandler(priority = EventPriority.MONITOR)
    fun onProfileLoaded(event: PlayerProfileLoadedEvent) {
        PlayerSkillStatus.invalidate(event.player, "profile-loaded")
    }

    /**
     * 释放成功后资源已扣除。
     *
     * @param event 释放事件。
     */
    @EventHandler(priority = EventPriority.MONITOR)
    fun onCast(event: PlayerSkillCastEvent.Post) {
        PlayerSkillStatus.invalidate(event.player, "cast")
    }

    /**
     * 冷却被写入，可能是释放、共享冷却组或脚本触发；正冷却同时预约到期重算。
     *
     * @param event 冷却事件。
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onCooldown(event: PlayerSkillCooldownEvent.Set) {
        PlayerSkillStatus.invalidate(event.player, "cooldown")
        if (event.ticks > 0) {
            PlayerSkillStatus.scheduleCooldownExpiry(event.player, event.ticks.toLong())
        }
    }

    /**
     * 法力值增减或重设，通知状态服务按合并窗口重算。
     *
     * @param event 法力事件。
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onMagicPoint(event: PlayerMagicPointEvent) {
        PlayerSkillStatus.invalidate(event.player, "mana")
    }

    /**
     * 装备技能。
     *
     * @param event 装备事件。
     */
    @EventHandler(priority = EventPriority.MONITOR)
    fun onEquip(event: BackpackEquipEvent.Post) {
        PlayerSkillStatus.invalidate(event.player, "equip")
    }

    /**
     * 卸下技能。
     *
     * @param event 卸下事件。
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onUnequip(event: BackpackEquipEvent.Unequip) {
        PlayerSkillStatus.invalidate(event.player, "equip")
    }

    /**
     * 切换技能栏页后同步重算当前页技能可用性，避免备用页首帧滞留旧页状态。
     *
     * @param event 技能栏切页后事件。
     */
    @EventHandler(priority = EventPriority.MONITOR)
    fun onBackpackPageSwitch(event: BackpackPageSwitchEvent.Post) {
        val player = event.player
        if (player.isOnline && PlayerSkillStatus.enabled()) {
            PlayerSkillStatus.check(player)
        }
    }

    /**
     * 技能树等级变化。
     *
     * @param event 节点事件。
     */
    @EventHandler(priority = EventPriority.MONITOR)
    fun onSkillTreeNode(event: PlayerSkillTreeNodeEvent) {
        PlayerSkillStatus.invalidate(event.player, "skill-tree")
    }

    /**
     * 切换职业。
     *
     * @param event 切换事件。
     */
    @EventHandler(priority = EventPriority.MONITOR)
    fun onSetRoute(event: PlayerSetRouteEvent.Post) {
        PlayerSkillStatus.invalidate(event.player, "route")
    }

    /**
     * 清空职业：缓存整体作废。
     *
     * @param event 清空事件。
     */
    @EventHandler(priority = EventPriority.MONITOR)
    fun onRouteCleared(event: PlayerRouteClearedEvent) {
        PlayerSkillStatus.clear(event.player)
    }

    /**
     * 退出清理。
     *
     * @param event 退出事件。
     */
    @EventHandler(priority = EventPriority.MONITOR)
    fun onQuit(event: PlayerQuitEvent) {
        PlayerSkillStatus.clear(event.player)
    }
}
