package com.hudack.crew.kit.ssh

/**
 * Trust on first use: the first host key a computer presents is kept,
 * and from then on only that one is accepted. Safe to check from SSH threads.
 */
class HostKeyPin(
    initialKey: String?,
    private val onLearn: (String) -> Unit,
) {
    private val lock = Any()
    private var key: String? = initialKey

    val pinned: String?
        get() = synchronized(lock) { key }

    fun check(presented: String): Boolean {
        val learned: Boolean
        synchronized(lock) {
            val existing = key
            if (existing != null) {
                return existing == presented
            }
            key = presented
            learned = true
        }
        if (learned) onLearn(presented)
        return true
    }
}
