package com.gitee.planners.module.action

import com.gitee.planners.api.PlayerTemplateAPI.plannersTemplate
import com.gitee.planners.api.job.target.ProxyTarget
import com.gitee.planners.core.config.ImmutableJob
import com.gitee.planners.core.config.ImmutableSkill
import com.gitee.planners.core.player.PlayerRoute
import com.gitee.planners.core.player.PlayerTemplate
import com.gitee.planners.module.action.query.QueryScope
import org.bukkit.entity.LivingEntity
import org.bukkit.entity.Player

/**
 * 执行上下文的构造入口。
 *
 * 把 Bukkit 玩家、技能定义与本次变量装配成 [QueryScope]，并接好各查询根的
 * 读取器；属性类读取器由战斗插件安装，未安装时返回 null。
 */
object ActionScopeFactory {

    /**
     * 为一条触发器派发构造上下文，绑定该流程所属技能与其学习等级。
     *
     * 触发器按主键派发给所有声明它的技能，因此每个技能都要拿到自己的 `skill`
     * 与 `level`，否则被动流程无法用 `skill.level > 0` 判断「是否学会」。
     *
     * @param spec 本次派发的技能结构。
     * @param player 触发本次执行的玩家。
     * @param variables 事件载荷注入的变量。
     * @param target 事件目标；无目标传 null。
     * @param payload 事件载荷，供流程读取。
     * @return 查询上下文。
     */
    fun forSpec(
        spec: ActionSpec,
        player: Player,
        variables: Map<String, Any?> = emptyMap(),
        target: Any? = null,
        payload: Map<String, Any?> = emptyMap(),
    ): QueryScope {
        val skill = com.gitee.planners.api.Registries.SKILL.getOrNull(spec.skillId)
        val level = if (skill == null) 0 else resolveSkillLevel(player, spec.skillId)
        return forPlayer(
            player,
            skill,
            level,
            variables,
            target,
            "trigger:" + spec.skillId,
            payload,
        )
    }

    /**
     * 为某技能在指定玩家上构造上下文，并把该技能的变量算好。
     *
     * 供 `call` 逐目标展开使用：子流程里 `<skill.变量>` 拿到的是**这个玩家**
     * 在该技能等级下的值，因此属性、护盾这类被动不需要额外的取值动作。
     *
     * @param spec 本次执行所属技能结构。
     * @param player 目标玩家。
     * @param payload 事件载荷。
     * @return 查询上下文；技能未注册时返回只绑定玩家的上下文。
     */
    fun forSpecWithVariables(
        spec: ActionSpec,
        player: Player,
        payload: Map<String, Any?> = emptyMap(),
        caster: Any? = null,
    ): QueryScope {
        val skill = com.gitee.planners.api.Registries.SKILL.getOrNull(spec.skillId)
        if (skill == null) {
            return forPlayer(player, null, 0, payload, null, "trigger:" + spec.skillId, payload, caster)
        }
        val level = resolveSkillLevel(player, spec.skillId)
        // 事件载荷直接作为 variables 注入（保持事件字段优先），技能变量改为按需惰性求值，
        // 避免触发器在流程条件不满足时为未命中的技能预计算全部展示变量。
        return forPlayer(
            player = player,
            skill = skill,
            level = level,
            variables = payload,
            target = null,
            label = "trigger:" + spec.skillId,
            payload = payload,
            caster = caster,
            lazySkillVariables = true,
        )
    }

    /**
     * 解析玩家某个技能的学习等级。
     *
     * @param player 玩家。
     * @param skillId 技能 ID。
     * @return 技能等级；档案未加载或未学习时返回 0。
     */
    private fun resolveSkillLevel(player: Player, skillId: String): Int {
        val template = resolveTemplate(player)
        if (template == null) {
            return 0
        }
        return com.gitee.planners.core.skilltree.SkillTreeNodeEffectService.getSkillLevel(template, skillId)
    }

    /**
     * 为一次技能事件构造上下文。
     *
     * @param player 触发本次执行的玩家。
     * @param skill 相关技能；非技能事件传 null。
     * @param level 技能等级；无技能时传 0。
     * @param variables 本次已计算的技能变量。
     * @param target 当前目标；无目标传 null。
     * @param label 配置路径前缀，用于错误信息。
     * @param payload 本次回调的外部载荷。
     * @param caster 本次施法发起者。
     * @param job 显式指定的职业定义；为空时从玩家档案读取当前职业。
     * @param lazySkillVariables 是否启用技能变量按需惰性求值，供 `hook.attributes` 等未预求值作用域使用。
     * @return 查询上下文。
     */
    fun forPlayer(
        player: Player,
        skill: ImmutableSkill? = null,
        level: Int = 0,
        variables: Map<String, Any?> = emptyMap(),
        target: Any? = null,
        label: String = "",
        payload: Map<String, Any?> = emptyMap(),
        caster: Any? = player,
        job: ImmutableJob? = null,
        lazySkillVariables: Boolean = false,
    ): QueryScope {
        val template = resolveTemplate(player)
        val resolvedJob = if (job != null) {
            job
        } else {
            resolveCurrentJob(template)
        }
        val profileReader: (Any, String) -> Any? = { value, field ->
            readProfileField(value, field)
        }
        val dataReader: (String) -> Any? = { key ->
            readMetadata(player, key)
        }
        val attrReader: (String) -> Double? = { key ->
            readAttr(player, key)
        }
        val nodeReader: (String, String) -> Int = { tree, node ->
            readNodeLevel(template, tree, node)
        }
        val anchoredReader: (Any?, Any?) -> Boolean = { currentTarget, currentSender ->
            com.gitee.planners.module.compat.mythic.MythicThreatAccess.anchored(currentTarget, currentSender)
        }
        val skillFieldReader: (Any, String) -> Any? = { value, field ->
            readSkillField(value, field, level)
        }
        val jobFieldReader: (Any, String) -> Any? = { value, field ->
            readJobField(value, field)
        }
        val jobVariableReader = createJobVariableReader(
            player = player,
            caster = caster,
            target = target,
            job = resolvedJob,
            template = template,
            label = label,
            profileFieldReader = profileReader,
            dataReader = dataReader,
            attrReader = attrReader,
            nodeReader = nodeReader,
            anchoredReader = anchoredReader,
            jobFieldReader = jobFieldReader,
        )
        val skillVariableReader = if (lazySkillVariables) {
            createSkillVariableReader(
                player = player,
                caster = caster,
                target = target,
                skill = skill,
                job = resolvedJob,
                template = template,
                variables = variables,
                label = label,
                skillFieldReader = skillFieldReader,
                jobFieldReader = jobFieldReader,
                jobVariableReader = jobVariableReader,
                profileFieldReader = profileReader,
                dataReader = dataReader,
                attrReader = attrReader,
                nodeReader = nodeReader,
                anchoredReader = anchoredReader,
            )
        } else {
            { null }
        }
        return QueryScope(
            sender = player,
            caster = caster,
            target = target,
            skill = skill,
            job = resolvedJob,
            profile = template,
            variables = variables,
            skillFieldReader = skillFieldReader,
            skillVariableReader = skillVariableReader,
            jobFieldReader = jobFieldReader,
            jobVariableReader = jobVariableReader,
            profileFieldReader = profileReader,
            dataReader = dataReader,
            attrReader = attrReader,
            nodeReader = nodeReader,
            label = label,
            payload = payload,
            anchoredReader = anchoredReader,
        )
    }

    /**
     * 为一次技能执行构造上下文。
     *
     * 变量按声明顺序求值时需要一个可累积的映射：这里把同一份映射交给上下文，
     * 后续写入的变量对已构造的上下文立即可见。
     *
     * @param execution 本次技能执行上下文。
     * @param variables 可累积的变量映射。
     * @return 查询上下文。
     */
    fun forExecution(
        execution: com.gitee.planners.core.skill.context.SkillExecutionContext,
        variables: MutableMap<String, Any?>,
        payload: Map<String, Any?> = emptyMap(),
    ): QueryScope {
        val player = resolvePlayer(execution.sender)
        val label = "skill:" + execution.skill.id
        // 指向确认结果在这里绑定成当前目标，`@target` 与 `<target.*>` 因此读到同一个人。
        val directed = resolvePickTarget(execution.context.pick)
        if (player == null) {
            return QueryScope(
                sender = execution.sender,
                caster = execution.sender,
                target = directed,
                skill = execution.skill,
                profile = execution.profile,
                variables = variables,
                label = label,
                payload = payload,
            )
        }
        val base = forPlayer(
            player,
            execution.skill,
            execution.level,
            variables,
            directed,
            label,
            payload,
        )
        val origin = execution.origin
        if (origin == null) {
            return base
        }
        return QueryScope(
            sender = base.sender,
            caster = base.caster,
            target = base.target,
            skill = base.skill,
            job = base.job,
            profile = base.profile,
            variables = base.variables,
            skillFieldReader = base.skillFieldReader,
            skillVariableReader = base.skillVariableReader,
            jobFieldReader = base.jobFieldReader,
            jobVariableReader = base.jobVariableReader,
            profileFieldReader = base.profileFieldReader,
            dataReader = base.dataReader,
            attrReader = base.attrReader,
            anchoredReader = base.anchoredReader,
            nodeReader = base.nodeReader,
            label = base.label,
            payload = base.payload,
            targetCache = base.targetCache,
            timerCache = base.timerCache,
        )
    }

    /**
     * 从施法者对象解析玩家。
     *
     * @param sender 施法者，可能是玩家、代理目标或位置。
     * @return 玩家；不是玩家上下文时返回 null。
     */
    private fun resolvePlayer(sender: Any): Player? {
        if (sender is Player) {
            return sender
        }
        if (sender is com.gitee.planners.api.job.target.ProxyTarget<*>) {
            val instance = sender.instance
            if (instance is Player) {
                return instance
            }
        }
        return null
    }

    /**
     * 为一次没有玩家的执行构造上下文。
     *
     * 用于技能加载期与诊断；所有查询根读到空值。
     *
     * @param label 配置路径前缀。
     * @return 查询上下文。
     */
    fun forSystem(label: String): QueryScope {
        return QueryScope(label = label)
    }

    /** 解析玩家档案；档案未加载时返回 null。 */
    private fun resolveTemplate(player: Player): PlayerTemplate? {
        return try {
            val template = player.plannersTemplate
            template
        } catch (exception: IllegalStateException) {
            null
        }
    }

    /** 读取技能字段。 */
    private fun readSkillField(value: Any, field: String, level: Int): Any? {
        if (value !is ImmutableSkill) {
            return null
        }
        return when (field) {
            "id" -> value.id
            "name" -> value.name
            "level" -> level
            else -> null
        }
    }

    /**
     * 读取职业字段。
     *
     * @param value 职业对象。
     * @param field 字段名（小写）。
     * @return 字段值；不支持时返回 null。
     */
    private fun readJobField(value: Any, field: String): Any? {
        if (value !is ImmutableJob) {
            return null
        }
        return when (field) {
            "id" -> value.id
            "name" -> value.name
            else -> null
        }
    }

    /**
     * 解析玩家当前激活的职业定义。
     *
     * @param template 玩家档案。
     * @return 当前职业；未选职业时返回 null。
     */
    private fun resolveCurrentJob(template: PlayerTemplate?): ImmutableJob? {
        if (template == null) {
            return null
        }
        val router = template.playerRouter
        if (router == null) {
            return null
        }
        return router.getCurrentJob()
    }

    /**
     * 构造按需惰性求值的职业变量读取器。
     *
     * @param player 玩家。
     * @param caster 初始施法者。
     * @param target 当前目标。
     * @param job 当前职业；为空时返回恒空读取器。
     * @param template 玩家档案。
     * @param label 配置路径前缀。
     * @param profileFieldReader 档案字段读取器。
     * @param dataReader 共享标记读取器。
     * @param attrReader 属性读取器。
     * @param nodeReader 技能树节点读取器。
     * @param anchoredReader 仇恨锚定读取器。
     * @param jobFieldReader 职业字段读取器。
     * @return 职业变量读取器。
     */
    private fun createJobVariableReader(
        player: Player,
        caster: Any?,
        target: Any?,
        job: ImmutableJob?,
        template: PlayerTemplate?,
        label: String,
        profileFieldReader: (Any, String) -> Any?,
        dataReader: (String) -> Any?,
        attrReader: (String) -> Double?,
        nodeReader: (String, String) -> Int,
        anchoredReader: (Any?, Any?) -> Boolean,
        jobFieldReader: (Any, String) -> Any?,
    ): (String) -> Any? {
        if (job == null || job.immutableVariables.isEmpty()) {
            return { null }
        }
        var evaluator: JobVariableEvaluator? = null
        return { name ->
            var current = evaluator
            if (current == null) {
                current = JobVariableEvaluator(job) { variableReader ->
                    QueryScope(
                        sender = player,
                        caster = caster,
                        target = target,
                        job = job,
                        profile = template,
                        variables = emptyMap(),
                        jobFieldReader = jobFieldReader,
                        jobVariableReader = variableReader,
                        profileFieldReader = profileFieldReader,
                        dataReader = dataReader,
                        attrReader = attrReader,
                        nodeReader = nodeReader,
                        label = if (label.isEmpty()) "job:" + job.id else label + ":job:" + job.id,
                        anchoredReader = anchoredReader,
                    )
                }
                evaluator = current
            }
            current.resolve(name)
        }
    }

    /**
     * 构造按需惰性求值的技能变量读取器。
     *
     * @param player 玩家。
     * @param caster 初始施法者。
     * @param target 当前目标。
     * @param skill 当前技能；为空时返回恒空读取器。
     * @param job 当前职业。
     * @param template 玩家档案。
     * @param variables 作用域已有的变量快照（如事件载荷）。
     * @param label 配置路径前缀。
     * @param skillFieldReader 技能字段读取器。
     * @param jobFieldReader 职业字段读取器。
     * @param jobVariableReader 职业变量读取器。
     * @param profileFieldReader 档案字段读取器。
     * @param dataReader 共享标记读取器。
     * @param attrReader 属性读取器。
     * @param nodeReader 技能树节点读取器。
     * @param anchoredReader 仇恨锚定读取器。
     * @return 技能变量读取器。
     */
    private fun createSkillVariableReader(
        player: Player,
        caster: Any?,
        target: Any?,
        skill: ImmutableSkill?,
        job: ImmutableJob?,
        template: PlayerTemplate?,
        variables: Map<String, Any?>,
        label: String,
        skillFieldReader: (Any, String) -> Any?,
        jobFieldReader: (Any, String) -> Any?,
        jobVariableReader: (String) -> Any?,
        profileFieldReader: (Any, String) -> Any?,
        dataReader: (String) -> Any?,
        attrReader: (String) -> Double?,
        nodeReader: (String, String) -> Int,
        anchoredReader: (Any?, Any?) -> Boolean,
    ): (String) -> Any? {
        if (skill == null || skill.immutableVariables.isEmpty()) {
            return { null }
        }
        var evaluator: SkillVariableEvaluator? = null
        return { name ->
            var current = evaluator
            if (current == null) {
                current = SkillVariableEvaluator(skill) { variableReader ->
                    QueryScope(
                        sender = player,
                        caster = caster,
                        target = target,
                        skill = skill,
                        job = job,
                        profile = template,
                        variables = variables,
                        skillFieldReader = skillFieldReader,
                        skillVariableReader = variableReader,
                        jobFieldReader = jobFieldReader,
                        jobVariableReader = jobVariableReader,
                        profileFieldReader = profileFieldReader,
                        dataReader = dataReader,
                        attrReader = attrReader,
                        nodeReader = nodeReader,
                        label = if (label.isEmpty()) "skill:" + skill.id else label,
                        anchoredReader = anchoredReader,
                    )
                }
                evaluator = current
            }
            current.resolve(name)
        }
    }

    /** 读取档案字段。 */
    private fun readProfileField(value: Any, field: String): Any? {
        if (value !is PlayerTemplate) {
            return null
        }
        return when (field) {
            "level" -> value.level
            "experience" -> value.experience
            "job" -> readJobId(value)
            "route" -> readRouteId(value)
            "skill_points" -> readSkillPoints(value)
            else -> null
        }
    }

    /** 读取当前职业 ID。 */
    private fun readJobId(template: PlayerTemplate): String? {
        val router = template.playerRouter
        if (router == null) {
            return null
        }
        return router.getCurrentJob().id
    }

    /** 读取当前职业线 ID。 */
    private fun readRouteId(template: PlayerTemplate): String? {
        val router = template.playerRouter
        if (router == null) {
            return null
        }
        return router.getCurrentJob().id
    }

    /** 读取可用技能点。 */
    private fun readSkillPoints(template: PlayerTemplate): Int? {
        val router = template.playerRouter
        if (router == null) {
            return null
        }
        return router.skillPointsCurrent
    }

    /** 读取共享标记。 */
    private fun readMetadata(player: Player, key: String): Any? {
        val proxy = ProxyTarget.of(player)
        val metadata = proxy.getMetadata(key)
        if (metadata == null) {
            return null
        }
        return metadata.asString()
    }

    /** 读取战斗属性；未注册属性驱动时按缺失处理，避免打断技能执行。 */
    private fun readAttr(player: Player, key: String): Double? {
        if (com.gitee.planners.module.compat.attribute.AttributeDriver.current() == null) {
            return null
        }
        val values = com.gitee.planners.module.compat.attribute.AttributeDriver.get(player, key)
        if (values.isEmpty()) {
            return null
        }
        var total = 0.0
        for (value in values) {
            total += value
        }
        return total
    }

    /** 沿职业继承链取节点最大学习等级。 */
    private fun readNodeLevel(template: PlayerTemplate?, tree: String, node: String): Int {
        if (template == null) {
            return 0
        }
        val router = template.playerRouter
        if (router == null) {
            return 0
        }
        var level = 0
        for (route in router.routeLine) {
            level = maxOf(level, readRouteNodeLevel(route, tree, node))
        }
        return level
    }

    /** 读取单条职业线的节点等级。 */
    private fun readRouteNodeLevel(route: PlayerRoute, tree: String, node: String): Int {
        return route.getNodeLevel(tree, node)
    }

    /**
     * 把指向确认结果转换成当前目标。
     *
     * 只有 provider 声明实现 [com.gitee.planners.api.pick.PickEntityResult] 时才有实体目标；
     * 位置、方向等结果不参与 `@target`，保持原有语义。
     *
     * @param pick 本次确认结果；未确认时为 null。
     * @return 目标实体；无法作为实体目标时返回 null。
     */
    internal fun resolvePickTarget(pick: com.gitee.planners.api.pick.PickResult?): Any? {
        if (pick is com.gitee.planners.api.pick.PickEntityResult) {
            return pick.entity
        }
        // 位置指向把确认到的坐标绑成当前目标：`@target` 会转成坐标目标，area 锚点解析也会固定在该点。
        if (pick is com.gitee.planners.api.pick.PickLocResult) {
            return pick.location
        }
        return null
    }
}
