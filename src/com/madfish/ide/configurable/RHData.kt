package com.madfish.ide.configurable

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.util.Alarm
import com.intellij.util.xmlb.annotations.MapAnnotation
import com.madfish.ide.model.RHBaseItem
import com.madfish.ide.model.RHCategory

/**
 * Created by Roger™
 */
@State(name = "readhubData", storages = [(Storage("readhub/readhub-data.xml"))])
@Service(Service.Level.APP)
class RHData : PersistentStateComponent<RHData.State> {
    private var myItems: MutableMap<RHCategory, MutableList<RHBaseItem>> = mutableMapOf()
    private var myState = State()

    companion object {
        private const val maxItemSize = 2000

        /**
         * 写盘去抖窗口：键盘连续切换选中（上下键 / j k）时，每次选中都会标记已读，
         * 若每次都 saveSettings() 会在 EDT 上反复全量序列化所有持久化组件，导致 CPU 尖峰。
         * 这里合并成一次延迟保存。
         */
        private const val SAVE_DEBOUNCE_MS = 1000
    }

    /** 合并写盘用的定时器（EDT 上触发，符合 saveSettings 的线程要求） */
    private val saveAlarm = Alarm(Alarm.ThreadToUse.SWING_THREAD)

    override fun getState() = myState

    override fun loadState(state: State) {
        myState = state
    }

    /**
     * 标脏并做去抖落盘：取消上一次未执行的保存，延迟 [SAVE_DEBOUNCE_MS] 后保存一次。
     * 键盘连续切换选中时会不断重置计时，只有停手之后才真正落盘，
     * 把"每按一次键一次全量保存"降为"一次连续操作一次保存"。
     * 即使 IDE 在这段时间内退出也不会丢数据——退出时平台会调用 getState() 保存当前 myState。
     */
    private fun scheduleSave() {
        saveAlarm.cancelAllRequests()
        saveAlarm.addRequest({ ApplicationManager.getApplication().saveSettings() }, SAVE_DEBOUNCE_MS)
    }

    fun getItems(category: RHCategory, query: String = ""): List<RHBaseItem> {
        return myItems[category]?.filter { it.containsText(query) }.orEmpty()
    }

    fun getReadStatistics(): List<RHReadStatistics> {
        // 按可见板块（含 Tab 展示顺序）统计，隐藏板块不参与；顺序与列表来自 RHCategory.VISIBLE_CATEGORIES 统一维护
        return RHCategory.VISIBLE_CATEGORIES.map { c -> RHReadStatistics(c, myState.readItems[c]?.size ?: 0) }
    }

    fun setItemAsRead(item: RHBaseItem) {
        // 内存状态变更与判脏在锁内完成，落盘调度放到锁外，避免与后台 appendItems 抢锁
        if (markItemAsRead(item)) {
            scheduleSave()
        }
    }

    /**
     * 标记已读，返回本次是否真的产生了状态变化（已读条目重复选中时返回 false，不必再落盘）。
     */
    @Synchronized
    private fun markItemAsRead(item: RHBaseItem): Boolean {
        val inMemory = myItems[item.category]?.find { it.id == item.id }
        val cached = myState.items[item.category]?.find { it.id == item.id }
        // 注意：finished 默认 false，只有明确读到 false 才算"之前是未读"
        val wasUnread = inMemory?.finished == false || cached?.finished == false
        inMemory?.finished = true
        cached?.finished = true
        // 已读 id 独立持久化，清空缓存（clearCategory）后仍保留，确保已读状态不丢失
        val newlyAdded = myState.readItems.getOrPut(item.category) { mutableSetOf() }.add(item.id)
        return wasUnread || newlyAdded
    }

    @Synchronized
    fun appendItems(category: RHCategory, newItems: List<RHBaseItem>) {
        val cacheList = myState.items[category].orEmpty()
        myState.items[category] = cacheList.union(newItems.map { it.toCacheItem() }).sortedDescending().toMutableList()

        // 记录本次接口返回的最后一条 id（接口返回顺序的边界）。
        // 财经快讯的 max_news_id 是 uid 游标且与时间无关，必须用该接口边界 uid 翻页，
        // 而不能用"时间排序后最旧条目的 uid"（会导致与已加载内容重叠、翻页卡死）。
        myState.lastApiIds[category] = newItems.lastOrNull()?.id.orEmpty()

        // 用独立已读 id 集合恢复已读，兼容 clearCategory 替换数据后仍能还原已读标记
        val readIds = myState.readItems[category].orEmpty()
        myItems[category] = myItems[category].orEmpty().union(newItems)
                .map { if (readIds.contains(it.id)) it.finished = true; it }
                .sortedDescending().toMutableList()
    }

    /** 最近一次接口返回的最后一条 id（接口边界游标），用于财经等 uid 游标分页板块 */
    @Synchronized
    fun getLastApiId(category: RHCategory): String = myState.lastApiIds[category].orEmpty()

    @Synchronized
    fun clearCache() {
        myItems = mutableMapOf()
        myState.items = mutableMapOf()
        myState.readItems = mutableMapOf()
        myState.lastApiIds = mutableMapOf()
    }

    /** 清空单个板块的缓存（内存 + 持久化），用于热门话题这类"当前集合"型数据的刷新替换。已读记录保留。 */
    @Synchronized
    fun clearCategory(category: RHCategory) {
        myItems.remove(category)
        myState.items.remove(category)
        myState.lastApiIds.remove(category)
    }

    // Call only once, before myItems set
    @Synchronized
    fun reduceCachedItems() {
        myState.items.forEach { (category, items) ->
            myState.items[category] = items.take(maxItemSize).toMutableList()
        }
    }

    class State {
        @MapAnnotation
        var items: MutableMap<RHCategory, MutableList<RHBaseItem>> = mutableMapOf()

        /** 已读 id 集合（按板块），独立于 items，刷新/清缓存时保留 */
        @MapAnnotation
        var readItems: MutableMap<RHCategory, MutableSet<String>> = mutableMapOf()

        /** 各板块最近一次接口返回的最后一条 id（接口边界游标），用于财经等 uid 游标分页板块 */
        @MapAnnotation
        var lastApiIds: MutableMap<RHCategory, String> = mutableMapOf()
    }
}

data class RHReadStatistics(val category: RHCategory, val readCount: Int)