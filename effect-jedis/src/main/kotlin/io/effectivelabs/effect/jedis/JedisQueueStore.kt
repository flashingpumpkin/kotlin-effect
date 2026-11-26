package io.effectivelabs.effect.jedis

import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.durable.DeadMessage
import io.effectivelabs.effect.durable.QueueMessage
import io.effectivelabs.effect.durable.QueueStore
import java.time.Instant

internal class JedisQueueStore(private val client: GatedClient, private val prefix: String) : QueueStore {
    override fun enqueue(queue: String, id: String, payload: String, availableAt: Instant): Effect<Boolean, Nothing> =
        script(ENQUEUE, queue, id, payload, availableAt.toEpochMilli().toString()).map { it == 1L }

    override fun claim(queue: String, now: Instant, leaseUntil: Instant, limit: Int): Effect<List<QueueMessage>, Nothing> =
        script(CLAIM, queue, now.toEpochMilli().toString(), leaseUntil.toEpochMilli().toString(), limit.toString()).map { reply ->
            texts(reply).chunked(3).map { (id, payload, attempts) -> QueueMessage(id, payload, attempts.toInt()) }
        }

    override fun complete(queue: String, id: String, attempt: Int): Effect<Unit, Nothing> =
        script(COMPLETE, queue, id, attempt.toString()).asUnit()

    override fun release(queue: String, id: String, attempt: Int, availableAt: Instant, failure: String): Effect<Unit, Nothing> =
        script(RELEASE, queue, id, attempt.toString(), availableAt.toEpochMilli().toString(), failure).asUnit()

    override fun bury(queue: String, id: String, attempt: Int, failure: String): Effect<Unit, Nothing> =
        script(BURY, queue, id, attempt.toString(), failure).asUnit()

    override fun dead(queue: String): Effect<List<DeadMessage>, Nothing> = script(DEAD, queue).map { reply ->
        texts(reply).chunked(4).map { (id, payload, attempts, failure) -> DeadMessage(id, payload, attempts.toInt(), failure) }
    }

    override fun size(queue: String): Effect<Int, Nothing> = script(SIZE, queue).map { (it as Long).toInt() }

    private fun script(source: String, queue: String, vararg arguments: String): Effect<Any, Nothing> =
        client.call { jedis -> jedis.eval(source, listOf("$prefix:{$queue}"), arguments.asList()) }

    private fun texts(reply: Any): List<String> = (reply as List<*>).map { part ->
        when (part) {
            is ByteArray -> String(part, Charsets.UTF_8)
            else -> part.toString()
        }
    }

    private companion object {
        const val ENQUEUE = """
local base = KEYS[1]
if redis.call('HEXISTS', base .. ':ids', ARGV[1]) == 1 or redis.call('EXISTS', base .. ':dead:' .. ARGV[1]) == 1 then return 0 end
local member = string.format('%020d', redis.call('INCR', base .. ':arrivals')) .. ':' .. ARGV[1]
redis.call('HSET', base .. ':ids', ARGV[1], member)
redis.call('HSET', base .. ':msg:' .. ARGV[1], 'payload', ARGV[2], 'attempts', '0', 'availableAt', ARGV[3])
redis.call('ZADD', base .. ':waiting', ARGV[3], member)
return 1
"""

        const val CLAIM = """
local base = KEYS[1]
for _, member in ipairs(redis.call('ZRANGEBYSCORE', base .. ':leased', '-inf', ARGV[1])) do
  local id = string.sub(member, 22)
  redis.call('ZREM', base .. ':leased', member)
  redis.call('ZADD', base .. ':waiting', redis.call('HGET', base .. ':msg:' .. id, 'availableAt'), member)
end
local claimed = {}
for _, member in ipairs(redis.call('ZRANGEBYSCORE', base .. ':waiting', '-inf', ARGV[1], 'LIMIT', 0, ARGV[3])) do
  local id = string.sub(member, 22)
  redis.call('ZREM', base .. ':waiting', member)
  redis.call('ZADD', base .. ':leased', ARGV[2], member)
  claimed[#claimed + 1] = id
  claimed[#claimed + 1] = redis.call('HGET', base .. ':msg:' .. id, 'payload')
  claimed[#claimed + 1] = tostring(redis.call('HINCRBY', base .. ':msg:' .. id, 'attempts', 1))
end
return claimed
"""

        const val COMPLETE = """
local base = KEYS[1]
local message = base .. ':msg:' .. ARGV[1]
if redis.call('HGET', message, 'attempts') ~= ARGV[2] then return 0 end
local member = redis.call('HGET', base .. ':ids', ARGV[1])
redis.call('ZREM', base .. ':leased', member)
redis.call('ZREM', base .. ':waiting', member)
redis.call('HDEL', base .. ':ids', ARGV[1])
redis.call('DEL', message)
return 1
"""

        const val RELEASE = """
local base = KEYS[1]
local message = base .. ':msg:' .. ARGV[1]
if redis.call('HGET', message, 'attempts') ~= ARGV[2] then return 0 end
local member = redis.call('HGET', base .. ':ids', ARGV[1])
redis.call('HSET', message, 'availableAt', ARGV[3], 'failure', ARGV[4])
redis.call('ZREM', base .. ':leased', member)
redis.call('ZADD', base .. ':waiting', ARGV[3], member)
return 1
"""

        const val BURY = """
local base = KEYS[1]
local message = base .. ':msg:' .. ARGV[1]
if redis.call('HGET', message, 'attempts') ~= ARGV[2] then return 0 end
local member = redis.call('HGET', base .. ':ids', ARGV[1])
redis.call('HSET', base .. ':dead:' .. ARGV[1], 'payload', redis.call('HGET', message, 'payload'), 'attempts', ARGV[2], 'failure', ARGV[3])
redis.call('RPUSH', base .. ':buried', ARGV[1])
redis.call('ZREM', base .. ':leased', member)
redis.call('ZREM', base .. ':waiting', member)
redis.call('HDEL', base .. ':ids', ARGV[1])
redis.call('DEL', message)
return 1
"""

        const val DEAD = """
local base = KEYS[1]
local dead = {}
for _, id in ipairs(redis.call('LRANGE', base .. ':buried', 0, -1)) do
  local message = base .. ':dead:' .. id
  dead[#dead + 1] = id
  dead[#dead + 1] = redis.call('HGET', message, 'payload')
  dead[#dead + 1] = redis.call('HGET', message, 'attempts')
  dead[#dead + 1] = redis.call('HGET', message, 'failure')
end
return dead
"""

        const val SIZE = """
return redis.call('ZCARD', KEYS[1] .. ':waiting') + redis.call('ZCARD', KEYS[1] .. ':leased')
"""
    }
}
