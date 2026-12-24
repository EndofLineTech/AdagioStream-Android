package com.adagiostream.android.util

/**
 * Moves one item within [visible] (the items shown, in saved order) and writes the result back into [full], so saved
 * items that are not shown keep their place. Favourite groups and favourite channels.
 */
fun <T> moveWithin(full: List<T>, visible: List<T>, from: Int, to: Int): List<T> {
    // [visible] can lag behind [full]: an item no longer saved must not push a real one out.
    val moved = visible.toMutableList().also { it.add(to, it.removeAt(from)) }.filter { it in full }
    val shown = moved.toSet()
    val it = moved.iterator()
    return full.map { item -> if (item in shown) it.next() else item }
}
