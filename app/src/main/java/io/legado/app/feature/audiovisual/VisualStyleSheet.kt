package io.legado.app.feature.audiovisual

import android.content.ClipData
import android.content.ClipboardManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.graphics.toColorInt
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.CachePolicy
import io.legado.app.data.repository.RaJsonCodec
import io.legado.app.help.readaloud.visual.VisualStyleCard
import io.legado.app.help.readaloud.visual.VisualStyleStore
import io.legado.app.ui.widget.components.AppFloatingActionButton
import io.legado.app.ui.widget.components.AppTextField
import io.legado.app.ui.widget.components.modalBottomSheet.AppModalBottomSheet
import io.legado.app.ui.widget.components.settingItem.TinyClickableSettingItem
import io.legado.app.ui.widget.components.settingItem.TinyDropdownSettingItem
import io.legado.app.utils.toastOnUi
import java.util.UUID

private val aspectLabels = linkedMapOf("" to "跟随全局", "auto" to "自适应", "9:16" to "9:16 竖屏", "16:9" to "16:9 横屏")
private val skins = listOf("skin_scroll", "skin_glass", "skin_cyber", "skin_parchment", "skin_noir", "skin_galgame")
private fun VisualStyleCard.accent() = runCatching { Color(accentColor.toColorInt()) }.getOrDefault(Color(0xFF5E4494))

@Composable
private fun Cover(card: VisualStyleCard, modifier: Modifier, version: Long, draft: ByteArray? = null) {
    val context = LocalContext.current
    Box(modifier) {
        val accent = card.accent()
        Canvas(Modifier.fillMaxSize()) {
            drawRect(Brush.linearGradient(listOf(Color(0xff161730), accent)))
            val origin = Offset(size.width * (.25f + skins.indexOf(card.dialogSkinId) * .1f), size.height * .38f)
            drawCircle(Color.White.copy(.32f), size.height * .18f, origin)
            repeat(9) { drawCircle(Color.White.copy(.16f), size.height * (.3f + it * .12f), origin, style = Stroke(1.dp.toPx())) }
        }
        val data = draft ?: card.previewPath.ifBlank { if (card.builtin) "file:///android_asset/style_previews/${card.id}.webp" else "" }
        if (data != "") {
            val request = remember(data, version) { ImageRequest.Builder(context).data(data)
                .memoryCachePolicy(if (card.previewPath.isNotEmpty()) CachePolicy.DISABLED else CachePolicy.ENABLED).build() }
            AsyncImage(request, "${card.name}样图", Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        }
    }
}

@Composable
internal fun PlanStyleCards(state: AudioVisualUiState, send: (PlanIntent) -> Unit, choose: () -> Unit) {
    val card = state.cards.firstOrNull { it.id == state.style } ?: return
    var aspect by rememberSaveable { mutableStateOf(false) }
    val shape = RoundedCornerShape(16.dp)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        val tile = Modifier.weight(1f).height(158.dp).clip(shape).background(MaterialTheme.colorScheme.surface)
        Column(tile.testTag("plan-style")) {
            Box(Modifier.fillMaxWidth().height(98.dp).clickable(onClick = choose)) {
                Cover(card, Modifier.fillMaxSize(), state.previewVersion)
                Text("点卡片选画风", Modifier.padding(7.dp).background(Color.Black.copy(.56f), CircleShape).padding(6.dp, 2.dp),
                    color = Color.White, style = MaterialTheme.typography.labelSmall)
            }
            Row(Modifier.fillMaxWidth().padding(start = 10.dp, top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(card.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(if (state.locked) "已锁定" else "自动", style = MaterialTheme.typography.labelSmall)
                }
                IconButton(onClick = { send(PlanIntent.Lock(if (state.locked) null else card.id)) }) {
                    Icon(if (state.locked) Icons.Default.Lock else Icons.Default.LockOpen, "切换锁定/自动")
                }
            }
        }
        Column(tile.testTag("plan-aspect").clickable { aspect = true }.padding(12.dp), verticalArrangement = Arrangement.SpaceBetween) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("本书画幅", Modifier.background(MaterialTheme.colorScheme.primaryContainer, CircleShape).padding(8.dp, 3.dp),
                    color = MaterialTheme.colorScheme.onPrimaryContainer, style = MaterialTheme.typography.labelMedium)
                Icon(Icons.Default.AspectRatio, null)
            }
            Column {
                Text(aspectLabels[state.aspect].orEmpty(), style = MaterialTheme.typography.titleMedium)
                Text("点击切换本书默认画幅", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
    if (aspect) AppModalBottomSheet(show = true, title = "本书画幅", onDismissRequest = { aspect = false }) {
        aspectLabels.forEach { (key, title) -> TinyClickableSettingItem(title = title, onClick = {
            send(PlanIntent.Aspect(key)); aspect = false
        }) }
    }
}

@Composable
internal fun VisualStyleSheet(state: AudioVisualUiState, preview: StylePreview, send: (PlanIntent) -> Unit, dismiss: () -> Unit) {
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    val id = editing
    if (id != null) {
        val original = state.cards.find { it.id == id }
        StyleEditor(original ?: VisualStyleCard(id, "", "", ""), original == null, preview, state.previewVersion, send) { editing = null }
        return
    }
    AppModalBottomSheet(show = true, title = "选择画风卡", onDismissRequest = dismiss, animateContentSize = false,
        endAction = { IconButton(onClick = dismiss) { Icon(Icons.Default.Close, "关闭") } }) {
        Box(Modifier.fillMaxWidth().testTag("picker-sheet")) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 78.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("单击选中并锁定，再次单击回归自动", style = MaterialTheme.typography.bodySmall)
                state.cards.chunked(2).forEach { pair ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        pair.forEach { card ->
                            val locked = state.locked && card.id == state.style
                            val shape = RoundedCornerShape(14.dp)
                            val primary = MaterialTheme.colorScheme.primary
                            Column(Modifier.weight(1f).clip(shape).background(MaterialTheme.colorScheme.surface)
                                .testTag("style-${card.id}").semantics { selected = locked }
                                .border(if (locked) 2.dp else 1.dp, if (locked) primary else MaterialTheme.colorScheme.outlineVariant, shape)
                                .clickable { send(PlanIntent.Lock(if (locked) null else card.id)) }) {
                                Box(Modifier.fillMaxWidth().height(96.dp).testTag("cover-${card.id}")) {
                                    Cover(card, Modifier.fillMaxSize(), state.previewVersion)
                                    if (locked) Text("✓ 已锁定", Modifier.padding(6.dp).background(primary, CircleShape).padding(6.dp, 2.dp),
                                        color = MaterialTheme.colorScheme.onPrimary, style = MaterialTheme.typography.labelSmall)
                                    IconButton(onClick = { editing = card.id }, Modifier.align(Alignment.TopEnd).padding(6.dp).size(30.dp)
                                        .background(Color.Black.copy(.55f), CircleShape)) { Icon(Icons.Default.Edit, "编辑${card.name}", Modifier.size(16.dp), tint = Color.White) }
                                }
                                Row(Modifier.padding(10.dp, 8.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Text(card.name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                                    Box(Modifier.size(12.dp).background(card.accent(), CircleShape))
                                }
                            }
                        }
                        if (pair.size == 1) Spacer(Modifier.weight(1f))
                    }
                }
            }
            AppFloatingActionButton({ editing = UUID.randomUUID().toString() }, Modifier.align(Alignment.BottomEnd).testTag("new-style"), "新建画风卡", Icons.Default.Add)
        }
    }
}

@Composable
private fun StyleEditor(card: VisualStyleCard, new: Boolean, preview: StylePreview, version: Long, send: (PlanIntent) -> Unit, close: () -> Unit) {
    var json by rememberSaveable(card.id) { mutableStateOf(RaJsonCodec.encode(card)) }
    val draft = remember(json) { RaJsonCodec.decode<VisualStyleCard>(json) }
    fun edit(value: VisualStyleCard) { json = RaJsonCodec.encode(value) }
    var more by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val clipboard = remember(context) { context.getSystemService(ClipboardManager::class.java) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) send(PlanIntent.Preview(draft, uri))
    }
    fun discard() { send(PlanIntent.DiscardPreview); close() }
    val valid = draft.name.isNotBlank() && draft.accentColor.matches(Regex("#[0-9a-fA-F]{6}")) && !preview.busy
    fun save(copy: Boolean) {
        if (!valid) { context.toastOnUi(if (preview.busy) "请等待样图生成完成" else "请填写名称和有效的强调色"); return }
        val next = draft.copy(name = draft.name.trim())
        send(PlanIntent.Save(if (copy) next.copy(id = UUID.randomUUID().toString(), builtin = false) else next))
        close()
    }
    AppModalBottomSheet(show = true, title = if (new) "新建画风卡" else "编辑画风卡", onDismissRequest = ::discard,
        animateContentSize = false, startAction = { IconButton(onClick = ::discard) { Icon(Icons.Default.Close, "关闭编辑") } },
        endAction = {
            Box {
                IconButton(onClick = { more = true }) { Icon(Icons.Default.MoreVert, "更多画风操作") }
                DropdownMenu(more, { more = false }) {
                    DropdownMenuItem(text = { Text("拷贝画风") }, onClick = {
                        more = false
                        clipboard?.setPrimaryClip(ClipData.newPlainText("画风", RaJsonCodec.encode(draft.copy(previewPath = ""))))
                    })
                    DropdownMenuItem(text = { Text("粘贴画风") }, onClick = {
                        more = false
                        runCatching {
                            val pasted = RaJsonCodec.decode<VisualStyleCard>(clipboard?.primaryClip?.getItemAt(0)?.text.toString())
                            require(pasted.dialogSkinId in skins)
                            edit(pasted.copy(id = card.id, builtin = card.builtin, previewPath = card.previewPath))
                        }.onFailure { context.toastOnUi("剪贴板中没有可用的画风卡") }
                    })
                }
            }
        }) {
        Box(Modifier.fillMaxWidth().testTag("editor-sheet").imePadding()) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 84.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.surfaceVariant)) {
                    Cover(draft, Modifier.fillMaxWidth().height(104.dp), version, preview.takeIf { it.id == card.id }?.image)
                    FlowRow {
                        TextButton(enabled = !preview.busy, onClick = { send(PlanIntent.Preview(draft)) }) { Text(if (preview.busy) "正在生成…" else "AI 生成样图") }
                        TextButton(enabled = !preview.busy, onClick = { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }) { Text("相册选图") }
                    }
                }
                AppTextField(draft.name, { edit(draft.copy(name = it)) }, Modifier.fillMaxWidth(), label = "名称")
                AppTextField(draft.desc, { edit(draft.copy(desc = it)) }, Modifier.fillMaxWidth(), label = "画风描述")
                AppTextField(draft.artPrompt, { edit(draft.copy(artPrompt = it)) }, Modifier.fillMaxWidth(), label = "画风提示词")
                AppTextField(draft.negativePrompt, { edit(draft.copy(negativePrompt = it)) }, Modifier.fillMaxWidth().testTag("negative-prompt"), label = "负面提示词")
                AppTextField(draft.accentColor, { edit(draft.copy(accentColor = it)) }, Modifier.fillMaxWidth(), label = "强调色 #RRGGBB")
                TinyDropdownSettingItem(title = "对话框皮肤", selectedValue = draft.dialogSkinId, entryValues = skins.toTypedArray(),
                    displayEntries = arrayOf("宣纸卷轴", "毛玻璃", "科技霓虹", "羊皮纸", "冷灰胶片", "轻漫柔边"), onValueChange = { edit(draft.copy(dialogSkinId = it)) })
                if (card.builtin) {
                    TinyClickableSettingItem(title = "另存为自定义卡", onClick = { save(true) })
                    TinyClickableSettingItem(title = "恢复默认", onClick = { send(PlanIntent.Restore(card.id)); discard() })
                } else if (!new) TinyClickableSettingItem(title = "删除自定义卡", onClick = { send(PlanIntent.Delete(card.id)); discard() })
            }
            AppFloatingActionButton({ save(false) }, Modifier.align(Alignment.BottomEnd).testTag("save-style"), "保存画风", Icons.Default.Save)
        }
    }
}
