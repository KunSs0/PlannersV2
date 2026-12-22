package com.gitee.planners.core.skill.status

import com.gitee.planners.Planners
import com.gitee.planners.api.BackpackAPI
import com.gitee.planners.api.PlannersAPI
import com.gitee.planners.api.PlayerTemplateAPI.plannersTemplate
import com.gitee.planners.core.player.PlayerSkill
import com.gitee.planners.core.skill.condition.SkillCastConditionRegistry
import com.gitee.planners.core.skill.precondition.CastPreCondition
import com.gitee.planners.core.skill.precondition.CastPreConditionResult
import org.bukkit.Bukkit
import org.bukkit.entity.Player
import taboolib.common.platform.function.submit
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 技能可用性服务。
 *
 * 复用释放期的同一套条件校验，回答「这个技能现在能不能放」；变化通过 [invalidate] 打脏标记，
 * 按 `settings.skill.status.merge-ticks` 合并后重算，不做周期轮询。业务可在
 * [PlayerSkillStatusCheckEvent] 里补充环境型结论，并通过 [PlayerSkillStatusChangeEvent] 接收真实变化。
 */
object PlayerSkillStatus {

    /** 不可释放原因取值。 */
    val REASONS = listOf(
        "cooldown",
        "mana",
        "stamina",
        "gauge",
        "item",
        "weapon",
        "player-state",
        "state",
        "condition",
        "unknown",
    )

    /**
     * 单个技能的检查结果。
     *
     * @property ready 是否可以释放。
     * @property reason 不可释放原因；可释放时为空。
     * @property detail 服务端诊断信息，不下发客户端。
     */
    data class Status(
        val ready: Boolean,
        val reason: String?,
        val detail: Map<String, Any> = emptyMap(),
    )

    private val cache = ConcurrentHashMap<UUID, Map<String, Status>>()

    private val generations = ConcurrentHashMap<UUID, Long>()

    private val pending = LinkedHashSet<UUID>()

    private var scheduled = false

    /** 测试可替换：配置开关读取器。 */
    @Volatile
    internal var enabledProvider: () -> Boolean = {
        Planners.config.getBoolean("settings.skill.status.enable", true)
    }

    /** 测试可替换：合并窗口（tick）读取器。 */
    @Volatile
    internal var mergeTicksProvider: () -> Long = {
        val configured = Planners.config.getInt("settings.skill.status.merge-ticks", 1)
        if (configured < 1) {
            1L
        } else {
            configured.toLong()
        }
    }

    /** 测试可替换：延迟任务调度器。 */
    @Volatile
    internal var delayScheduler: (Long, () -> Unit) -> Unit = { delayTicks, task ->
        submit(delay = delayTicks) {
            task()
        }
    }

    /** 测试可替换：按 UUID 查找在线玩家。 */
    @Volatile
    internal var playerResolver: (UUID) -> Player? = { id ->
        Bukkit.getPlayer(id)
    }

    /** 测试可替换：检查单个玩家的全部已装备技能。 */
    @Volatile
    internal var checkEvaluator: (Player) -> Pair<List<PlayerSkill>, MutableMap<String, Status>>? = { player ->
        evaluateEquippedSkills(player)
    }

    /** 测试可替换：派发检查扩展事件。 */
    @Volatile
    internal var checkEventDispatcher: (Player, List<PlayerSkill>, MutableMap<String, Status>) -> Unit =
        { player, skills, results ->
            PlayerSkillStatusCheckEvent(player, skills, results).call()
        }

    /** 测试可替换：派发状态变更事件。 */
    @Volatile
    internal var changeEventDispatcher: (Player, Map<String, Status>, Map<String, Status>) -> Unit =
        { player, changed, current ->
            PlayerSkillStatusChangeEvent(player, changed, current).call()
        }

    /** 是否启用状态检查。 */
    fun enabled(): Boolean {
        return enabledProvider()
    }

    /**
     * 立即检查该玩家全部已装备技能；仅当状态相对上次缓存发生变化时派发 [PlayerSkillStatusChangeEvent]。
     *
     * @param player 玩家。
     * @return 技能 ID 到状态的快照。
     */
    fun check(player: Player): Map<String, Status> {
        val evaluated = checkEvaluator(player)
        if (evaluated == null) {
            cache.remove(player.uniqueId)
            return emptyMap()
        }
        val skills = evaluated.first
        val results = evaluated.second
        checkEventDispatcher(player, skills, results)
        val snapshot = LinkedHashMap<String, Status>(results)
        val previous = cache.put(player.uniqueId, snapshot)
        val changed = diffStatuses(previous, snapshot)
        if (changed.isNotEmpty()) {
            changeEventDispatcher(player, changed, snapshot)
        }
        return snapshot
    }

    /**
     * 标记玩家状态失效，按合并窗口延后重算。
     *
     * @param player 玩家。
     * @param reason 失效原因，仅用于日志排查。
     */
    fun invalidate(player: Player, reason: String) {
        if (!enabled() || !player.isOnline) {
            return
        }
        synchronized(pending) {
            pending.add(player.uniqueId)
        }
        schedule()
    }

    /**
     * 安排冷却到期后的状态失效，避免冷却倒计时归零后缓存仍滞留在 `cooldown`。
     *
     * @param player 玩家。
     * @param cooldownTicks 本次写入的冷却 tick 数。
     */
    fun scheduleCooldownExpiry(player: Player, cooldownTicks: Long) {
        if (!enabled() || !player.isOnline || cooldownTicks <= 0L) {
            return
        }
        val playerId = player.uniqueId
        val generation = generations[playerId] ?: 0L
        delayScheduler(cooldownTicks + 1L) {
            val currentGeneration = generations[playerId] ?: 0L
            if (currentGeneration != generation) {
                return@delayScheduler
            }
            val online = playerResolver(playerId)
            if (online != null && online.isOnline) {
                invalidate(online, "cooldown-expire")
            }
        }
    }

    /**
     * 读取缓存状态，不触发计算。
     *
     * @param player 玩家。
     * @return 上次检查结果；从未检查时为空表。
     */
    fun current(player: Player): Map<String, Status> {
        val existing = cache[player.uniqueId]
        if (existing == null) {
            return emptyMap()
        }
        return existing
    }

    /**
     * 清理玩家缓存与未处理失效，并推进代数使旧冷却到期回调自动失效。
     *
     * @param player 玩家。
     */
    fun clear(player: Player) {
        val playerId = player.uniqueId
        cache.remove(playerId)
        generations[playerId] = (generations[playerId] ?: 0L) + 1L
        synchronized(pending) {
            pending.remove(playerId)
        }
    }

    /**
     * 计算两次状态快照之间的变更子集。
     *
     * 首次计算（`previous == null`）时把全部当前状态视为变化；之后只保留 `ready` 或 `reason` 发生变动的技能。
     *
     * @param previous 上一次缓存快照。
     * @param current 本次最新快照。
     * @return 发生变化的技能状态映射。
     */
    internal fun diffStatuses(previous: Map<String, Status>?, current: Map<String, Status>): Map<String, Status> {
        if (previous == null) {
            return LinkedHashMap(current)
        }
        val changed = LinkedHashMap<String, Status>()
        for (entry in current.entries) {
            val old = previous[entry.key]
            val next = entry.value
            if (old == null || old.ready != next.ready || old.reason != next.reason) {
                changed[entry.key] = next
            }
        }
        return changed
    }

    /**
     * 把自定义施放条件失败结果映射为标准可用性状态。
     *
     * @param failure 条件失败明细。
     * @param registered 该条件 ID 是否已在注册表中注册。
     * @return 对应的状态结果。
     */
    internal fun statusOfCastConditionFailure(
        failure: SkillCastConditionRegistry.Failure,
        registered: Boolean,
    ): Status {
        val reason = if (!registered) {
            "unknown"
        } else if (failure.id == "item_cost") {
            "item"
        } else {
            "condition"
        }
        val detail = LinkedHashMap<String, Any>()
        detail["condition"] = failure.id
        detail["message"] = failure.message
        return Status(false, reason, detail)
    }

    /** 恢复全部测试替换钩子与内存状态。 */
    internal fun resetForTest() {
        cache.clear()
        generations.clear()
        synchronized(pending) {
            pending.clear()
            scheduled = false
        }
        enabledProvider = {
            Planners.config.getBoolean("settings.skill.status.enable", true)
        }
        mergeTicksProvider = {
            val configured = Planners.config.getInt("settings.skill.status.merge-ticks", 1)
            if (configured < 1) {
                1L
            } else {
                configured.toLong()
            }
        }
        delayScheduler = { delayTicks, task ->
            submit(delay = delayTicks) {
                task()
            }
        }
        playerResolver = { id ->
            Bukkit.getPlayer(id)
        }
        checkEvaluator = { player ->
            evaluateEquippedSkills(player)
        }
        checkEventDispatcher = { player, skills, results ->
            PlayerSkillStatusCheckEvent(player, skills, results).call()
        }
        changeEventDispatcher = { player, changed, current ->
            PlayerSkillStatusChangeEvent(player, changed, current).call()
        }
    }

    /**
     * 默认实现：拉取当前背包页已装备技能并逐个求值。
     *
     * @param player 玩家。
     * @return 技能列表与结果映射；无档案时返回 null。
     */
    private fun evaluateEquippedSkills(player: Player): Pair<List<PlayerSkill>, MutableMap<String, Status>>? {
        val template = player.plannersTemplate
        if (template == null) {
            return null
        }
        val page = BackpackAPI.getCurrentPage(template)
        val equipped = template.getEquippedSkillsForPage(page).values
        val skills = ArrayList<PlayerSkill>()
        for (skill in equipped) {
            if (skill != null) {
                skills.add(skill)
            }
        }
        val results = LinkedHashMap<String, Status>()
        for (skill in skills) {
            results[skill.id] = evaluate(player, skill)
        }
        return Pair(skills, results)
    }

    /**
     * 检查单个技能。
     *
     * @param player 玩家。
     * @param skill 技能。
     * @return 检查结果。
     */
    private fun evaluate(player: Player, skill: PlayerSkill): Status {
        return try {
            val execution = PlannersAPI.newExecution(player, skill)
            val preConditions = ArrayList<CastPreCondition>(PlannersAPI.castPreConditions())
            preConditions.sortBy { it.priority }
            for (condition in preConditions) {
                val result = condition.verify(player, skill, execution)
                if (result is CastPreConditionResult.Failure) {
                    return Status(false, reasonOf(condition.key), mapOf("condition" to condition.key))
                }
            }
            val failure = SkillCastConditionRegistry.verifyDetailed(
                player,
                skill,
                execution,
                skill.immutable.castConditions,
            )
            if (failure != null) {
                val registered = SkillCastConditionRegistry.getOrNull(failure.id) != null
                statusOfCastConditionFailure(failure, registered)
            } else {
                Status(true, null)
            }
        } catch (exception: Exception) {
            val errorText = exception.message
            val resolvedError = if (errorText == null) {
                "check failed"
            } else {
                errorText
            }
            Status(false, "unknown", mapOf("error" to resolvedError))
        }
    }

    /**
     * 前置条件标识映射到状态原因。
     *
     * @param key 前置条件标识。
     * @return 原因枚举值。
     */
    private fun reasonOf(key: String): String {
        return when (key) {
            "cooldown" -> "cooldown"
            "mp" -> "mana"
            "stamina" -> "stamina"
            "weaponcategory" -> "weapon"
            "player-state" -> "player-state"
            else -> "condition"
        }
    }

    /** 安排一次合并窗口后的重算。 */
    private fun schedule() {
        synchronized(pending) {
            if (scheduled) {
                return
            }
            scheduled = true
        }
        val delay = mergeTicksProvider()
        delayScheduler(delay) {
            flush()
        }
    }

    /** 处理所有待重算玩家。 */
    private fun flush() {
        val players = ArrayList<UUID>()
        synchronized(pending) {
            scheduled = false
            players.addAll(pending)
            pending.clear()
        }
        for (id in players) {
            val player = playerResolver(id)
            if (player != null && player.isOnline) {
                check(player)
            } else {
                cache.remove(id)
            }
        }
    }
}
