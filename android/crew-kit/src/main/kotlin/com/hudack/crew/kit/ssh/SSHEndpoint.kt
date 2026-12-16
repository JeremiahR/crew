package com.hudack.crew.kit.ssh

/** A computer to reach over ssh. */
data class SSHEndpoint(
    val host: String,
    val port: Int = 22,
    val user: String,
) {
    val description: String
        get() {
            val h = if (host.contains(':')) "[$host]" else host
            return if (port == 22) "$user@$h" else "$user@$h:$port"
        }

    companion object {
        /** Parses `user@host`, `user@host:port`, or `user@[v6]:port`. */
        fun parse(text: String): SSHEndpoint? {
            val trimmed = text.trim()
            val at = trimmed.lastIndexOf('@')
            if (at <= 0) return null
            val user = trimmed.substring(0, at)
            var rest = trimmed.substring(at + 1)
            var port = 22
            if (rest.startsWith("[")) {
                val close = rest.indexOf(']')
                if (close < 0) return null
                val after = rest.substring(close + 1)
                if (after.startsWith(":")) {
                    port = after.substring(1).toIntOrNull() ?: -1
                } else if (after.isNotEmpty()) {
                    return null
                }
                rest = rest.substring(1, close)
            } else {
                val firstColon = rest.indexOf(':')
                val lastColon = rest.lastIndexOf(':')
                if (firstColon >= 0 && firstColon == lastColon) {
                    port = rest.substring(lastColon + 1).toIntOrNull() ?: -1
                    rest = rest.substring(0, lastColon)
                }
            }
            if (user.isEmpty() || rest.isEmpty() || port !in 1..65535) return null
            return SSHEndpoint(host = rest, port = port, user = user)
        }
    }
}
