package io.legado.app.feature.audiovisual

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil3.compose.AsyncImage
import io.legado.app.data.entities.readaloud.RaStoryboardShotEntity
import io.legado.app.data.entities.readaloud.RaVisualAssetEntity
import io.legado.app.ui.theme.LegadoTheme
import io.legado.app.ui.widget.components.alert.AppAlertDialog
import io.legado.app.ui.widget.components.card.GlassCard
import io.legado.app.ui.widget.components.tabRow.AppTabRow
import io.legado.app.ui.widget.components.text.AppText

private sealed interface GallerySelection {
    data class Portrait(val row:RaVisualAssetEntity):GallerySelection
    data class Shot(val row:RaStoryboardShotEntity):GallerySelection
}
private sealed interface GalleryForm {
    data class Evolve(val card:String):GalleryForm
    data class RedrawAsset(val row:RaVisualAssetEntity):GalleryForm
    data class RedrawShot(val row:RaStoryboardShotEntity):GalleryForm
}

@Composable
internal fun VisualGalleryTab(state:AudioVisualUiState,open:(String)->Unit,send:(PlanIntent)->Unit) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var selected by remember { mutableStateOf<GallerySelection?>(null) }
    var form by remember { mutableStateOf<GalleryForm?>(null) }
    var formText by rememberSaveable { mutableStateOf("") }
    var pickerTarget by remember { mutableStateOf<GallerySelection?>(null) }
    var pickerCard by remember { mutableStateOf<String?>(null) }
    var confirmClear by rememberSaveable { mutableStateOf(false) }
    val picker=rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri:Uri? ->
        if(uri!=null)pickerCard?.let { send(PlanIntent.ReplacePortrait(it,uri)) }
        pickerCard=null
        when(val target=pickerTarget) {
            is GallerySelection.Portrait -> if(uri!=null)send(PlanIntent.ReplaceAsset(target.row.id,uri))
            is GallerySelection.Shot -> if(uri!=null)send(PlanIntent.ReplaceShot(target.row.id,uri))
            null -> Unit
        }
        pickerTarget=null
    }
    AppTabRow(listOf("人物立绘", "章节分镜"),tab,{tab=it},isScrollable=false)
    if(!state.hasImageModels) AppText("未配置图像合成模型，仍可手动从相册换图",Modifier.padding(horizontal=12.dp,vertical=8.dp),style=LegadoTheme.typography.bodySmall)
    state.imageTasks.forEach { AppText(it,Modifier.padding(horizontal=12.dp),style=LegadoTheme.typography.labelSmall) }
    if(tab==0) {
        if(state.portraits.isEmpty()) AppText("暂无人物档案",Modifier.padding(12.dp))
        state.portraits.forEach { person ->
            val versions=state.assets.filter{it.internalCardId==person.id&&it.kind.startsWith("portrait_")}
                .sortedWith(compareBy<RaVisualAssetEntity>{when(it.kind){"portrait_base"->0;"portrait_appearance"->1;else->2}}.thenBy{it.appearanceVersion}.thenBy{it.emotionBucket})
            GlassCard(Modifier.fillMaxWidth(),cornerRadius=12.dp) {
                Column(Modifier.padding(12.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment=Alignment.CenterVertically,modifier=Modifier.fillMaxWidth()) {
                        if(person.path.isNotBlank()) AsyncImage(person.path,"${person.name}的人物立绘",Modifier.size(64.dp,76.dp).clip(RoundedCornerShape(8.dp)),contentScale=ContentScale.Crop)
                        Column(Modifier.weight(1f).padding(start=10.dp)) {
                            AppText(person.name,style=LegadoTheme.typography.titleSmall)
                            AppText(when {versions.any{it.status=="READY"}->"基准锚点与版本 ${versions.size} 张";person.path.isNotBlank()->"人物图片已就绪";else->"尚无立绘"},style=LegadoTheme.typography.bodySmall)
                        }
                        TextButton(onClick={open(person.id)}) { Text("详情",maxLines=1) }
                    }
                    if(versions.none{it.kind=="portrait_base"&&it.status=="READY"}) {
                        FlowRow(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick={send(PlanIntent.GeneratePortrait(person.id))}) { Text("生成立绘",maxLines=1) }
                            OutlinedButton(onClick={
                                pickerTarget=null;pickerCard=person.id
                                picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                            }) { Text("相册替换",maxLines=1) }
                        }
                    }
                    if(versions.isNotEmpty()) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                        versions.forEach { row ->
                            val title=when(row.kind){"portrait_base"->"基准锚点";"portrait_appearance"->"外观 v${row.appearanceVersion}";else->row.emotionBucket}
                            Column(Modifier.width(92.dp).clickable { selected=GallerySelection.Portrait(row) },horizontalAlignment=Alignment.CenterHorizontally) {
                                if(row.status=="READY"&&row.filePath.isNotBlank()) AsyncImage(row.filePath,title,
                                    Modifier.size(84.dp,96.dp).clip(RoundedCornerShape(8.dp)).clickable { selected=GallerySelection.Portrait(row) },contentScale=ContentScale.Crop)
                                else Box(Modifier.size(84.dp,96.dp).clip(RoundedCornerShape(8.dp)).background(LegadoTheme.colorScheme.surfaceContainer)) {
                                    AppText(statusText(row.status,row.failReason),Modifier.align(Alignment.Center).padding(4.dp),style=LegadoTheme.typography.labelSmall)
                                }
                                AppText(title,maxLines=1,overflow=TextOverflow.Ellipsis,style=LegadoTheme.typography.labelSmall)
                            }
                        }
                    }
                }
            }
        }
    } else {
        val rows=state.visualShots
        FlowRow(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(4.dp)) {
            OutlinedButton(onClick={send(PlanIntent.FillShots)},contentPadding=PaddingValues(horizontal=10.dp,vertical=8.dp)) {
                Text("补齐本章缺图",maxLines=1,style=LegadoTheme.typography.labelMedium)
            }
            OutlinedButton(onClick={send(PlanIntent.RedrawShots)},contentPadding=PaddingValues(horizontal=10.dp,vertical=8.dp)) {
                Text("重绘本章分镜",maxLines=1,style=LegadoTheme.typography.labelMedium)
            }
            OutlinedButton(onClick={confirmClear=true},contentPadding=PaddingValues(horizontal=10.dp,vertical=8.dp)) {
                Text("清理本书图片",maxLines=1,style=LegadoTheme.typography.labelMedium)
            }
        }
        if(rows.isEmpty()) AppText("本章还没有分镜，请先完成视听规划",Modifier.padding(12.dp))
        rows.chunked(2).forEach { pair ->
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                pair.forEach { shot ->
                    val image=shot.imagePath.isNotBlank()
                    GlassCard(Modifier.weight(1f).clickable { selected=GallerySelection.Shot(shot) },cornerRadius=10.dp) {
                        Column(Modifier.padding(8.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
                            if(image) AsyncImage(shot.imagePath,"镜头 ${shot.shotNo}",Modifier.fillMaxWidth().height(150.dp).clip(RoundedCornerShape(8.dp)),contentScale=ContentScale.Crop)
                            else Box(Modifier.fillMaxWidth().height(150.dp).clip(RoundedCornerShape(8.dp)).background(LegadoTheme.colorScheme.surfaceContainer)) {
                                AppText(statusText(shot.status,shot.failReason),Modifier.align(Alignment.Center).padding(8.dp),style=LegadoTheme.typography.bodySmall)
                            }
                            AppText("镜${shot.shotNo} · 第${shot.startLine}–${shot.endLine}行 · ${if(shot.shotType=="cg")"CG" else "空镜"}",style=LegadoTheme.typography.labelSmall)
                            AppText("${shot.aspect} · ${shot.sceneName}",style=LegadoTheme.typography.bodySmall)
                        }
                    }
                }
                if(pair.size==1) Spacer(Modifier.weight(1f))
            }
        }
    }
    val refreshedSelection=when(val item=selected) {
        is GallerySelection.Portrait -> state.assets.firstOrNull{it.id==item.row.id}?.let(GallerySelection::Portrait)
        is GallerySelection.Shot -> state.visualShots.firstOrNull{it.id==item.row.id}?.let(GallerySelection::Shot)
        null -> null
    }
    when(val item=refreshedSelection) {
        is GallerySelection.Portrait -> ImagePreview(item.row.filePath,item.row.promptText,"${state.portraits.firstOrNull{it.id==item.row.internalCardId}?.name?:"人物立绘"} · ${portraitTitle(item.row)}",{
            formText="";form=GalleryForm.Evolve(item.row.internalCardId)
        },if(item.row.source=="user") null else {
            { formText=item.row.promptText;form=GalleryForm.RedrawAsset(item.row) }
        },{
            pickerTarget=item;picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        },{send(PlanIntent.DeleteAsset(item.row.id));selected=null},{selected=null})
        is GallerySelection.Shot -> ImagePreview(item.row.imagePath,item.row.imagePrompt,"镜${item.row.shotNo} · ${item.row.sceneName} · ${item.row.camera} / ${item.row.transition}",null,if(item.row.modelId=="user") null else {
            { formText=item.row.imagePrompt;form=GalleryForm.RedrawShot(item.row) }
        },{
            pickerTarget=item;picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        },{send(PlanIntent.DeleteShot(item.row.id));selected=null},{selected=null})
        null -> Unit
    }
    val activeForm=form
    if(activeForm!=null) AppAlertDialog(show=true,onDismissRequest={form=null},title=when(activeForm){is GalleryForm.Evolve->"演进人物外观";is GalleryForm.RedrawAsset->"重画人物立绘";is GalleryForm.RedrawShot->"重绘分镜"},
        content={OutlinedTextField(formText,{formText=it},Modifier.fillMaxWidth().heightIn(min=110.dp),label={Text("外观变化或提示词")})},
        confirmText="提交生成",confirmEnabled=formText.isNotBlank(),onConfirm={
            when(activeForm){is GalleryForm.Evolve->send(PlanIntent.Evolve(activeForm.card,formText));is GalleryForm.RedrawAsset->send(PlanIntent.RegenerateAsset(activeForm.row.id,formText));is GalleryForm.RedrawShot->send(PlanIntent.RegenerateShot(activeForm.row.id,formText))}
            form=null;selected=null
        },dismissText="取消",onDismiss={form=null})
    if(confirmClear) AppAlertDialog(show=true,onDismissRequest={confirmClear=false},title="清理本书图片缓存",
        text="删除本书由 AI 生成的立绘与分镜缓存，保留手动上传图片。",confirmText="清理",onConfirm={send(PlanIntent.ClearBookImages);confirmClear=false},dismissText="取消",onDismiss={confirmClear=false})
}

@Composable
private fun ImagePreview(path:String,prompt:String,title:String,onEvolve:(()->Unit)?,onRedraw:(()->Unit)?,onReplace:()->Unit,onDelete:()->Unit,onClose:()->Unit) {
    Dialog(onDismissRequest=onClose,properties=DialogProperties(usePlatformDefaultWidth=false,decorFitsSystemWindows=false)) {
        Surface(Modifier.fillMaxSize(),color=LegadoTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().safeDrawingPadding().padding(12.dp)) {
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                    AppText(title,Modifier.weight(1f),style=LegadoTheme.typography.titleSmall)
                    Text("关闭",Modifier.clickable(onClick=onClose).padding(12.dp))
                }
                AsyncImage(path,title,Modifier.weight(1f).fillMaxWidth(),contentScale=ContentScale.Fit)
                AppText(prompt,Modifier.fillMaxWidth().heightIn(max=100.dp).verticalScroll(rememberScrollState()).padding(vertical=8.dp),style=LegadoTheme.typography.bodySmall)
                Row(Modifier.fillMaxWidth().navigationBarsPadding(),horizontalArrangement=Arrangement.spacedBy(6.dp),verticalAlignment=Alignment.CenterVertically) {
                    if(onEvolve!=null) OutlinedButton(onClick=onEvolve,modifier=Modifier.weight(1f)){Text("演进外观")}
                    if(onRedraw!=null) OutlinedButton(onClick=onRedraw,modifier=Modifier.weight(1f)){Text("重画")}
                    OutlinedButton(onClick=onReplace,modifier=Modifier.weight(1f)){Text("相册替换")}
                    Button(onClick=onDelete,modifier=Modifier.weight(1f)){Text("删除")}
                }
            }
        }
    }
}

private fun portraitTitle(row:RaVisualAssetEntity)=when(row.kind){"portrait_base"->"基准锚点";"portrait_appearance"->"外观 v${row.appearanceVersion}";else->row.emotionBucket}
private fun statusText(status:String,reason:String)=when(status){"READY"->"已就绪";"GENERATING"->"生成中";"FAILED"->"失败：${reason.take(60)}";"PENDING"->"待生成";else->"待生成"}
