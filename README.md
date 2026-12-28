# mini-redis

A Redis-compatible server written from scratch in Java 21, with no libraries. `redis-cli` and other normal
Redis clients connect to it, and it can load a `dump.rdb` made by real Redis and write one that real Redis
loads back.

```console
$ java Build.java
Built out/mini-redis.jar
$ java -jar out/mini-redis.jar --port 6379
mini-redis is listening on 127.0.0.1:6379
```

Then, in another terminal:

```console
$ redis-cli
127.0.0.1:6379> ZADD board 120 ana 95 ben
(integer) 2
127.0.0.1:6379> ZRANGE board 0 -1 REV WITHSCORES
1) "ana"
2) "120"
3) "ben"
4) "95"
```

You only need a JDK, 21 or newer. `Build.java` compiles the code and makes the jar, so there is no Maven or
Gradle to install.

## How it works

```
socket bytes ──> RequestParser ──> Commands ──> Database ──> Reply ──> socket bytes
                  (RESP2)         (one thread)               (RESP2)
                                                  │
                                       RdbReader / RdbWriter ──> dump.rdb
```

- **One thread, many clients.** `Server` waits on all sockets with a `Selector` and runs one command at a
  time. That is the reason commands are atomic without locks.
- **RESP parser.** TCP can deliver half a command, or twenty at once. The parser keeps its place between
  reads, so both work, and pipelining comes for free.
- **Sorted sets** use a hash map plus a skip list whose links store how many nodes they jump over. That
  makes `ZRANK` and `ZRANGE` by position O(log n).
- **Expiry** happens when a key is read, plus a sweep once a second for keys nobody reads.
- **WATCH** keeps a list of watching connections per key and spoils their transaction when the key changes.
- **RDB files.** The reader decodes the packed formats Redis uses for small values: listpack, ziplist,
  intset, quicklist and LZF compressed strings, and checks the CRC-64 at the end. Versions up to 12 load.

## Commands

| Group | Commands |
| --- | --- |
| Strings | `GET` `SET` (all options) `SETNX` `SETEX` `PSETEX` `GETSET` `GETDEL` `MGET` `MSET` `MSETNX` `STRLEN` `APPEND` `GETRANGE` `SETRANGE` `INCR` `DECR` `INCRBY` `DECRBY` `INCRBYFLOAT` |
| Keys | `DEL` `UNLINK` `EXISTS` `TYPE` `KEYS` `SCAN` `RANDOMKEY` `RENAME` `RENAMENX` `EXPIRE` `PEXPIRE` `EXPIREAT` `PEXPIREAT` `TTL` `PTTL` `PERSIST` |
| Lists | `LPUSH` `RPUSH` `LPUSHX` `RPUSHX` `LPOP` `RPOP` `LLEN` `LRANGE` `LINDEX` `LSET` `LREM` `LTRIM` `RPOPLPUSH` `LMOVE` |
| Hashes | `HSET` `HMSET` `HSETNX` `HGET` `HMGET` `HGETALL` `HKEYS` `HVALS` `HLEN` `HEXISTS` `HDEL` `HINCRBY` |
| Sets | `SADD` `SREM` `SCARD` `SISMEMBER` `SMEMBERS` `SPOP` `SRANDMEMBER` `SINTER` `SUNION` `SDIFF` and their `STORE` forms |
| Sorted sets | `ZADD` `ZINCRBY` `ZREM` `ZCARD` `ZSCORE` `ZRANK` `ZREVRANK` `ZCOUNT` `ZRANGE` `ZREVRANGE` `ZRANGEBYSCORE` `ZREVRANGEBYSCORE` |
| Transactions | `MULTI` `EXEC` `DISCARD` `WATCH` `UNWATCH` |
| Pub/sub | `SUBSCRIBE` `UNSUBSCRIBE` `PSUBSCRIBE` `PUNSUBSCRIBE` `PUBLISH` |
| Server | `PING` `ECHO` `SELECT` `HELLO` `CLIENT` `INFO` `CONFIG GET` `DBSIZE` `FLUSHDB` `FLUSHALL` `SAVE` `BGSAVE` `LASTSAVE` `SHUTDOWN` `QUIT` |

## How it is checked

```console
$ java Build.java test
```

When `redis-server` is installed, the tests start it next to this server and use it as the answer key:

- 226 fixed commands, many of them wrong on purpose, must get the same reply, error text included
- 40,000 random commands over 12 shared keys must get the same reply
- data saved by real Redis is loaded here and compared, with and without compression
- data saved here is loaded by real Redis and compared

The rest are unit tests: the parser is fed the same stream cut at every size, the skip list is compared with
a `TreeSet`, and every single byte of a dump file is damaged in turn to make sure the load is refused.

## Differences from real Redis

- No streams, Lua scripts, blocking pops, cluster, replication, append-only file, RESP3, or expiry on single hash fields.
- `BGSAVE` cannot fork a process from Java. The snapshot is built on the server thread and only the disk
  write is in the background, so a very large dataset pauses for a moment.
- There is no password. It listens on 127.0.0.1 unless you change `--host`.

This is a learning project. It is not affiliated with Redis.

## References

[RESP protocol](https://redis.io/docs/latest/develop/reference/protocol-spec/),
[RDB file format notes](https://rdb.fnordig.de/file_format.html),
[listpack specification](https://github.com/antirez/listpack/blob/master/listpack.md).

MIT license.
