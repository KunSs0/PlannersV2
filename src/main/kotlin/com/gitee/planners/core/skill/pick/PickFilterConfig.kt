package com.gitee.planners.core.skill.pick

import com.gitee.planners.module.action.ActionTargeterChainParser
import com.gitee.planners.module.action.ActionTargeterStep
import taboolib.library.configuration.ConfigurationSection

/**
 * 解析技能 `__option__.pick.filter` 配置段。
 *
 * 过滤链直接写在 `pick.filter.targeters` 下；出现其他键直接报错，避免静默忽略错误配置。
 */
object PickFilterConfig {

    /**
     * 读取某个技能的过滤链。
     *
     * @param pickSection `__option__.pick` 配置段。
     * @param skillId 技能标识，用于错误信息。
     * @return 已编译的过滤链步骤；未配置过滤链时为空列表。
     * @throws IllegalArgumentException 出现未知过滤键或 `targeters` 非列表时抛出。
     */
    fun parse(pickSection: ConfigurationSection?, skillId: String): List<ActionTargeterStep> {
        if (pickSection == null) {
            return emptyList()
        }
        if (!pickSection.contains("filter")) {
            return emptyList()
        }
        val filterSection = pickSection.getConfigurationSection("filter")
        if (filterSection == null) {
            throw IllegalArgumentException("Skill '$skillId' pick.filter must be a section")
        }
        for (key in filterSection.getKeys(false)) {
            if (!key.equals("targeters", true)) {
                throw IllegalArgumentException(
                    "Skill '$skillId' pick.filter only supports 'targeters', got '$key'",
                )
            }
        }
        val entries = filterSection.getStringList("targeters")
        if (entries.isEmpty()) {
            return emptyList()
        }
        return ActionTargeterChainParser.parseEntries(entries, "skill:$skillId.pick.filter.targeters")
    }
}
