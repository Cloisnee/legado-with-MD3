package io.legado.app.help.readaloud.visual

import io.legado.app.constant.AppLog
import io.legado.app.data.repository.AiModelRepository
import io.legado.app.help.readaloud.analysis.AiSpeechClient.ModelRef
import io.legado.app.help.readaloud.analysis.queueRefs
import io.legado.app.help.readaloud.analysis.ModelAttempts
import io.legado.app.help.readaloud.analysis.ModelFailure
import io.legado.app.help.readaloud.analysis.UnconfirmedMediaTask
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicLong

enum class ImageTaskPriority(val rank:Int) { P0_MANUAL(0), P1_LIVE(1), P2_CHAPTER(2), P3_PRELOAD(3) }
data class ImageTaskEvent(val taskKey:String,val bookKey:String,val chapterIndex:Int?,val state:String,val message:String="")

/** Single-image priority queue; every provider has an independently refreshed 1..8 permit count. */
class ImageSynthScheduler(private val models:AiModelRepository,private val clients:ImageSynthClient) {
    private data class Task(val key:String,val book:String,val chapter:Int?,val priority:ImageTaskPriority,val slot:String,
        val request:ImageGenRequest,val done:suspend (ImageGenResult,ModelRef)->Unit,val failed:suspend (String)->Unit,
        val starting:suspend ()->Unit,val order:Long,val chapterLabel:String = "",val beforeRequest:suspend ()->Unit)
    private val lock=Mutex();private val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
    private val serial=AtomicLong();private val pending=mutableListOf<Task>();private val running=linkedMapOf<String,Job>()
    private val permits=HashMap<String,Int>();private val _events=MutableSharedFlow<ImageTaskEvent>(extraBufferCapacity=64)
    val events=_events.asSharedFlow();private val keys=HashSet<String>()
    private val readyListeners=HashMap<String,MutableList<suspend (Boolean)->Unit>>()
    private val terminalStates=LinkedHashMap<String,Boolean>()
    init { scope.launch { AiModelRepository.changes.collect { lock.withLock { pump() } } } }
    suspend fun submit(taskKey:String,bookKey:String,chapterIndex:Int?,priority:ImageTaskPriority,slot:String,request:ImageGenRequest,
        onComplete:suspend (ImageGenResult,ModelRef)->Unit,onFailure:suspend (String)->Unit={},onStarted:suspend ()->Unit={},
        chapterLabel:String = "",beforeRequest:suspend ()->Unit={}):Boolean {
        if(!scope.isActive||!taskKey.startsWith("$bookKey|")||bookKey.isBlank())return false
        return lock.withLock {
            if(!keys.add(taskKey)) {
                val index=pending.indexOfFirst{it.key==taskKey}
                if(index>=0&&priority.rank<pending[index].priority.rank)pending[index]=pending[index].copy(priority=priority)
                return@withLock true
            }
            terminalStates.remove(taskKey)
            pending+=Task(taskKey,bookKey,chapterIndex,priority,slot,request.copy(taskKey = taskKey),onComplete,onFailure,onStarted,serial.incrementAndGet(),chapterLabel,beforeRequest)
            _events.tryEmit(ImageTaskEvent(taskKey,bookKey,chapterIndex,"QUEUED"))
            pump();true
        }
    }
    private suspend fun pump() {
        var progressed=true
        while(scope.isActive&&progressed&&pending.isNotEmpty()) {
            progressed=false
            val sorted=pending.sortedWith(compareBy<Task>{it.priority.rank}.thenBy{it.order})
            for(t in sorted) {
                val refs=runCatching{models.queueRefs(t.slot)}.getOrDefault(emptyList())
                if(refs.isEmpty()) {pending.remove(t);keys.remove(t.key);terminalStates[t.key]=false;readyListeners.remove(t.key);_events.tryEmit(ImageTaskEvent(t.key,t.book,t.chapter,"SKIPPED","未配置图像模型"));progressed=true;continue}
                val primary=refs.firstOrNull() ?: continue
                if((permits[primary.provider.id]?:0)>=primary.provider.maxConcurrency.coerceIn(1,8))continue
                pending.remove(t);permits[primary.provider.id]=(permits[primary.provider.id]?:0)+1
                val job=scope.launch(start=CoroutineStart.LAZY){run(t,refs,primary)};running[t.key]=job;activeTasks.values[t.key]=t;job.start();progressed=true;break
            }
        }
    }
    private suspend fun run(task:Task,refs:List<ModelRef>,first:ModelRef) {
        var reason="图像任务失败"
        val attempts = mutableListOf<String>()
        var output: ImageGenResult? = null
        fun terminal(state: String, failure: String = "") {
            val completed = output
            val count = completed?.refsUsed
            val fallback = if (completed != null && count == 0 && task.request.referenceImages.isNotEmpty()) "/降级文生图" else ""
            val chain = attempts.joinToString(" → ").ifEmpty { "未调用" }
            val model = attempts.lastOrNull() ?: "无"
            val source = task.request.promptSource.takeIf(String::isNotBlank)?.let { " · 提示来源 $it" }.orEmpty()
            val label = task.request.taskLabel.takeIf(String::isNotBlank)?.let { " · $it" }.orEmpty()
            val sent = completed?.refsUsed?.toString() ?: "未确认"
            val cap = completed?.referenceLimit ?: "未知"
            val skipReason = when {
                task.request.requestedReferenceCount == 0 -> "空镜"
                completed == null -> "未确认"
                completed.refsUsed == 0 && task.request.referenceImages.isEmpty() -> "无可用参考图"
                completed.refsUsed == 0 -> "当前路由未采用参考图"
                task.request.requestedReferenceCount > task.request.referenceImages.size ->
                    "缺少${task.request.requestedReferenceCount - task.request.referenceImages.size}张可用参考图"
                completed.refsUsed < task.request.referenceImages.size -> "路由能力限制"
                else -> "无"
            }
            val server = completed?.serverReferenceCount ?: "未确认"
            val detail = "${task.key}$label$source · 尝试链 $chain · 最终模型 $model · 路由 ${completed?.routeUsed ?: "未完成"} · 参考图 requested=${task.request.requestedReferenceCount}/available=${task.request.referenceImages.size}/sent=$sent/cap=$cap · 跳过原因=$skipReason · 服务端计数=$server$fallback"
            logTask(task, state, if (failure.isEmpty()) detail else "$detail（$failure）")
        }
        var heldProvider:String?=first.provider.id
        try {
            try { task.starting() }
            catch(e:CancellationException) { throw e }
            catch(e:Exception) {
                val terminalReason=failTask(task,"图像任务启动失败（${e.javaClass.simpleName}）")
                terminal("失败", terminalReason)
                return
            }
            _events.emit(ImageTaskEvent(task.key,task.book,task.chapter,"RUNNING"))
            for(ref in listOf(first)+refs.filterNot{it.model.id==first.model.id}) {
                if(ref!==first) {
                    while(true) {
                        currentCoroutineContext().ensureActive()
                        val got=lock.withLock { val cap=ref.provider.maxConcurrency.coerceIn(1,8);val n=permits[ref.provider.id]?:0
                            if(n>=cap) false else { permits[ref.provider.id]=n+1;heldProvider=ref.provider.id;true } }
                        if(got)break
                        delay(50)
                    }
                }
                val budget = ModelAttempts(ref.model)
                val result = try {
                    val output = budget.run {
                        task.beforeRequest()
                        if (task.slot == "synthPortrait" && task.request.referenceImages.isNotEmpty()) {
                            check(ref.provider.canSendImageReferences()) { "不支持参考图" }
                        }
                        clients.synthesize(ref.provider,ref.model,task.request)
                    }
                    attempts += "${ref.provider.name}/${ref.model.modelId}（${budget.summary()}）"
                    output
                } catch(e:CancellationException){throw e}
                catch(e:Exception){
                    attempts += "${ref.provider.name}/${ref.model.modelId}（${budget.summary()}）"
                    reason = (e as? ModelFailure)?.message ?: "图像生成失败（${e.javaClass.simpleName}）"
                    if (e is UnconfirmedMediaTask) break
                    null
                } finally {withContext(NonCancellable) {lock.withLock {heldProvider?.let(::releasePermit);heldProvider=null;pump()}}}
                if(result==null)continue
                output = result
                try {
                    task.done(result,ref)
                } catch(e:CancellationException) { throw e }
                catch(e:Exception) {
                    reason="保存生成结果失败（${e.javaClass.simpleName}）"
                    val terminalReason=failTask(task,reason)
                    terminal("失败", terminalReason)
                    return
                }
                notifyTerminal(task.key,true)
                _events.emit(ImageTaskEvent(task.key,task.book,task.chapter,"READY",result.routeUsed))
                terminal("完成")
                return
            }
            terminal("失败", failTask(task, reason))
        } catch(e:CancellationException){withContext(NonCancellable){notifyTerminal(task.key,false);_events.tryEmit(ImageTaskEvent(task.key,task.book,task.chapter,"CANCELLED"))};throw e}
        finally {withContext(NonCancellable){lock.withLock {heldProvider?.let(::releasePermit);heldProvider=null;running.remove(task.key);activeTasks.values.remove(task.key);keys.remove(task.key);pump()}}}
    }
    private fun releasePermit(providerId:String) {
        val remaining=(permits[providerId]?:1)-1
        if(remaining<=0)permits.remove(providerId)else permits[providerId]=remaining
    }
    private suspend fun failTask(task:Task,reason:String):String = withContext(NonCancellable) {
        var terminalReason=reason
        try { task.failed(reason) }
        catch(e:Exception) { terminalReason="$reason；失败状态写入异常（${e.javaClass.simpleName}）" }
        notifyTerminal(task.key,false)
        _events.tryEmit(ImageTaskEvent(task.key,task.book,task.chapter,"FAILED",terminalReason))
        terminalReason
    }
    /** A storyboard must never subscribe to a missing or already finished portrait. A false
     *  result means its earlier Room snapshot may be stale; the caller must re-read the row. */
    internal suspend fun listenIfActive(taskKey: String, listener: suspend (Boolean) -> Unit): Boolean = lock.withLock {
        if (taskKey !in keys || taskKey in terminalStates) return@withLock false
        readyListeners.getOrPut(taskKey) { mutableListOf() } += listener
        true
    }

    fun afterReady(taskKey:String,listener:suspend ()->Unit) = afterFinished(taskKey) { ready ->
        if(ready) listener()
    }
    fun afterFinished(taskKey:String,listener:suspend (Boolean)->Unit) {
        scope.launch {
            val terminal=lock.withLock {
                terminalStates[taskKey].also { result ->
                    if(result==null) readyListeners.getOrPut(taskKey){mutableListOf()}+=listener
                }
            }
            if(terminal!=null) runCatching { listener(terminal) }
        }
    }
    private suspend fun notifyTerminal(taskKey:String,ready:Boolean) {
        val listeners=lock.withLock {
            terminalStates[taskKey]=ready
            while(terminalStates.size>256) terminalStates.remove(terminalStates.keys.first())
            readyListeners.remove(taskKey).orEmpty().toList()
        }
        listeners.forEach { listener->runCatching { listener(ready) } }
    }
    private fun logTask(task:Task,state:String,detail:String) {
        val label = task.chapterLabel.ifBlank { task.chapter?.let { "第${it+1}章" }.orEmpty() }
        val chapterTag = if (label.isBlank()) "" else "·$label"
        runCatching { AppLog.putAudioVisual("【视听·${if(task.slot=="synthPortrait")"立绘" else "分镜"}$chapterTag】$state：$detail") }
    }

    suspend fun queuedShots(book: String, chapter: Int) = lock.withLock {
        pending.any { it.book == book && it.chapter == chapter && it.slot == "synthStoryboard" }
    }

    internal suspend fun revoke(book: String, selected: Set<String>? = null) = lock.withLock {
        fun matches(t: Task) = t.book==book && (selected==null || t.key in selected)
        val dead = pending.filter(::matches)
        dead.forEach { keys.remove(it.key); terminalStates[it.key]=false; readyListeners.remove(it.key) }
        pending.removeAll(dead.toSet())
        activeTasks.values.values.filter(::matches).forEach { readyListeners.remove(it.key); running[it.key]?.cancel() }
    }
    suspend fun cancelBook(book:String)=cancel { it.book==book }
    suspend fun cancelChapter(book:String,chapter:Int)=cancel { it.book==book&&it.chapter==chapter }
    suspend fun cancelTask(taskKey:String)=cancel { it.key==taskKey }
    private suspend fun cancel(match:(Task)->Boolean) {
        val jobs=lock.withLock {
            pending.filter(match).forEach { keys.remove(it.key);terminalStates[it.key]=false;readyListeners.remove(it.key);_events.tryEmit(ImageTaskEvent(it.key,it.book,it.chapter,"CANCELLED")) }
            pending.removeAll(match)
            activeTasks.values.values.filter(match).mapNotNull { task ->
                running[task.key]?.also { it.cancel() }
            }
        }
        jobs.joinAll()
        lock.withLock { pump() }
    }
    fun close() {
        scope.cancel()
    }
    private val activeTasks=ConcurrentTaskRegistry()
    private class ConcurrentTaskRegistry { val values=java.util.concurrent.ConcurrentHashMap<String,Task>() }
    suspend fun contains(key: String) = lock.withLock { key in keys }
    suspend fun queuedCount()=lock.withLock{pending.size}
    suspend fun taskCount(book:String)=lock.withLock { pending.count{it.book==book}+activeTasks.values.values.count{it.book==book} }
}
