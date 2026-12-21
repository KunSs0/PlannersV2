package com.gitee.planners.module.compat.faction

import org.bukkit.entity.LivingEntity
import org.bukkit.entity.Player

/**
 * 基于世界 PvP 开关的实体友方策略提供者。
 *
 * 当双方均为玩家且发起方所在世界关闭了 PvP（`world.pvp == false`）时，判定两者互为友方，
 * 使 `@enemy` 不再误伤同世界玩家、`@ally` 在非 PvP 世界对玩家生效；
 * 世界开启 PvP 或涉及非玩家生物时返回 false，交由队伍或阵营等其他提供者判定。
 */
object WorldPvpFriendlyPolicy : EntityFriendlyPolicy {

    /**
     * 仅依赖 Bukkit 世界 API，始终可用。
     *
     * @return 始终返回 true。
     */
    override fun checkEnable(): Boolean {
        return true
    }

    /**
     * 当双方均为玩家且所在世界关闭 PvP 时返回 true。
     *
     * @param source 判定发起方。
     * @param target 被判定方。
     * @return 世界关闭 PvP 的玩家对返回 true；其余情况返回 false。
     */
    override fun isFriendly(source: LivingEntity, target: LivingEntity): Boolean {
        if (source !is Player || target !is Player) {
            return false
        }
        // 非 PvP 世界的玩家间互为友方；开启 PvP 的世界交由队伍/阵营提供者继续判定。
        return !source.world.pvp
    }
}
