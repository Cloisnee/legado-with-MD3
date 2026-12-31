package io.legado.app.data.repository

import androidx.room.withTransaction
import io.legado.app.data.AppDatabase
import io.legado.app.data.entities.readaloud.RaVisualAssetEntity
import io.legado.app.help.readaloud.visual.ImageSynthScheduler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.File

@ConsistentCopyVisibility
data class ImageImpact internal constructor(
    val book: String, val asset: String?, val actor: String?, val all: Boolean, val signature: String,
    val base: Int, val appearances: Int, val emotions: Int, val shots: Int, val users: Int,
    val pending: Int, val files: Int, val tasks: Int,
) {
    val total get()=base+appearances+emotions
    val title get()=when { all -> "清空本书图片"; base>0 -> "删除基准图及子图？"; appearances>0 -> "删除演进图及子图？"; else -> "删除情绪图？" }
    val summary get() = "基准 $base 张 + 演进 $appearances 张 + 情绪 $emotions 张，共 $total 张。" +
        (if (all) "另有分镜 $shots 张，分镜脚本保留。" else "") +
        "\n含用户图 $users 张，未成图 $pending 条，实际文件 $files 个，取消在途任务 $tasks 个。\n不影响人物、台词与声音。此操作无法撤销。"
}

/** Exactly one scope: an image subtree, a card photograph, or all imagery in the book. */
internal class ImageRemoval(private val db: AppDatabase, private val root: File,
    private val tasks: ImageSynthScheduler, private val gate: RaBuildGenerationGate) {
    private val dao = db.raVisualDao
    private data class Selection(val impact:ImageImpact,val rows:List<RaVisualAssetEntity>,val files:List<File>,val keys:Set<String>,val reset:Set<String>)

    private suspend fun select(book:String, asset:String?, actor:String?, all:Boolean):Selection {
        require(BookMedia.validBook(book) && listOf(asset!=null,actor!=null,all).count { it }==1)
        val rows=dao.assetsOfBook(book)
        val children=rows.groupBy { it.referenceAssetId }
        val cards=db.characterCardDao.allCards(book)
        val selected=linkedMapOf<String,RaVisualAssetEntity>()
        val visiting=hashSetOf<String>()
        fun visit(row: RaVisualAssetEntity) {
            if (row.id in selected) return
            check(visiting.add(row.id)) { "图片引用存在循环" }
            children[row.id].orEmpty().forEach { child ->
                require(child.internalCardId==row.internalCardId && child.bookKey==book) { "图片引用跨人物" }
                visit(child)
            }
            selected[row.id]=row
        }
        if (actor!=null) require(cards.any { it.internalId==actor }) { "人物不存在" }
        when {
            all -> rows.forEach(::visit)
            asset!=null -> visit(requireNotNull(rows.singleOrNull { it.id==asset }) { "图片不存在或不属于本书" })
            else -> rows.filter { it.internalCardId==actor && it.kind=="portrait_base" }.forEach(::visit)
        }
        val shots=if (all) dao.shotsOfBook(book) else emptyList()
        val list=selected.values.toList()
        val keys=(list.map { "$book|${it.effectiveChapter}|portrait|${it.id}" } + shots.map { "$book|${it.chapterIndex}|shot|${it.id}" }).toSet()
        val active=keys.filter { tasks.contains(it) }
        fun local(path:String):File? {
            if(path.isBlank())return null
            val relative=path.removePrefix(root.path+"/")
            if (!relative.startsWith("data/visual/$book/") && !relative.startsWith("data/portraits/$book/")) return null
            return File(root,relative).takeIf { it.canonicalFile==it && it.isFile }
        }
        val targets=list.map { it.filePath }.filter(String::isNotBlank).map { it.removePrefix(root.path+"/") }.toSet()
        val reset=cards.filter { c -> all || c.internalId==actor || list.any { it.internalCardId==c.internalId &&
            (it.kind=="portrait_base" || c.portraitPath.removePrefix(root.path+"/") in targets) } }
        val legacy=reset.map { "data/portraits/$book/${it.internalId}.webp" }.mapNotNull(::local)
        require(all || list.isNotEmpty() || legacy.isNotEmpty() || reset.any { it.portraitPath.isNotBlank() }) { "没有可清除的图片" }
        val keep=(rows.filterNot { it.id in selected }.map { it.filePath }+cards.filterNot { it in reset }.map { it.portraitPath }).mapNotNull(::local).toSet()
        val files=((targets + shots.map { it.imagePath } + reset.map { it.portraitPath }).mapNotNull(::local) + legacy).distinct().filterNot { it in keep }
        val signature=RaPlanARepository.digest(RaJsonCodec.encode(list)+RaJsonCodec.encode(shots)+RaJsonCodec.encode(reset)+
            active.toString()+files.map { "${it.path}:${it.length()}:${it.lastModified()}" })
        val independent=legacy.count { f -> list.none { local(it.filePath)==f } }
        val impact=ImageImpact(book,asset,actor,all,signature,list.count { it.kind=="portrait_base" }+independent,
            list.count { it.kind=="portrait_appearance" },list.count { it.kind=="portrait_emotion" },shots.size,
            list.count { it.source=="user" }+shots.count { it.modelId=="user" }+independent,
            list.count { it.status!="READY" }+shots.count { it.imagePath.isBlank() },files.size,active.size)
        return Selection(impact,list,files,keys,reset.map { it.internalId }.toSet())
    }

    suspend fun preview(book:String, asset:String?=null, actor:String?=null, all:Boolean=false):ImageImpact = withContext(Dispatchers.IO) {
        db.withTransaction { select(book,asset,actor,all).impact }
    }

    suspend fun confirm(p:ImageImpact):String = withContext(Dispatchers.IO) {
        val journal=RemovalJournal(root,p.book,db)
        suspend fun verified()=select(p.book,p.asset,p.actor,p.all).also { check(it.impact==p) { "图片已变化，请重新确认" } }
        gate.withConfirmedDeletion(p.book,validate={
            check(journal.recover() == 0) { "状态待核对：仍有未完成的文件操作" }
            db.withTransaction { verified() }
        }) {
            val batch=try {
                db.withTransaction {
                    val batch=verified()
                    journal.stage(batch.files,emptyMap())
                    batch.rows.forEach { check(dao.deleteAsset(it.id)==1) }
                    if (p.all) dao.shotsOfBook(p.book).forEach { dao.clearShotImage(it.id,System.currentTimeMillis()) }
                    for (id in batch.reset) {
                        val card=requireNotNull(db.characterCardDao.cardByInternalId(id))
                        check(card.bookKey==p.book)
                        db.characterCardDao.replacePortraitIfSame(id,card.portraitPath,"",System.currentTimeMillis())
                    }
                    check(dao.assetsOfBook(p.book).none { r -> batch.rows.any { it.id==r.referenceAssetId } })
                    journal.mark();batch
                }
            } catch (e:Throwable) { journal.rollback();throw e }
            withContext(NonCancellable) {
                tasks.revoke(p.book,batch.keys)
                val pending=journal.recover()
                if (pending==0) "已删除 ${p.total+p.shots} 张图片" else "图片已删除，$pending 项资源待清理"
            }
        }
    }
}
