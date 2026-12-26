package com.zhuyin9grid.ime

import java.util.ArrayDeque

/**
 * Compact 10-way prefix Trie indexed by T9 digits ('0'..'9') for sub-millisecond
 * exact lookup, DAG edge enumeration, and prefix completion.
 */
class ZhuyinTrie {

    class TrieNode {
        val children: Array<TrieNode?> = arrayOfNulls(10)
        var entries: MutableList<DictEntry>? = null
    }

    @PublishedApi
    internal val root = TrieNode()
    var maxKeyLength: Int = 0
        private set

    fun clear() {
        for (i in 0 until 10) {
            root.children[i] = null
        }
        root.entries = null
        maxKeyLength = 0
    }

    fun insert(entry: DictEntry) {
        val key = entry.t9Key
        if (key.isEmpty()) return
        var node = root
        for (i in key.indices) {
            val idx = key[i] - '0'
            if (idx !in 0..9) return
            var child = node.children[idx]
            if (child == null) {
                child = TrieNode()
                node.children[idx] = child
            }
            node = child
        }
        val list = node.entries ?: ArrayList<DictEntry>(4).also { node.entries = it }
        list.add(entry)
        if (key.length > maxKeyLength) {
            maxKeyLength = key.length
        }
    }

    fun finalizeOrder() {
        val stack = ArrayDeque<TrieNode>()
        stack.push(root)
        while (stack.isNotEmpty()) {
            val node = stack.pop()
            node.entries?.sortByDescending { it.baseFreq }
            for (i in 0 until 10) {
                node.children[i]?.let { stack.push(it) }
            }
        }
    }

    fun findExact(digits: String): List<DictEntry> {
        val node = findNode(digits) ?: return emptyList()
        return node.entries ?: emptyList()
    }

    /**
     * Walks the Trie starting from [digits][[start]] without allocating substrings,
     * invoking [onMatch] for every end offset `endExclusive` that has dictionary entries.
     */
    inline fun walkMatchesFrom(
        digits: CharArray,
        start: Int,
        maxLength: Int = maxKeyLength,
        onMatch: (endExclusive: Int, entries: List<DictEntry>) -> Unit
    ) {
        var node = root
        val limit = minOf(digits.size, start + maxLength)
        for (pos in start until limit) {
            val idx = digits[pos] - '0'
            if (idx !in 0..9) break
            val next = node.children[idx] ?: break
            node = next
            val list = node.entries
            if (!list.isNullOrEmpty()) {
                onMatch(pos + 1, list)
            }
        }
    }

    /**
     * Collects prefix completion entries strictly longer than [digits] using BFS
     * (shorter completions first, highest-frequency entries per node first).
     */
    fun findPrefixCompletions(
        digits: String,
        maxEntries: Int = 50,
        maxPerNode: Int = 5,
        filter: (DictEntry) -> Boolean = { true }
    ): List<DictEntry> {
        val startNode = findNode(digits) ?: return emptyList()
        val result = ArrayList<DictEntry>(minOf(maxEntries, 32))
        val queue = ArrayDeque<TrieNode>()

        for (i in 0 until 10) {
            startNode.children[i]?.let { queue.addLast(it) }
        }

        while (queue.isNotEmpty() && result.size < maxEntries) {
            val node = queue.removeFirst()
            val list = node.entries
            if (!list.isNullOrEmpty()) {
                var added = 0
                for (entry in list) {
                    if (filter(entry)) {
                        result.add(entry)
                        added++
                        if (added >= maxPerNode || result.size >= maxEntries) break
                    }
                }
            }
            if (result.size < maxEntries) {
                for (i in 0 until 10) {
                    node.children[i]?.let { queue.addLast(it) }
                }
            }
        }
        return result
    }

    private fun findNode(digits: String): TrieNode? {
        var node = root
        for (i in digits.indices) {
            val idx = digits[i] - '0'
            if (idx !in 0..9) return null
            node = node.children[idx] ?: return null
        }
        return node
    }
}
