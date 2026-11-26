package io.effectivelabs.effect.jedis

import redis.clients.jedis.RedisClient
import redis.clients.jedis.UnifiedJedis
import java.io.File
import java.net.ServerSocket

/**
 * A Valkey or Redis server started for a test, on a free port, keeping nothing on disk. It runs the program named by
 * the environment variable `EFFECT_REDIS_SERVER`, or else `valkey-server` or `redis-server` from the path, and fails
 * when it finds none.
 */
public class RedisServer private constructor(private val process: Process, private val port: Int) : AutoCloseable {
    private val clients = ArrayList<UnifiedJedis>()

    /** A client connected to this server. It is closed with the server. */
    public fun client(): UnifiedJedis = RedisClient.create("127.0.0.1", port).also { clients.add(it) }

    /** Closes the clients and stops the server. */
    override fun close() {
        clients.forEach { it.close() }
        process.destroy()
        process.waitFor()
    }

    /** Starts servers. */
    public companion object {
        /** Starts a server and returns once it accepts connections. */
        public fun start(): RedisServer {
            val port = ServerSocket(0).use { it.localPort }
            val process = ProcessBuilder(program(), "--port", port.toString(), "--bind", "127.0.0.1", "--save", "", "--appendonly", "no")
                .redirectErrorStream(true)
                .start()
            val ready = process.inputStream.bufferedReader().lineSequence().any { "Ready to accept connections" in it }
            check(ready) { "The server stopped before it accepted connections" }
            return RedisServer(process, port)
        }

        private fun program(): String {
            val named = System.getenv("EFFECT_REDIS_SERVER").orEmpty()
            val onPath = listOf("valkey-server", "redis-server").filter { candidate ->
                System.getenv("PATH").orEmpty().split(File.pathSeparator).any { File(it, candidate).canExecute() }
            }
            return listOf(named).filter { it.isNotEmpty() }.plus(onPath).firstOrNull()
                ?: error("No valkey-server or redis-server on the path. Install one or set EFFECT_REDIS_SERVER.")
        }
    }
}
