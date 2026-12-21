package com.gitee.planners.module.compat.faction

import org.bukkit.Bukkit
import org.bukkit.entity.LivingEntity
import taboolib.common.LifeCycle
import taboolib.common.platform.Awake
import java.util.Collections

/**
 * 实体友方判定策略。
 *
 * `@enemy` / `@ally` 以及需要判定「两个实体是否互为友方」的模块统一读取这里。
 * 采用多提供者注册模型：实体自身恒为友方（[DefaultEntityFriendlyPolicy] 基线）；
 * 其余世界 PvP（[WorldPvpFriendlyPolicy]）、队伍、阵营等各自作为独立提供者注册，
 * 互不覆盖；判定时任一已启用提供者返回 true 即视为友方。
 */
interface EntityFriendlyPolicy {

    companion object {

        @Volatile
        private var registered: List<EntityFriendlyPolicy> = emptyList()

        /**
         * 主线程校验函数。
         *
         * 生产实现调用 `Bukkit.isPrimaryThread()`；单测可替换为可控开关，避免依赖 Bukkit 运行期。
         */
        @Volatile
        internal var primaryThreadChecker: () -> Boolean = { Bukkit.isPrimaryThread() }

        /**
         * 注册一个友方判定提供者。
         *
         * 必须在 Bukkit 主线程执行；同一实例重复注册幂等，多个不同提供者可同时共存。
         *
         * @param policy 已启用的策略提供者。
         */
        @Synchronized
        fun register(policy: EntityFriendlyPolicy) {
            check(primaryThreadChecker()) { "实体友方策略注册必须在 Bukkit 主线程执行" }
            check(policy.checkEnable()) { "实体友方策略未启用: ${policy.javaClass.name}" }
            if (policy === DefaultEntityFriendlyPolicy) {
                return
            }
            for (existing in registered) {
                if (existing === policy) {
                    return
                }
            }
            val updated = ArrayList<EntityFriendlyPolicy>(registered.size + 1)
            updated.addAll(registered)
            updated.add(policy)
            registered = Collections.unmodifiableList(updated)
        }

        /**
         * 按实例引用注销提供者；未注册时无副作用，不影响其他提供者。
         *
         * @param policy 需要注销的策略提供者实例。
         */
        @Synchronized
        fun unregister(policy: EntityFriendlyPolicy) {
            var found = false
            for (existing in registered) {
                if (existing === policy) {
                    found = true
                    break
                }
            }
            if (!found) {
                return
            }
            val updated = ArrayList<EntityFriendlyPolicy>(registered.size - 1)
            for (existing in registered) {
                if (existing !== policy) {
                    updated.add(existing)
                }
            }
            registered = Collections.unmodifiableList(updated)
        }

        /**
         * 返回当前已注册的全部策略提供者快照（不含始终生效的 [DefaultEntityFriendlyPolicy] 基线）。
         *
         * @return 不可变提供者列表快照。
         */
        fun providers(): List<EntityFriendlyPolicy> {
            return registered
        }

        /**
         * 判断两个实体是否互为友方。
         *
         * 先应用 [DefaultEntityFriendlyPolicy]（同实体自身恒为友方），再依次询问已注册提供者，
         * 任一已启用提供者返回 true 即视为友方。
         *
         * @param source 判定发起方。
         * @param target 被判定方。
         * @return 互为友方时返回 true。
         */
        fun isFriendly(source: LivingEntity, target: LivingEntity): Boolean {
            if (DefaultEntityFriendlyPolicy.isFriendly(source, target)) {
                return true
            }
            val snapshot = registered
            for (provider in snapshot) {
                if (!provider.checkEnable()) {
                    continue
                }
                if (provider.isFriendly(source, target)) {
                    return true
                }
            }
            return false
        }

        /**
         * 插件启用时注册内置的世界 PvP 友方策略提供者。
         */
        @JvmStatic
        @Awake(LifeCycle.ENABLE)
        fun init() {
            if (WorldPvpFriendlyPolicy.checkEnable()) {
                register(WorldPvpFriendlyPolicy)
            }
        }

        /**
         * 插件卸载时注销内置的世界 PvP 友方策略提供者。
         */
        @JvmStatic
        @Awake(LifeCycle.DISABLE)
        fun shutdown() {
            unregister(WorldPvpFriendlyPolicy)
        }

        /**
         * 清空全部已注册提供者，仅用于单元测试隔离。
         */
        @Synchronized
        internal fun clearForTest() {
            registered = emptyList()
        }
    }

    /**
     * 校验策略是否可用。
     *
     * @return 可用时返回 true。
     */
    fun checkEnable(): Boolean

    /**
     * 判断两者是否互为友方。
     *
     * @param source 判定发起方。
     * @param target 被判定方。
     * @return 互为友方时返回 true。
     */
    fun isFriendly(source: LivingEntity, target: LivingEntity): Boolean
}
