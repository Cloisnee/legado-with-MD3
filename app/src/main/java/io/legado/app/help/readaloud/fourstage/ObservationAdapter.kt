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
            val range = fact.refs.firstOrNull() ?: continue
            val slice = sliceByNo[range.first] ?: continue
            val type = when {
                fact.group == ObsGroup.RELATION -> RaEvidenceType.RELATION
                fact.group == ObsGroup.IDENTITY && fact.subKind == "性别" -> RaEvidenceType.ATTRIBUTE
                fact.group == ObsGroup.IDENTITY && fact.subKind == "年龄" -> RaEvidenceType.ATTRIBUTE
                fact.group == ObsGroup.APPEARANCE -> RaEvidenceType.APPEARANCE
                else -> RaEvidenceType.ATTRIBUTE
            }
            val objectText = when (type) {
                RaEvidenceType.RELATION -> {
                    val target = fact.other?.let { key -> people.firstOrNull { it.key == key }?.name.orEmpty() }
                    "$target|${fact.subKind}|${fact.other.orEmpty()}"
                }
                else -> fact.value
            }
            evidence.add(
                Stage2Evidence(
                    type = type,
                    kind = if (type == RaEvidenceType.ATTRIBUTE) fact.subKind else type.storageValue,
                    subjectKey = fact.sub,
                    objectKey = fact.other,
                    objectText = objectText,
                    chapter = chapterIndex + 1,
                    paragraphIndex = slice.paragraphIndex,
                    start = slice.start,
                    end = slice.end,
                    quote = slice.text,
                    // 属性/事件观察仅为存档线索；强验证只属于身份等同/反证。
                    verified = false,
                    support = if (fact.grade in setOf("A", "B")) "DIRECT" else "INFERRED",
                    assertion = if (fact.polarity == "否定") "DENY" else "AFFIRM",
                    anchorsJson = JSONObject().apply {
                        put("at", "p${slice.paragraphIndex + 1}")
                        put("quote", slice.text)
                        put("kind", fact.subKind)
                        put("group", fact.group.storage)
                        put("grade", fact.grade)
                        put("scope", fact.scope)
                        put("mode", fact.mode)
                        put("polarity", fact.polarity)
                    }.let { "[$it]" },
                ),
            )
        }
        for (edge in result.edges) {
            val range = edge.refs.firstOrNull() ?: continue
            val slice = sliceByNo[range.first] ?: continue
            val rightPerson = people.firstOrNull { it.key == edge.right }
            val leftPerson = people.firstOrNull { it.key == edge.left }
            val target = edge.external ?: rightPerson?.name.orEmpty()
            val objectKey = rightPerson?.key
            when (edge.kind) {
                "SAME" -> {
                    evidence.add(
                        Stage2Evidence(
                            type = RaEvidenceType.ALIAS_EQUAL, subjectKey = edge.left,
                            objectKey = objectKey, objectText = target, chapter = chapterIndex + 1,
                            paragraphIndex = slice.paragraphIndex, start = slice.start, end = slice.end,
                            quote = slice.text, verified = edge.grade in setOf("A", "B"),
                            support = "DIRECT", assertion = "AFFIRM",
                            anchorsJson = "[${JSONObject().apply { put("at", "p${slice.paragraphIndex + 1}"); put("quote", slice.text) }}]",
                        ),
                    )
                    // ALIAS_EQUAL 是对称的：只给左端点记证物会让右端点另行建档/漏记 BATCH_PROOF 别名。
                    // 两端都在本章人物表时补一条同源同锚的镜像证物，是否同人仍由原文谓词双端核验。
                    val mirror = leftPerson?.name.orEmpty()
                    if (leftPerson != null && edge.external == null && mirror.isNotEmpty() && mirror != target) {
                        evidence.add(
                            Stage2Evidence(
                                type = RaEvidenceType.ALIAS_EQUAL, subjectKey = edge.right,
                                objectKey = leftPerson.key, objectText = mirror, chapter = chapterIndex + 1,
                                paragraphIndex = slice.paragraphIndex, start = slice.start, end = slice.end,
                                quote = slice.text, verified = edge.grade in setOf("A", "B"),
                                support = "DIRECT", assertion = "AFFIRM",
                                anchorsJson = "[${JSONObject().apply { put("at", "p${slice.paragraphIndex + 1}"); put("quote", slice.text) }}]",
                            ),
                        )
                    }
                }
                "DIFFERENT" -> evidence.add(
                    Stage2Evidence(
                        type = RaEvidenceType.CONTRADICTION, subjectKey = edge.left,
                        objectKey = objectKey, objectText = target, chapter = chapterIndex + 1,
                        paragraphIndex = slice.paragraphIndex, start = slice.start, end = slice.end,
                        quote = slice.text, verified = edge.grade in setOf("A", "B"),
                        support = "DIRECT", assertion = "DENY",
                        anchorsJson = "[${JSONObject().apply { put("at", "p${slice.paragraphIndex + 1}"); put("quote", slice.text) }}]",
                    ),
                )
                // SHARES_BODY / IMPERSONATES 永不转 SAME；作为身份边由后续服务落 ra_identity_link。
                else -> Unit
            }
        }
        // 强别名（A/B、肯定、非传闻/推测/模仿）转为 ALIAS_EQUAL 证物：
        // 客体未必是本槽人物（如旁白揭示“张三就是青衣客”），既有证据链接口按 objectText 处理。
        for (person in people) {
            for (alias in person.aliases) {
                if (alias.grade !in setOf("A", "B") || alias.polarity != "肯定") continue
                if (alias.mode in setOf("传闻", "推测", "模仿")) continue
                if (people.any { it !== person && it.name == alias.surface }) continue
                val range = alias.refs.firstOrNull() ?: continue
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
                        }.let { "[$it]" },
                    ),
                )
            }
        }
        return Stage2Payload(
            seqMap = seqMap,
            speakers = speakers.map { it.toStage2Speaker() },
            mentions = mentions.map { it.toStage2Speaker() },
            evidence = evidence,
        )
    }

    private fun PersonObs.toStage2Speaker() = Stage2Speaker(
        key = key,
        name = name,
        aliases = aliases.map { it.surface }.filter { it != name },
        roleType = if (key == "L_PENDING") "路人" else roleType,
        gender = gender.value,
        ageBand = age.value,
        genderSource = if (gender.state == "已确认") "explicit" else "inferred",
        ageSource = if (age.state == "已确认") "explicit" else "inferred",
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
