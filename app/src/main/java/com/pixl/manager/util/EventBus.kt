package com.pixl.manager.util

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 线程安全的事件总线
 *
 * 使用 ConcurrentHashMap + CopyOnWriteArrayList 保证多线程安全。
 * addListener 返回 [Listener] 句柄，调用方应在生命周期结束时调用
 * [removeListener] 移除监听器，避免内存泄漏。
 */
class EventBus {
    private val listeners = ConcurrentHashMap<String, CopyOnWriteArrayList<Listener>>()

    /** 监听器句柄，可用于移除 */
    interface Listener {
        fun onEvent(data: Any?)
    }

    /**
     * 添加监听器，返回可移除的句柄。
     * 调用方务必保存返回的 [Listener]，在销毁时调用 [removeListener]。
     */
    fun addListener(event: String, callback: (Any?) -> Unit): Listener {
        val listener = object : Listener {
            override fun onEvent(data: Any?) {
                try {
                    callback(data)
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
        }
        listeners.computeIfAbsent(event) { CopyOnWriteArrayList() }.add(listener)
        return listener
    }

    /** 移除指定监听器 */
    fun removeListener(listener: Listener) {
        for ((_, list) in listeners) {
            list.remove(listener)
        }
    }

    /** 移除某事件的所有监听器 */
    fun removeListenersForEvent(event: String) {
        listeners.remove(event)
    }

    fun emit(event: String, data: Any? = null) {
        val list = listeners[event] ?: return
        for (cb in list) {
            cb.onEvent(data)
        }
    }

    fun clear() {
        listeners.clear()
    }
}

/**
 * 全局单例 EventBus，双重检查锁保证线程安全。
 */
object EventBusSingleton {
    @Volatile
    private var instance: EventBus? = null

    fun shared(): EventBus {
        return instance ?: synchronized(this) {
            instance ?: EventBus().also { instance = it }
        }
    }
}
