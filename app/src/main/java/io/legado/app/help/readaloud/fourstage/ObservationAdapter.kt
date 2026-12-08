package io.legado.app.help.readaloud.fourstage

import io.legado.app.domain.model.readaloud.v4.RaEvidenceScope
import io.legado.app.domain.model.readaloud.v4.RaEvidenceType
import io.legado.app.help.readaloud.analysis.v4.Stage2Evidence
import io.legado.app.help.readaloud.analysis.v4.Stage2Payload
import io.legado.app.help.readaloud.analysis.v4.Stage2Speaker
import org.json.JSONObject

/**
 * 把 v1.1 S2 的 people/facts/edges/risks/voices 适配为既有身份裁决与发布层的
 * Stage2Payload；不改变身份解析语义，也不把默认男青年写进档案。
 */
internal object ObservationAdapter {

    fun toStage2Payload(
        result: ObservationResult,
        assembly: ScriptAssemblyResult,
        slices: List<ChapterSlice>,
        chapterIndex: Int,
    ): Stage2Payload {
        val sliceByNo = slices.associateBy { it.sliceNo }
        val people = result.people
        // 对白序号 → 人物 local key；S2 允许纠偏 S1 的拆人/待辨。
        val seqMap = LinkedHashMap<Int, String>()
        assembly.seqToSlice.forEach { (seq, sliceNo) ->
            val owner = people.firstOrNull { sliceNo in it.says }
            if (owner != null) {
                seqMap[seq] = owner.key
            } else {
                val pending = people.firstOrNull { it.key == "L_PENDING" && sliceNo in it.says }
                seqMap[seq] = pending?.key ?: "N"
            }
        }
        val speakers = people.filter { it.says.isNotEmpty() }
        val mentions = people.filter { it.says.isEmpty() }
        val evidence = ArrayList<Stage2Evidence>()
        for (fact in result.facts) {
            // 离散 refs 必须逐段生成证物，不能只取第一片导致最后一份独立原句不可回取。
            if (fact.refs.isEmpty()) continue
            val ranges = fact.refs
            val state = if (fact.grade == "A") "已确认" else if (fact.grade == "B") "推定" else "存疑"
            val (subjectText, valueText) = when {
                fact.group == ObsGroup.RELATION -> {
                    val target = fact.other?.let { key -> people.firstOrNull { it.key == key }?.name.orEmpty() }.orEmpty()
                    target to fact.value
                }
                else -> "" to fact.value
            }
            for (range in ranges) {
                val slice = sliceByNo[range.first] ?: continue
                val type = when {
                    fact.group == ObsGroup.RELATION -> RaEvidenceType.RELATION
                    fact.group == ObsGroup.IDENTITY && fact.subKind == "性别" -> RaEvidenceType.ATTRIBUTE
                    fact.group == ObsGroup.IDENTITY && fact.subKind == "年龄" -> RaEvidenceType.ATTRIBUTE
                    fact.group == ObsGroup.APPEARANCE -> RaEvidenceType.APPEARANCE
                    else -> RaEvidenceType.ATTRIBUTE
                }
                evidence.add(
                    Stage2Evidence(
                        type = type,
                        kind = if (type == RaEvidenceType.ATTRIBUTE) fact.subKind else type.storageValue,
                        subjectKey = fact.sub,
                        objectKey = fact.other,
                        objectText = if (type == RaEvidenceType.RELATION) subjectText else valueText,
                        chapter = chapterIndex + 1,
                        paragraphIndex = slice.paragraphIndex,
                        start = slice.start,
                        end = slice.end,
                        quote = slice.text,
                        detail = if (type == RaEvidenceType.RELATION) valueText else "",
                        // 属性/事件观察仅为存档线索；强验证只属于身份等同/反证（历史回归保护）。
                        verified = false,
                        support = if (fact.grade in setOf("A", "B")) "DIRECT" else "INFERRED",
                        assertion = if (fact.polarity == "否定") "DENY" else "AFFIRM",
                        anchorsJson = JSONObject().apply {
                            put("at", "p${slice.paragraphIndex + 1}")
                            put("quote", slice.text)
                            put("kind", fact.subKind)
                            put("group", fact.group.storage)
                            put("grade", fact.grade)
                            put("state", state)
                            put("scope", fact.scope)
                            put("mode", fact.mode)
                            put("polarity", fact.polarity)
                            fact.direction?.let { put("direction", it) }
                            fact.strength?.let { put("strength", it) }
                        }.let { "[$it]" },
                        mode = fact.mode,
                        polarity = fact.polarity,
                        storyScope = fact.scope,
                        grade = fact.grade,
                        state = state,
                        direction = fact.direction.orEmpty(),
                        strength = fact.strength.orEmpty(),
                        refsJson = encodeRefs(fact.refs),
                    ),
                )
            }
        }
        // 明确性别/年龄：即使模型不重复写 facts，也必须以 people[].gender/age 的
        // state/grade/refs 生成可持久证物，供后章未知升级与档案来源展示。
        fun addIdentityFact(
            person: PersonObs,
            kind: String,
            value: String,
            state: String,
            grade: String?,
            refs: List<IntRange>,
        ) {
            if (value == "未知" || refs.isEmpty()) return
            for (range in refs) {
                val slice = sliceByNo[range.first] ?: continue
                val direct = grade in setOf("A", "B") && state != "冲突" && state != "存疑"
                evidence.add(
                    Stage2Evidence(
                        type = RaEvidenceType.ATTRIBUTE,
                        kind = kind,
                        subjectKey = person.key,
                        objectKey = null,
                        objectText = value,
                        chapter = chapterIndex + 1,
                        paragraphIndex = slice.paragraphIndex,
                        start = slice.start,
                        end = slice.end,
                        quote = slice.text,
                        verified = direct,
                        support = if (direct) "DIRECT" else "INFERRED",
                        assertion = "AFFIRM",
                        refsJson = encodeRefs(refs),
                        anchorsJson = JSONObject().apply {
                            put("at", "p${slice.paragraphIndex + 1}")
                            put("quote", slice.text)
                            put("kind", kind)
                            put("group", "IDENTITY")
                            put("grade", grade ?: "C")
                            put("state", state)
                            put("scope", "现场")
                            put("mode", "叙述")
                            put("polarity", "肯定")
                        }.let { "[$it]" },
                        mode = "叙述", polarity = "肯定", storyScope = "现场",
                        grade = grade ?: "C", state = state,
                    ),
                )
            }
        }
        for (person in people) {
            addIdentityFact(person, "GENDER", person.gender.value, person.gender.state,
                person.gender.grade, person.gender.refs)
            addIdentityFact(person, "AGE", person.age.value, person.age.state,
                person.age.grade, person.age.refs)
        }
        for (edge in result.edges) {
            val range = edge.refs.firstOrNull() ?: continue
            val slice = sliceByNo[range.first] ?: continue
            val rightPerson = people.firstOrNull { it.key == edge.right }
            val leftPerson = people.firstOrNull { it.key == edge.left }
            val target = rightPerson?.name.orEmpty()
            val objectKey = rightPerson?.key
            val strong = isStrongAction(edge.grade, edge.polarity, edge.mode, edge.scope,
                edge.refs.isNotEmpty(), requireAffirm = edge.kind == "SAME")
            when (edge.kind) {
                "SAME" -> {
                    if (!strong) continue
                    evidence.add(
                        Stage2Evidence(
                            type = RaEvidenceType.ALIAS_EQUAL, kind = "ALIAS_EQUAL", subjectKey = edge.left,
                            objectKey = objectKey, objectText = target, chapter = chapterIndex + 1,
                            paragraphIndex = slice.paragraphIndex, start = slice.start, end = slice.end,
                            quote = slice.text, verified = true,
                            support = "DIRECT", assertion = "AFFIRM",
                            anchorsJson = "[${JSONObject().apply {
                                put("at", "p${slice.paragraphIndex + 1}"); put("quote", slice.text)
                                put("kind", "ALIAS_EQUAL"); put("group", "IDENTITY")
                                put("grade", edge.grade); put("state", "已确认")
                                put("mode", edge.mode); put("polarity", edge.polarity); put("scope", edge.scope)
                            }}]",
                            mode = edge.mode, polarity = edge.polarity, storyScope = edge.scope,
                            grade = edge.grade, state = "已确认", refsJson = encodeRefs(edge.refs),
                        ),
                    )
                    // ALIAS_EQUAL 是对称的：只给左端点记证物会让右端点另行建档/漏记 BATCH_PROOF 别名。
                    // 两端都在本章人物表时补一条同源同锚的镜像证物，是否同人仍由原文谓词双端核验。
                    val mirror = leftPerson?.name.orEmpty()
                    if (leftPerson != null && mirror.isNotEmpty() && mirror != target) {
                        evidence.add(
                            Stage2Evidence(
                                type = RaEvidenceType.ALIAS_EQUAL, kind = "ALIAS_EQUAL", subjectKey = edge.right,
                                objectKey = leftPerson.key, objectText = mirror, chapter = chapterIndex + 1,
                                paragraphIndex = slice.paragraphIndex, start = slice.start, end = slice.end,
                                quote = slice.text, verified = true,
                                support = "DIRECT", assertion = "AFFIRM",
                                anchorsJson = "[${JSONObject().apply {
                                    put("at", "p${slice.paragraphIndex + 1}"); put("quote", slice.text)
                                    put("kind", "ALIAS_EQUAL"); put("group", "IDENTITY")
                                    put("grade", edge.grade); put("state", "已确认")
                                    put("mode", edge.mode); put("polarity", edge.polarity); put("scope", edge.scope)
                                }}]",
                                mode = edge.mode, polarity = edge.polarity, storyScope = edge.scope,
                                grade = edge.grade, state = "已确认", refsJson = encodeRefs(edge.refs),
                            ),
                        )
                    }
                }
                "DIFFERENT" -> {
                    if (!strong) continue
                    evidence.add(
                        Stage2Evidence(
                            type = RaEvidenceType.CONTRADICTION, kind = "CONTRADICTION", subjectKey = edge.left,
                            objectKey = objectKey, objectText = target, chapter = chapterIndex + 1,
                            paragraphIndex = slice.paragraphIndex, start = slice.start, end = slice.end,
                            quote = slice.text, verified = true,
                            support = "DIRECT", assertion = "DENY",
                            anchorsJson = "[${JSONObject().apply {
                                put("at", "p${slice.paragraphIndex + 1}"); put("quote", slice.text)
                                put("kind", "CONTRADICTION"); put("group", "IDENTITY")
                                put("grade", edge.grade); put("state", "已确认")
                                put("mode", edge.mode); put("polarity", edge.polarity); put("scope", edge.scope)
                            }}]",
                            mode = edge.mode, polarity = edge.polarity, storyScope = edge.scope,
                            grade = edge.grade, state = "已确认", refsJson = encodeRefs(edge.refs),
                        ),
                    )
                }
                // SHARES_BODY / IMPERSONATES 永不转 SAME；作为身份边由后续服务落 ra_identity_link。
                else -> Unit
            }
        }
        // 强别名（A/B、肯定、非传闻/推测/模仿、有原文引用）转为 ALIAS_EQUAL 证物：
        // 客体未必是本槽人物（如旁白揭示“张三就是青衣客”），既有证据链接口按 objectText 处理。
        for (person in people) {
            for (alias in person.aliases) {
                if (!isStrongAction(alias.grade, alias.polarity, alias.mode, "现场", alias.refs.isNotEmpty())) continue
                if (people.any { it !== person && it.name == alias.surface }) continue
                for (range in alias.refs) {
                    val slice = sliceByNo[range.first] ?: continue
                    evidence.add(
                        Stage2Evidence(
                            type = RaEvidenceType.ALIAS_EQUAL,
                            kind = "ALIAS_EQUAL",
                            subjectKey = person.key,
                            objectKey = null,
                            objectText = alias.surface,
                            chapter = chapterIndex + 1,
                            paragraphIndex = slice.paragraphIndex,
                            start = slice.start,
                            end = slice.end,
                            quote = slice.text,
                            detail = alias.surface,
                            scope = RaEvidenceScope.MAIN_TEXT,
                            verified = true,
                            support = "DIRECT",
                            assertion = "AFFIRM",
                            anchorsJson = JSONObject().apply {
                                put("at", "p${slice.paragraphIndex + 1}")
                                put("quote", slice.text)
                                put("subject", person.name)
                                put("kind", "ALIAS_EQUAL")
                                put("grade", alias.grade)
                                put("state", "已确认")
                                put("mode", alias.mode)
                                put("polarity", alias.polarity)
                                put("scope", "现场")
                            }.let { "[$it]" },
                            mode = alias.mode, polarity = alias.polarity, grade = alias.grade, state = "已确认",
                            refsJson = encodeRefs(alias.refs),
                        ),
                    )
                }
            }
        }
        // 声态的原文 refs 必须同其他证物一起持久化；方案持有真实 RaEvidence 主键。
        for (voice in result.voices.filter { it.eligibleForCasting }) {
            for (range in voice.refs) {
                val slice = sliceByNo[range.first] ?: continue
                evidence.add(Stage2Evidence(
                    type = RaEvidenceType.VOICE_STATE, kind = "VOICE_STATE", subjectKey = voice.sub,
                    objectKey = null, objectText = voice.label, detail = voice.targetDesc,
                    chapter = chapterIndex + 1, paragraphIndex = slice.paragraphIndex,
                    start = slice.start, end = slice.end, quote = slice.text,
                    verified = true, support = "DIRECT", assertion = "AFFIRM",
                    grade = voice.grade, mode = voice.mode, polarity = voice.polarity,
                    storyScope = voice.scope, refsJson = encodeRefs(voice.refs),
                ))
            }
        }
        return Stage2Payload(
            seqMap = seqMap,
            speakers = speakers.map { it.toStage2Speaker() },
            mentions = mentions.map { it.toStage2Speaker() },
            evidence = evidence.map { e ->
                val slice = slices.firstOrNull {
                    it.paragraphIndex == e.paragraphIndex && it.start == e.start && it.end == e.end
                }
                if (slice == null || e.refsJson.isNotBlank()) e else e.copy(
                    refsJson = org.json.JSONArray().put(
                        org.json.JSONArray().put(slice.sliceNo).put(slice.sliceNo),
                    ).toString(),
                )
            },
        )
    }

    private fun encodeRefs(refs: List<IntRange>): String =
        org.json.JSONArray(refs.map { listOf(it.first, it.last) }).toString()

    private fun PersonObs.toStage2Speaker() = Stage2Speaker(
        key = key,
        name = name,
        // 强动作门禁同样约束精确身份索引：D 级/传闻/推测/模仿/否定/无引用别名只留观察，
        // 绝不作为 exactTargets / uniqueAliasTarget 的直接身份锚。
        aliases = aliases.filter {
            isStrongAction(it.grade, it.polarity, it.mode, "现场", it.refs.isNotEmpty())
        }.map { it.surface }.filter { it != name },
        roleType = if (key == "L_PENDING") "路人" else roleType,
        gender = gender.value,
        ageBand = age.value,
        genderSource = if (gender.state == "已确认" && gender.grade in setOf("A", "B")) "explicit" else "inferred",
        ageSource = if (age.state == "已确认" && age.grade in setOf("A", "B")) "explicit" else "inferred",
    )

    /**
     * 把 S2 产出的 `SHARES_BODY` / `IMPERSONATES` 身份边与 `risks` 分裂风险
     * 落入 `ra_identity_link` / `ra_split_risk`（前后台共用，幂等）。
     */
    suspend fun persistEdgesAndRisks(
        bookKey: String,
        edges: List<EdgeObs>,
        risks: List<RiskObs>,
        keyToCharacter: Map<String, String>,
        characters: io.legado.app.domain.gateway.RaCharacterGateway,
    ) {
        val now = System.currentTimeMillis()
        for (edge in edges) {
            if (edge.kind != "SHARES_BODY" && edge.kind != "IMPERSONATES") continue
            if (!isStrongAction(edge.grade, edge.polarity, edge.mode, edge.scope, edge.refs.isNotEmpty())) continue
            val leftId = keyToCharacter[edge.left] ?: continue
            val rightId = keyToCharacter[edge.right] ?: continue
            if (leftId == rightId) continue
            val (a, b) = if (leftId <= rightId) leftId to rightId else rightId to leftId
            val linkKind = io.legado.app.domain.model.readaloud.v4.RaLinkKind.fromStorage(edge.kind)
            characters.saveLink(
                io.legado.app.domain.model.readaloud.v4.RaIdentityLink(
                    id = "lnk_${linkKind.storageValue.lowercase()}_${a}_${b}",
                    bookKey = bookKey,
                    aCharacterId = a,
                    bCharacterId = b,
                    kind = linkKind,
                    source = "ai",
                    createdAt = now,
                ),
            )
        }
        for (risk in risks) {
            val leftId = keyToCharacter[risk.left] ?: continue
            val rightId = risk.right?.let { keyToCharacter[it] }
            characters.saveSplitRisk(
                bookKey = bookKey,
                characterId = leftId,
                candidateCharacterId = rightId,
                surface = risk.surface,
                reason = risk.reason,
                evidenceIds = emptyList(),
            )
        }
    }
}
