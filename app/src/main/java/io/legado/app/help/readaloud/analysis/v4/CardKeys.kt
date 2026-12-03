package io.legado.app.help.readaloud.analysis.v4

/** 题面键：段 pN（一基）与段内片 pNuM（片一基）。 */
internal fun paraKey(index: Int) = "p${index + 1}"
internal fun unitKey(index: Int, unit: Int) = "${paraKey(index)}u${unit + 1}"
