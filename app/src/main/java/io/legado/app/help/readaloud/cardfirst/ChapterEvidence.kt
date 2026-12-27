package io.legado.app.help.readaloud.cardfirst

import io.legado.app.data.entities.readaloud.RaSegmentEntity
import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.domain.model.readaloud.cards.*
import org.json.JSONArray

/** Resolve the two independent proofs: attributed S1 presence and a published, fully mapped utterance. */
internal object ChapterEvidence {
    private val vague = setOf("他们", "她们", "有人", "众人", "大家", "对方", "此人", "一些人", "人群", "那人")
    private val speak = listOf("道", "说", "问", "答", "喊", "叫", "喝", "开口", "出声", "低语", "斥")
    private val emptyReasons = vague + setOf("他","她","它","我","你","本章","出现","出现了","出场","提及","见原文","根据原文","根据上下文","同上","在场","无","未知","原文","无变化","有出场","有出现","有被提及","出现过","出场过","有登场","登场","登场了","登场过","出场了","有提及","被提及","null")
    fun specific(reason: String): Boolean {
        val key = CardDesign.key(reason).removePrefix("本章")
        return key.isNotBlank() && key !in emptyReasons && !key.startsWith("前情") && !key.startsWith("后续") &&
            !key.startsWith("昨日的") && !CardExtractionContract.isAbsentChapterText(key) &&
            !Regex("(?:正式|临时)编号[0-9]+").matches(key)
    }
    fun selected(entries: List<ChapterPresence>) = entries.sortedWith(compareByDescending<ChapterPresence> { it.kind == "出场" }
        .thenByDescending { it.source == "S1" }.thenByDescending { it.refs.isNotEmpty() }).first()
    fun describe(p: ChapterPresence) = "${p.kind} · ${p.reason}" + if (p.refs.isEmpty()) "（未定位切片）" else ""
    internal fun inferred(reason: String) = listOf("推断","推测","默认","常识","无线索","猜测","用户","无依据","不详").any(reason::contains)
    private fun root(value: String): String {
        val valueName = CardTextUtils.baseName(value).substringBefore('(')
        return if (CardTextUtils.isGeneric(valueName)) CardTextUtils.genericBaseName(valueName) else valueName
    }

    private val ageMarkers = mapOf(
        "幼年" to listOf("幼年", "幼儿", "稚童", "学龄前", "幼兽", "幼崽", "幼犬"),
        "少年" to listOf("少年", "少女", "小学生", "初中生"),
        "青年" to listOf("青年", "成年", "高中生", "大学生"),
        "中年" to listOf("中年", "年过三十五"),
        "老年" to listOf("老年", "老人", "年长", "苍老", "老翁", "老妪", "白发苍苍"),
    )
    private val statedAge = Regex("""(?<![0-9零一二三四五六七八九十百])([0-9]{1,3}|[一二三四五六七八九]?十[一二三四五六七八九]?|[零一二三四五六七八九])\s*岁""")
    private fun ageBand(raw: String): String {
        fun digit(c: Char?) = c?.let { "零一二三四五六七八九".indexOf(it) } ?: 0
        val years = raw.toIntOrNull() ?: if ('十' in raw) {
            (if (raw.startsWith('十')) 1 else digit(raw.first())) * 10 + digit(raw.substringAfter('十').firstOrNull())
        } else digit(raw.single())
        return when (years) {
            in 0..6 -> "幼年"
            in 7..15 -> "少年"
            in 16..35 -> "青年"
            in 36..64 -> "中年"
            else -> "老年"
        }
    }

    fun verify(input: ValidatedExtraction, slices: List<ChapterSlice>, history: List<CardHistoryView>): ValidatedExtraction {
        val rows = slices.associateBy { it.sliceNo }
        val (revisions, fresh) = input.extraction
        // Only already established names can identify an old card. A proposed rename or alias
        // must not supply the very evidence needed to approve it.
        val names = history.associate { it.cardId to (listOf(it.displayName) + it.aliases) } +
            fresh.associate { it.tempId to listOfNotNull(it.base.name.value, it.base.alias?.value) }
        val owners = names.flatMap { (id, values) -> values.map { root(it) to id } }.distinct().groupBy({it.first}, {it.second})
        // A retirement label in the same answer can separate old/new stages without
        // introducing a new lookup name (e.g. 赵六 → 赵六(少年)).
        val staged = revisions.mapNotNull { revision ->
            val fact = revision.baseUpdates?.name ?: return@mapNotNull null
            val original = names[revision.id]?.firstOrNull()?.let(::root) ?: return@mapNotNull null
            val label = fact.value.substringAfter('(', "").substringBefore(')')
            if (label.isNotEmpty() && original == root(fact.value) && !inferred(fact.reason) && fact.ev.any {
                    val text = rows[it]?.text.orEmpty(); original in text && label in text
                }) revision.id to label else null
        }.toMap()
        val labels = names.mapValues { (id, values) -> staged[id] ?:
            CardTextUtils.baseName(values.first()).substringAfter('(', "").substringBefore(')') }
        val claimed = fresh.flatMap { it.appearanceEv.flatMap { e -> e.slices }.distinct() }.groupingBy { it }.eachCount()
        fun terms(id: String) = names[id].orEmpty().map(::root).filter { it.length > 1 && it !in vague }
        fun direct(id: String, text: String) = terms(id).any { term ->
            term in text && owners.keys.none { it != term && term in it && it in text && term !in text.replace(it, "") } &&
                !(CardTextUtils.isGeneric(term) && ("${term}们" in text || "一群$term" in text))
        }
        // Lexical anchors, not a test for verbatim prose. A relationship or distinguishing feature
        // can connect the cited action to the speaker even when their display name is absent.
        val kin = listOf("妹妹","哥哥","姐姐","弟弟","母亲","父亲","儿子","女儿","丈夫","妻子")
        fun anchors(text: String) = text.windowed(2).filter { it.all(Char::isLetterOrDigit) }.toSet()
        // A relationship alone is not a locator: “张三的妹妹” cannot locate 林溪的妹妹.
        // Keep the attributed reason even when its citation must be dropped.
        val kinOwners = history.associate { person -> person.cardId to
            (person.document.details.identity.map { it.value } + person.document.summary.text) }
        fun linkedRelation(id: String, text: String, reason: String) = kin.any { relation ->
            if (relation !in text || relation !in reason) return@any false
            if ("的$relation" in text) {
                val owner = text.substringBefore("的$relation").takeLastWhile(Char::isLetter)
                if (owner.length >= 2 && (listOf(reason) + kinOwners[id].orEmpty()).none {
                        owner.takeLast(2) in it }) return@any false
            }
            val candidates = kinOwners.filterValues { facts -> facts.any { relation in it } }.keys
            val sharedAction = (anchors(reason) intersect anchors(text)).any { relation !in it &&
                it.none { c -> c in relation } && it !in setOf("原文", "出现", "本章", "提及", "正在") }
            (candidates.size == 1 && id in candidates) || (candidates.isEmpty() && sharedAction)
        }
        val ages = history.associate { it.cardId to it.ageBand } + fresh.associate { it.tempId to it.base.age.value }
        val stagesLinked = fresh.associate { it.tempId to it.linkedCards.map { link -> link.id }.toSet() }
        fun distinguish(id: String, reason: String): Boolean {
            val rivals = terms(id).flatMap { owners[it].orEmpty() }.distinct().minus(id)
            if (rivals.isEmpty() || terms(id).any { owners[it]?.size == 1 && it in reason }) return true
            val age = ages[id].orEmpty()
            if (age.isNotEmpty() && rivals.all { rival ->
                    val prior = ages[rival].orEmpty()
                    val linked = rival in stagesLinked[id].orEmpty() || id in stagesLinked[rival].orEmpty()
                    prior.isNotEmpty() && prior != age && linked &&
                        ageMarkers[age].orEmpty().any(reason::contains) && ageMarkers[prior].orEmpty().any(reason::contains)
                }) return true
            val stage = labels[id].orEmpty()
            if (rivals.all { labels[it] != stage }) return true
            val facts = history.firstOrNull { it.cardId == id }?.document?.details?.identity.orEmpty()
            return facts.any { fact -> fact.value in reason && history.none { other -> other.cardId in rivals &&
                other.document.details.identity.any { it.value == fact.value } } }
        }
        var dropped = 0
        data class ProofHint(val value: String, val reason: String, val slices: List<Int>)
        fun independentlySupportedHints(id: String, hints: List<ProofHint>): List<Int> = hints
            .filter { it.value.isNotBlank() && specific(it.reason) && !inferred(it.reason) }
            .flatMap { hint -> hint.slices.distinct().filter { no ->
                val text = rows[no]?.text.orEmpty()
                text.isNotBlank() && direct(id, text) && hint.value in text
            } }.distinct()

        fun prove(id: String, entries: List<AppearanceEvidence>, hints: List<ProofHint>, anonymous: Boolean = false): List<AppearanceEvidence> {
            val verified = entries.mapNotNull { ev ->
                val reason = ev.reason
                if (!specific(reason) || !distinguish(id, reason) || terms(id).any { !specific(CardDesign.key(reason).removePrefix(it)) }) return@mapNotNull null
                val refs = ev.slices.mapNotNull(rows::get).filter { it.text.isNotBlank() }
                val own = terms(id).flatMap(::anchors).toSet()
                val clue = anchors(reason).minus(setOf("本章","切片","原文","出场","提及"))
                val located = refs.filter { row ->
                    val text = row.text
                    val words = anchors(text)
                    val explicitOther = names.keys.any { it != id && direct(it,text) }
                    val relationship = linkedRelation(id, text, reason)
                    val descriptive = words.any { it in own && it in clue } && terms(id).any { term ->
                        term !in text && !CardTextUtils.isGeneric(term) && anchors(term).any { it in words } }
                    direct(id,text) || relationship || (!explicitOther && descriptive) ||
                        (anonymous && row.dialogue && claimed[row.sliceNo] == 1 && slices.count { it.text == text } == 1)
                }.mapTo(mutableSetOf()) { it.sliceNo }
                // Only extend across the explicitly supplied adjacent chain; never borrow the
                // next chapter, a gap, or an unrelated person's action.
                var changed: Boolean
                do {
                    changed = false
                    for (row in refs) {
                        val n = row.sliceNo
                        if (n in located || (n-1 !in located && n+1 !in located)) continue
                        if (names.keys.any { it != id && direct(it,row.text) } && !direct(id,row.text)) continue
                        if (kin.any { "的$it" in row.text } && !direct(id, row.text) && !linkedRelation(id, row.text, reason)) continue
                        if (row.dialogue || row.text.endsWith('：') || anchors(row.text).any(clue::contains) ||
                            (n-1 in located && row.text.first() in "他她它")) changed = located.add(n) || changed
                    }
                } while (changed)
                if (located.isEmpty() && !direct(id,reason) && kin.none(reason::contains) &&
                    (names.keys.any { it != id && direct(it,reason) } || refs.any { reason in it.text })) return@mapNotNull null
                ev.copy(slices = ev.slices.filter { it in located })
            }.distinct()
            dropped += entries.size - verified.size
            if (verified.isNotEmpty()) return verified
            return independentlySupportedHints(id, hints).mapNotNull { no ->
                val text = rows[no]?.text ?: return@mapNotNull null
                if (!distinguish(id,text)) return@mapNotNull null
                val speaking = speak.any(text::contains) && rows[no + 1]?.dialogue == true
                val who = names.getValue(id).first()
                AppearanceEvidence(if (speaking) "出场" else "提及", listOf(no),
                    if (speaking) "$who 的发言引导语连接下一片对白" else "第${no}片明确点名$who")
            }.take(1)
        }
        val genericEvidenceTerms = listOf(
            "原文", "本章", "根据", "明确", "事实", "记录", "更新", "人物", "信息", "内容", "证明", "确认", "说明", "表明",
            "出场", "提及", "出现", "关系", "妹妹", "姐姐", "哥哥", "弟弟", "母亲", "父亲", "儿子", "女儿", "丈夫", "妻子",
            "发来", "消息", "短信", "电话", "联系", "提到", "说到", "说道", "表示", "她们", "他们", "自己", "她", "他", "它",
        )
        fun stripEvidenceNoise(text: String, id: String): String =
            (genericEvidenceTerms + terms(id).distinct().sortedByDescending(String::length))
                .fold(text) { rest, token -> rest.replace(token, "") }
        fun corroboratesReason(id: String, reason: String, source: String): Boolean {
            if (reason.isBlank()) return false
            val candidate = stripEvidenceNoise(reason, id)
            val evidence = stripEvidenceNoise(source, id)
            if (candidate.length < 2) return false
            val meaningful = candidate.windowed(2).filter { gram -> gram.any(Char::isLetterOrDigit) }.toSet()
            return meaningful.count { it in evidence } >= 2
        }
        fun genderMarkers(value: String): List<String> = when (value) {
            "男" -> listOf("男性", "男子", "男生", "男声", "男人", "先生", "男孩", "雄性")
            "女" -> listOf("女性", "女子", "女生", "女声", "女人", "女士", "女孩", "雌性")
            else -> emptyList()
        }
        fun citedOwnerRows(id: String, numbers: List<Int>) = numbers.distinct().mapNotNull { no ->
            rows[no]?.text?.takeIf { it.isNotBlank() && direct(id, it) }
        }
        fun hasExactValueNearOwner(id: String, value: String, sources: List<String>): Boolean {
            if (value.length < 2) return false
            return sources.any { source ->
                val ownerOffsets = terms(id).flatMap { term ->
                    buildList { var at = source.indexOf(term); while (at >= 0) { add(at); at = source.indexOf(term, at + term.length) } }
                }
                var valueAt = source.indexOf(value)
                var found = false
                while (valueAt >= 0 && !found) {
                    found = ownerOffsets.any { kotlin.math.abs(it - valueAt) <= 28 }
                    valueAt = source.indexOf(value, valueAt + value.length)
                }
                found
            }
        }
        fun supportedFact(id: String, value: String, reason: String, numbers: List<Int>): Boolean {
            val sources = citedOwnerRows(id, numbers)
            if (sources.isEmpty()) return false
            if (value in ageMarkers) return sources.any { text ->
                val agesInText = statedAge.findAll(text).filter { ageBand(it.groupValues[1]) == value }.map { it.value }
                (ageMarkers.getValue(value).asSequence() + agesInText).any { marker ->
                    hasExactValueNearOwner(id, marker, listOf(text)) &&
                        listOf("不是", "并非", "还不到", "未满").none { it + marker in text }
                }
            }
            if (value in setOf("男", "女")) {
                return genderMarkers(value).any { marker -> marker in reason && hasExactValueNearOwner(id, marker, sources) }
            }
            return hasExactValueNearOwner(id, value, sources) || sources.any { corroboratesReason(id, reason, it) }
        }
        // Summaries and events are paraphrases, often spanning several non-adjacent rows.
        // Require an independently attributable citation in the group, not a verbatim quote.
        fun prose(id: String, evidence: List<AppearanceEvidence>, field: ExtractionText?, summary: Boolean): ExtractionText? {
            if (field == null || field.text.isBlank() || CardExtractionContract.isAbsentChapterText(field.text)) return null
            if (summary && !staticSummary(field.text, names[id].orEmpty())) return null
            val cited = field.ev.distinct().filter { !rows[it]?.text.isNullOrBlank() }
            val located = evidence.flatMap { it.slices }.toSet()
            return field.copy(ev = cited).takeIf { cited.any { no -> no in located || direct(id, rows.getValue(no).text) } }
        }
        val correctionMarkers = listOf(
            "不再", "从未", "不曾", "没有", "并非", "不是", "未曾", "没再", "已失去", "失去", "离开", "辞职", "辞去", "脱离", "退出",
            "改为", "变成", "转为", "取代", "错误", "更正", "纠正", "证伪", "澄清", "澄清了", "原来", "并未", "未有", "辍学",
        )
        fun hasCorrectionEvidence(id: String, numbers: List<Int>) = citedOwnerRows(id, numbers).any { source ->
            correctionMarkers.any { marker -> marker in source }
        }
        fun supportedRemoval(id: String, target: String, reason: String, numbers: List<Int>): Boolean {
            if (target.isBlank() || reason.isBlank() || inferred(reason) || !specific(reason)) return false
            return citedOwnerRows(id, numbers).any { source ->
                correctionMarkers.any { marker -> marker in source && marker in reason } &&
                    (target in reason || corroboratesReason(id, reason, source))
            }
        }
        fun supportedRelation(
            id: String, targetName: String, relation: String, reason: String, numbers: List<Int>, removal: Boolean = false,
        ): Boolean {
            if (reason.isBlank() || inferred(reason) || !specific(reason)) return false
            val targets = listOf(targetName).map(::root).filter { it.length > 1 }
            if (targets.isEmpty()) return false
            val sources = citedOwnerRows(id, numbers)
            return sources.any { source ->
                val targetPresent = targets.any { it in source }
                val reasonSupported = corroboratesReason(id, reason, source) ||
                    targetName in reason && relation.isNotBlank() && relation in reason
                val relationSupported = reasonSupported && relation.isNotBlank() && relation in source
                targetPresent && relationSupported && (!removal || correctionMarkers.any { it in source })
            }
        }
        val sameEntityMarkers = listOf("同一人物", "同一个人", "同一身体", "同一具身体", "同一存在", "同体")
        fun supportedLink(
            id: String, target: String, label: String, reason: String, numbers: List<Int>, removal: Boolean = false,
        ): Boolean {
            if (reason.isBlank() || inferred(reason) || !specific(reason)) return false
            val targetTerms = (names[target].orEmpty() + label).flatMap { name ->
                listOf(CardTextUtils.baseName(name), root(name))
            }.distinct().filter { it.length > 1 }
            if (targetTerms.isEmpty()) return false
            return citedOwnerRows(id, numbers).any { source ->
                val identityReason = corroboratesReason(id, reason, source) || sameEntityMarkers.any(reason::contains) &&
                    targetTerms.any { it in source }
                targetTerms.any { it in source } && identityReason &&
                    (!removal || correctionMarkers.any { it in source })
            }
        }
        val identityMarkers = listOf("就是", "便是", "正是", "其实是", "原来是", "本名", "原名", "真名", "又名", "也叫", "又叫",
            "改名", "更名", "名叫", "名为", "化名", "即是", "同一人", "同一个人", "同一人物")
        fun identityClaim(id: String, target: String, numbers: List<Int>): Boolean {
            if (target.isBlank() || target in terms(id)) return false
            return citedOwnerRows(id, numbers).any { source ->
                source.split('。', '！', '？', '；').any { clause ->
                    direct(id, clause.replace(target, "")) && hasExactValueNearOwner(id, target, listOf(clause)) &&
                        identityMarkers.any(clause::contains) && listOf("不是", "并非", "绝非", "不叫", "并不", "不是同一").none(clause::contains)
                }
            }
        }
        fun rename(id: String, fact: ExtractionFact): Boolean {
            if (inferred(fact.reason)) return false
            val newName = root(fact.value)
            if (newName !in terms(id)) return identityClaim(id, newName, fact.ev)
            // Stage disambiguation (e.g. 赵六 → 赵六(少年)) is not a new identity.
            val label = fact.value.substringAfter('(', "").substringBefore(')')
            return citedOwnerRows(id, fact.ev).any { newName in it && (label.isEmpty() || label in it) }
        }
        val valid = revisions.mapNotNull { item ->
            val update = item.baseUpdates
            val hints = listOfNotNull(update?.name?.let { ProofHint(it.value, it.reason, it.ev) }) +
                update?.addAliases.orEmpty().map { ProofHint(it.value, it.reason, it.ev) } +
                item.detailUpdates.fields().values.flatten().map { ProofHint(it.value, it.reason, it.ev) } +
                listOfNotNull(item.event?.takeUnless { CardExtractionContract.isAbsentChapterText(it.text) }
                    ?.let { ProofHint(it.text, "本章明确事件依据", it.ev) })
            val ev = prove(item.id, item.appearanceEv, hints)
            if (ev.isEmpty()) { dropped++; return@mapNotNull null }
            fun supported(numbers: List<Int>, value: String, reason: String) = supportedFact(item.id, value, reason, numbers)
            val verifiedName = update?.name?.takeIf { rename(item.id, it) }
            fun confirmed(f: ExtractionFact) = !inferred(f.reason) && supported(f.ev, f.value, f.reason)
            val details = item.detailUpdates
            // Remove only when this card's own cited slice contains a concrete correction.
            fun supportedItems(items: List<FactUpdate>) = items.filter { update ->
                if (inferred(update.reason)) return@filter false
                if (update.action == "remove") {
                    hasCorrectionEvidence(item.id, update.ev) &&
                        supportedRemoval(item.id, update.target, update.reason, update.ev)
                } else supported(update.ev, update.value, update.reason)
            }
            item.copy(appearanceEv = ev,
                baseUpdates = update?.copy(
                    age = update.age?.takeIf(::confirmed), gender = update.gender?.takeIf(::confirmed),
                    bodyForm = update.bodyForm?.takeIf(::confirmed),
                    roleType = update.roleType?.takeIf { fact ->
                        confirmed(fact) || fact.value == "核心" && !inferred(fact.reason) && verifiedName != null
                    },
                    name = verifiedName,
                    addAliases = update.addAliases.filter { alias -> !inferred(alias.reason) &&
                        citedOwnerRows(item.id, alias.ev).any { alias.value in it } }, removeAliases = update.removeAliases.filter(::confirmed),
                )?.takeUnless { it == BaseUpdates() },
                detailUpdates = DetailUpdates(supportedItems(details.identity), supportedItems(details.faction),
                    supportedItems(details.ability), supportedItems(details.appearance), supportedItems(details.personality),
                    supportedItems(details.speech), supportedItems(details.behavior)),
                relationAdds = item.relationAdds.filter {
                    supportedRelation(item.id, it.targetName, it.relation, it.reason, it.ev)
                },
                relationRemoves = item.relationRemoves.filter {
                    supportedRelation(item.id, it.targetName, it.relation, it.reason, it.ev, removal = true)
                },
                doubtUpdates = supportedItems(item.doubtUpdates),
                linkedCardAdds = item.linkedCardAdds.filter { supportedLink(item.id, it.id, it.label, it.reason, it.ev) },
                linkedCardRemoves = item.linkedCardRemoves.filter {
                    supportedLink(item.id, it.id, it.label, it.reason, it.ev, removal = true)
                },
                mergeInto = item.mergeInto?.takeIf { merge ->
                    !inferred(merge.reason) && terms(merge.id).any { identityClaim(item.id, it, merge.ev) }
                },
                portraitDesign = item.portraitDesign?.takeIf { supportedItems(details.appearance).isNotEmpty() },
                event = prose(item.id, ev, item.event, summary = false),
                summary = prose(item.id, ev, item.summary, summary = true),
            )
        }
        val added = fresh.mapNotNull { item ->
            val hints = listOf(ProofHint(item.base.name.value, item.base.name.reason, item.base.name.ev)) +
                listOfNotNull(item.base.alias?.let { ProofHint(it.value, it.reason, it.ev) }) +
                item.details.fields().values.flatten().map { ProofHint(it.value, it.reason, it.ev) } +
                listOfNotNull(item.event.takeUnless { CardExtractionContract.isAbsentChapterText(it.text) }
                    ?.let { ProofHint(it.text, "本章明确事件依据", it.ev) })
            val ev = prove(item.tempId, item.appearanceEv, hints,
                item.base.roleType.value == "路人" && CardTextUtils.isGeneric(item.base.name.value))
            if (ev.isEmpty()) { dropped++; return@mapNotNull null }
            fun checked(f: ExtractionFact) = f.copy(ev = f.ev.filter { no ->
                !inferred(f.reason) && supportedFact(item.tempId, f.value, f.reason, listOf(no))
            })
            val role = item.base.roleType.takeIf { fact ->
                fact.value == "核心" && item.base.name.ev.any { no ->
                    root(item.base.name.value) in rows[no]?.text.orEmpty()
                } || !inferred(fact.reason) && supportedFact(item.tempId, fact.value, fact.reason, fact.ev)
            }?.let(::checked) ?: item.base.roleType.copy(ev = emptyList())
            val supportedDetails = item.details.fields().mapValues { (_, facts) ->
                facts.map(::checked).filter { it.ev.isNotEmpty() }
            }
            val supportedAliases = item.base.alias?.let(::checked)?.takeIf { it.ev.isNotEmpty() }
            val supportedBodyForm = item.base.bodyForm?.let(::checked)
                ?.takeIf { it.ev.isNotEmpty() || it.reason.startsWith("默认") }
                ?: ExtractionFact("人形", "默认人形")
            val supportedRelations = item.relations.filter {
                supportedRelation(item.tempId, it.targetName, it.relation, it.reason, it.ev)
            }
            val supportedLinks = item.linkedCards.filter {
                supportedLink(item.tempId, it.id, it.label, it.reason, it.ev)
            }
            val linkedHistory = supportedLinks.mapNotNull { link -> history.firstOrNull { it.cardId == link.id } }
            val checkedAge = checked(item.base.age)
            val checkedGender = checked(item.base.gender)
            fun portraitForSupportedEvidence(): String? {
                val raw = item.portraitDesign ?: return null
                val animal = supportedBodyForm.value == "非人形"
                val originalHostPortrait = linkedHistory.firstOrNull()?.document?.portraitDesign.orEmpty()
                val borrowsHost = !animal && "宿主" in raw && originalHostPortrait.isNotBlank()
                val hasDirectPortraitEvidence = supportedDetails.getValue("appearance").isNotEmpty() ||
                    animal && (supportedDetails.getValue("identity").isNotEmpty() || supportedDetails.getValue("appearance").isNotEmpty()) ||
                    checkedAge.ev.isNotEmpty() || checkedGender.ev.isNotEmpty() || linkedHistory.isNotEmpty()
                if (!hasDirectPortraitEvidence) return null
                val design = if (borrowsHost) "沿用宿主原有面貌，$originalHostPortrait" else raw
                var clean = CardDesign.validPortrait(design, animal)
                val genderFromIdentity = linkedHistory.any {
                    it.document.base.gender.value == item.base.gender.value && it.document.base.gender.value in setOf("男", "女")
                }
                if (checkedGender.ev.isEmpty() && !genderFromIdentity) {
                    clean = clean.replace(Regex("年轻(?:男子|女子)|青年(?:男子|女子)|中年(?:男子|女性)|年长(?:老者|老妇)|年幼(?:男孩|女孩)|十几岁(?:少年|少女)"), "")
                        .replace(Regex("男性|女性|男子|女子|男孩|女孩|男童|女童|少男|少女"), "")
                }
                if (checkedAge.ev.isEmpty()) {
                    clean = clean.replace(Regex("二十五岁|三十岁|四十岁|五十岁|七十岁|十几岁|幼年|少年|青年|中年|老年|年轻|年长"), "")
                }
                return CardDesign.validPortrait(clean, animal).takeIf(String::isNotBlank)
            }
            val summary = prose(item.tempId, ev, item.summary, summary = true) ?: ExtractionText(item.base.name.value, emptyList())
            val event = prose(item.tempId, ev, item.event, summary = false) ?: ExtractionText()
            item.copy(appearanceEv = ev,
                base = item.base.copy(roleType = role, gender = checkedGender, age = checkedAge,
                    alias = supportedAliases, bodyForm = supportedBodyForm),
                details = ExtractionDetails(
                    identity = supportedDetails.getValue("identity"), faction = supportedDetails.getValue("faction"),
                    ability = supportedDetails.getValue("ability"), appearance = supportedDetails.getValue("appearance"),
                    personality = supportedDetails.getValue("personality"), speech = supportedDetails.getValue("speech"),
                    behavior = supportedDetails.getValue("behavior"),
                ),
                relations = supportedRelations, doubts = item.doubts.map(::checked).filter { it.ev.isNotEmpty() },
                linkedCards = supportedLinks,
                voiceFrom = item.voiceFrom?.takeIf { voice -> supportedLinks.any { it.id == voice } },
                portraitDesign = portraitForSupportedEvidence(),
                summary = summary, event = event)
        }
        val allowed = history.map { it.cardId }.toSet() + added.map { it.tempId }
        return input.copy(extraction = CardExtraction(valid, added.map { card ->
            card.copy(voiceFrom = card.voiceFrom?.takeIf { it in allowed }, linkedCards = card.linkedCards.filter { it.id in allowed })
        }), blankFactsDropped = input.blankFactsDropped + dropped)
    }

    fun staticSummary(text: String, names: List<String>): Boolean {
        if (text.isBlank() || CardExtractionContract.isAbsentChapterText(text)) return false
        val prose = names.filter { it.length > 1 }.fold(text) { rest, name -> rest.replace(name, "") }
        return listOf("本章", "本回", "这一章", "本节", "这章", "本段").none(prose::contains)
    }

    fun utterance(segment: RaSegmentEntity, slices: Map<Int, ChapterSlice>): List<Int> {
        if (segment.roleType != SpeechRoleType.Character.storageValue || segment.characterId.isNullOrBlank() ||
            segment.text.isBlank() || segment.surfaceName == "未指定角色") return emptyList()
        val raw = runCatching { JSONArray(segment.sliceNosJson) }.getOrNull() ?: return emptyList()
        if (raw.length() !in 1..slices.size) return emptyList()
        val ids = List(raw.length()) { raw.opt(it) as? Int ?: return emptyList() }
        if (ids.first() != segment.sliceNoStart || ids.last() != segment.sliceNoEnd || ids.zipWithNext().any { it.second != it.first + 1 }) return emptyList()
        val parts = ids.map { slices[it] ?: return emptyList() }
        if (parts.any { it.paragraphIndex != segment.paragraphIndex } || parts.first().start != segment.start ||
            parts.last().end != segment.end || parts.joinToString("") { it.text } != segment.text) return emptyList()
        return ids
    }
}
