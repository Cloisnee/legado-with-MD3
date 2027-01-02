package io.legado.app.support

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasText

/** 区分浮层中可选的菜单项和标题、已选胶囊、底下档案里同名的纯文本。 */
internal fun menuEntry(text: String) = hasText(text) and SemanticsMatcher.keyIsDefined(SemanticsProperties.Selected)
