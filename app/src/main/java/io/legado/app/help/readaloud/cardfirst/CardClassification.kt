package io.legado.app.help.readaloud.cardfirst

import io.legado.app.domain.gateway.AppearanceAnchor
import io.legado.app.domain.gateway.RoleWords
import io.legado.app.domain.model.readaloud.cards.CardDocument
import io.legado.app.utils.ChapterLabels

internal fun CardUserConstraint.manualType(): String? = lockedValues["roleType"] ?: overrides
    .filter { it.fieldKey == "roleType" && !it.deleted }.maxByOrNull { it.revision }?.value

internal fun CardDocument.classified(words: RoleWords, manual: String?, witness: AppearanceAnchor?): CardDocument {
    val prior = firstAppearanceIndex?.let { AppearanceAnchor(it, firstAppearanceLabel, firstAppearanceProof) }
    val choice = words.decide(base.name.value, base.roleType.value, manual, prior, witness)
    if (choice.name.isBlank() || ChapterLabels.hasPasserbySuffix(choice.name))
        throw CardContractException("base.name", "主名为空或带有多重章标")
    val aliases = if (choice.type == "路人") emptyList() else base.aliases.filterNot {
        words.banned(it.value) || RoleWords.key(it.value) == RoleWords.key(choice.name)
    }.distinctBy { RoleWords.key(it.value) }
    return copy(base = base.copy(name = base.name.copy(value = choice.display),
        roleType = base.roleType.copy(value = choice.type), aliases = aliases),
        firstAppearanceIndex = choice.anchor?.index, firstAppearanceLabel = choice.anchor?.label.orEmpty(),
        firstAppearanceProof = choice.anchor?.proof.orEmpty(), classification = choice.audit)
}

/** Speech may only change the display anchor, not reclassify a previously published card. */
internal fun CardDocument.withWitness(index: Int, label: String, source: String): CardDocument {
    if (index >= (firstAppearanceIndex ?: Int.MAX_VALUE)) return this
    val clean = RoleWords.clean(base.name.value)
    val display = if (base.roleType.value == "路人") ChapterLabels.passerbyName(clean, label) else clean
    return copy(base = base.copy(name = base.name.copy(value = display)), firstAppearanceIndex = index,
        firstAppearanceLabel = label, firstAppearanceProof = source)
}
