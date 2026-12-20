package com.gitee.planners.core.skill.condition

import com.gitee.planners.core.player.PlayerSkill
import com.gitee.planners.core.skill.context.SkillExecutionContext
import org.bukkit.entity.Player
import java.util.concurrent.ConcurrentHashMap

object SkillCastConditionRegistry {
    private val conditions = ConcurrentHashMap<String, SkillCastCondition>()

    fun register(id: String, condition: SkillCastCondition) {
        val normalized = id.trim()
        if (normalized.isEmpty()) {
            throw IllegalArgumentException("Skill cast condition id must not be blank")
        }
        if (normalized.contains('.')) {
            throw IllegalArgumentException("Skill cast condition id must not contain '.'")
        }
        conditions[normalized] = condition
    }

    fun getOrNull(id: String): SkillCastCondition? {
        return conditions[id]
    }

    /**
     * 单次自定义施放条件校验失败明细。
     *
     * @property id 拒绝本次施放的条件 ID。
     * @property message 面向玩家的原始拒绝提示文本。
     */
    data class Failure(
        val id: String,
        val message: String,
    )

    fun verify(
        player: Player,
        skill: PlayerSkill,
        execution: SkillExecutionContext,
        configs: List<SkillCastConditionConfig>
    ): String? {
        val failure = verifyDetailed(player, skill, execution, configs)
        if (failure == null) {
            return null
        }
        return failure.message
    }

    /**
     * 逐条校验自定义施放条件并返回首个失败的条件 ID 与提示文本。
     *
     * @param player 施放者。
     * @param skill 技能。
     * @param execution 执行上下文。
     * @param configs 已编译的条件列表。
     * @return 全部通过返回 null；首个失败的条件返回 [Failure]。
     */
    fun verifyDetailed(
        player: Player,
        skill: PlayerSkill,
        execution: SkillExecutionContext,
        configs: List<SkillCastConditionConfig>,
    ): Failure? {
        for (config in configs) {
            val condition = conditions[config.id]
            if (condition == null) {
                return Failure(config.id, "未注册技能释放条件：${config.id}")
            }
            val failure = condition.verify(player, skill, execution, config.props)
            if (failure != null) {
                return Failure(config.id, failure)
            }
        }
        return null
    }

    /**
     * 提交全部条件成本。
     *
     * 只在所有条件校验通过后调用一次：逐条准备预留，全部成功后统一提交；
     * 任一环节失败按已准备的预留整体回滚。
     *
     * @param player 施放者。
     * @param skill 技能。
     * @param execution 执行上下文。
     * @param configs 已编译的条件列表。
     */
    fun consume(
        player: Player,
        skill: PlayerSkill,
        execution: SkillExecutionContext,
        configs: List<SkillCastConditionConfig>
    ) {
        consume(player, skill, execution, configs) { _, _ -> }
    }

    /**
     * 提交全部条件成本并在失败回滚后回调失败条件 ID 与异常消息。
     *
     * @param player 施放者。
     * @param skill 技能。
     * @param execution 执行上下文。
     * @param configs 已编译的条件列表。
     * @param onFailure 准备或提交抛出异常时调用（入参为条件 ID 与异常消息）。
     */
    fun consume(
        player: Player,
        skill: PlayerSkill,
        execution: SkillExecutionContext,
        configs: List<SkillCastConditionConfig>,
        onFailure: (String, String?) -> Unit,
    ) {
        val reservations = ArrayList<Pair<String, CastCostReservation>>()
        var currentConditionId = ""
        try {
            for (config in configs) {
                currentConditionId = config.id
                val condition = conditions[config.id]
                if (condition == null) {
                    throw IllegalStateException("未注册技能释放条件：${config.id}")
                }
                val reservation = condition.prepareConsume(player, skill, execution, config.props)
                if (reservation != null) {
                    reservations.add(config.id to reservation)
                }
            }
        } catch (exception: Throwable) {
            for (entry in reservations) {
                entry.second.rollback()
            }
            onFailure(currentConditionId, exception.message)
            throw exception
        }
        try {
            for (entry in reservations) {
                currentConditionId = entry.first
                entry.second.commit()
            }
        } catch (exception: Throwable) {
            for (entry in reservations) {
                entry.second.rollback()
            }
            onFailure(currentConditionId, exception.message)
            throw exception
        }
    }
}
