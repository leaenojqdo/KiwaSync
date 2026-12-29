package com.example.provider

import android.os.ProxyFileDescriptorCallback
import android.system.ErrnoException
import android.system.OsConstants
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import okhttp3.Call

/**
 * Thread-safe, seek-aware [ProxyFileDescriptorCallback] backed by a persistent open-ended
 * HTTP `Range: bytes=offset-` stream against KiwaSync's running `rclone serve` server.
 *
 * Why this fixes the 3–4 minute Just Player hang on Android 11 (API 30):
 * - Android's FUSE layer splits playback reads into tiny 4–128 KiB `onRead()` calls.
 * - Previously, each `onRead()` opened a brand-new closed HTTP request, forcing `rclone serve`
 *   to reopen a cloud backend stream hundreds of times before frame 1.
 * - Now, sequential reads stream straight off ONE persistent `206 Partial Content` socket
 *   (matching direct WebDAV latency), while seeks cancel the previous stream immediately
 *   and open a new `Range: bytes=newOffset-` stream without ever downloading the full file.
 * - A strictly bounded RAM cache (256 KiB head + 256 KiB rolling window = max 512 KiB/FD)
 *   absorbs tiny extractor probes and backward seeks in <0.1 ms with zero extra HTTP requests.
 */
class RemoteRangeProxyCallback(
    private val endpoint: SafServerEndpoint,
    private val relativePath: String,
    private val rootDisplayName: String,
    private val httpClient: SafHttpRangeClient,
    initialKnownSize: Long = -1L,
    private val useOpenEndedStreaming: Boolean = true,
    private val headCacheCapacity: Int = DEFAULT_HEAD_CACHE_BYTES,
    private val rollingCacheCapacity: Int = DEFAULT_ROLLING_CACHE_BYTES,
    private val maxForwardSkipBytes: Long = DEFAULT_MAX_FORWARD_SKIP_BYTES,
    private val diagnostics: (SafDiagnosticEvent) -> Unit = {},
) : ProxyFileDescriptorCallback() {

    private val cachedSize = AtomicLong(if (initialKnownSize >= 0L) initialKnownSize else -1L)
    private val released = AtomicBoolean(false)
    private val activeCalls = ConcurrentHashMap.newKeySet<Call>()
    private val activeStreamRef = AtomicReference<SafRangeStream?>(null)
    private val readLock = Any()

    // Bounded in-memory caches (strictly guarded by readLock; <= 512 KiB total per open FD)
    private var headCache: ByteArray? = null
    private var headValidLen: Int = 0
    private var rollingCache: ByteArray? = null
    private var rollingStart: Long = 0L
    private var rollingLen: Int = 0
    private var skipScratch: ByteArray? = null

    // Redacted read-only diagnostic counters
    private val _streamsOpened = AtomicInteger(0)
    private val _streamReuses = AtomicInteger(0)
    private val _cacheHits = AtomicInteger(0)
    private val _seekCount = AtomicInteger(0)
    private val _bytesServed = AtomicLong(0L)

    val isReleased: Boolean get() = released.get()
    val activeCallCount: Int get() = activeCalls.size
    val streamsOpened: Int get() = _streamsOpened.get()
    val streamReuses: Int get() = _streamReuses.get()
    val cacheHits: Int get() = _cacheHits.get()
    val seekCount: Int get() = _seekCount.get()
    val bytesServed: Long get() = _bytesServed.get()

    @Throws(ErrnoException::class)
    override fun onGetSize(): Long {
        if (released.get()) {
            throw ErrnoException("onGetSize", OsConstants.EBADF)
        }
        val known = cachedSize.get()
        if (known >= 0L) return known

        val startedNs = System.nanoTime()
        return try {
            val meta = httpClient.stat(
                endpoint = endpoint,
                relativePath = relativePath,
                rootDisplayName = rootDisplayName,
                onCallCreated = ::registerCall,
                onCallFinished = activeCalls::remove,
            )
            if (meta.isDir) {
                throw ErrnoException("onGetSize", OsConstants.EISDIR)
            }
            val resolvedSize = if (meta.sizeBytes >= 0L) {
                meta.sizeBytes
            } else {
                // Fallback: ask Range 0-0 to discover total size from Content-Range: bytes 0-0/TOTAL
                val probe = httpClient.probeRangeSupport(
                    endpoint = endpoint,
                    relativePath = relativePath,
                    onCallCreated = ::registerCall,
                    onCallFinished = activeCalls::remove,
                )
                probe.contentRange?.totalLength
                    ?: throw ErrnoException("onGetSize", OsConstants.EIO)
            }
            cachedSize.set(resolvedSize)
            diagnostics(
                SafDiagnosticEvent(
                    operation = "onGetSize",
                    protocol = endpoint.protocol.rcloneType,
                    contentLength = resolvedSize,
                    latencyMs = (System.nanoTime() - startedNs) / 1_000_000L,
                ),
            )
            resolvedSize
        } catch (e: ErrnoException) {
            throw e
        } catch (_: FileNotFoundException) {
            throw ErrnoException("onGetSize", OsConstants.ENOENT)
        } catch (_: SafAuthException) {
            throw ErrnoException("onGetSize", OsConstants.EACCES)
        } catch (_: IOException) {
            throw ErrnoException("onGetSize", if (released.get()) OsConstants.ECANCELED else OsConstants.EIO)
        } catch (_: IllegalArgumentException) {
            throw ErrnoException("onGetSize", OsConstants.EINVAL)
        }
    }

    @Throws(ErrnoException::class)
    override fun onRead(offset: Long, size: Int, data: ByteArray): Int {
        if (released.get()) {
            throw ErrnoException("onRead", OsConstants.EBADF)
        }
        if (offset < 0L || size < 0 || size > data.size) {
            throw ErrnoException("onRead", OsConstants.EINVAL)
        }
        if (size == 0) return 0

        val knownSize = cachedSize.get().takeIf { it >= 0L }
        if (knownSize != null && offset >= knownSize) {
            return 0
        }

        val targetBytes = if (knownSize != null) {
            minOf(size.toLong(), knownSize - offset).toInt()
        } else {
            size
        }
        if (targetBytes <= 0) return 0

        val startedNs = System.nanoTime()
        synchronized(readLock) {
            if (released.get()) {
                throw ErrnoException("onRead", OsConstants.EBADF)
            }

            // 1. Fast path: bounded in-memory caches (head 256 KiB + rolling 256 KiB)
            val cachedRead = readFullyFromCaches(offset, targetBytes, data)
            if (cachedRead > 0) {
                _cacheHits.incrementAndGet()
                _bytesServed.addAndGet(cachedRead.toLong())
                diagnostics(
                    SafDiagnosticEvent(
                        operation = "onRead_cache",
                        protocol = endpoint.protocol.rcloneType,
                        offset = offset,
                        requestedBytes = size,
                        receivedBytes = cachedRead,
                        latencyMs = (System.nanoTime() - startedNs) / 1_000_000L,
                        cacheHit = true,
                    ),
                )
                return cachedRead
            }

            var totalCopied = 0
            // Serve partial prefix from cache if available so we fetch only missing tail
            val prefixHit = readPrefixFromCaches(offset, targetBytes, data)
            if (prefixHit > 0) {
                totalCopied = prefixHit
                _cacheHits.incrementAndGet()
            }

            var hasRetriedStream = false
            while (totalCopied < targetBytes) {
                if (released.get()) {
                    throw ErrnoException("onRead", OsConstants.ECANCELED)
                }
                val currentOffset = offset + totalCopied.toLong()
                val remaining = targetBytes - totalCopied
                val knownNow = cachedSize.get().takeIf { it >= 0L }
                if (knownNow != null && currentOffset >= knownNow) break

                var stream = activeStreamRef.get()
                var reused = false
                if (stream != null && !stream.isClosed && !stream.isAtEnd) {
                    val delta = currentOffset - stream.nextOffset
                    when {
                        delta == 0L -> {
                            reused = true
                        }
                        delta in 1L..maxForwardSkipBytes && useOpenEndedStreaming -> {
                            val scratch = skipScratch ?: ByteArray(SKIP_SCRATCH_BYTES).also { skipScratch = it }
                            val skipped = try {
                                stream.discardExactly(delta, scratch) { buf, len, pos ->
                                    recordIntoCaches(pos, buf, 0, len)
                                }
                            } catch (_: IOException) {
                                false
                            }
                            if (skipped && !stream.isAtEnd) {
                                reused = true
                            } else {
                                closeActiveStream()
                                stream = null
                            }
                        }
                        else -> {
                            _seekCount.incrementAndGet()
                            closeActiveStream()
                            stream = null
                        }
                    }
                } else if (stream != null) {
                    closeActiveStream()
                    stream = null
                }

                if (stream == null) {
                    stream = try {
                        openFreshStream(currentOffset, remaining, knownNow)
                    } catch (e: ErrnoException) {
                        if (totalCopied > 0) break else throw e
                    }
                    if (stream == null) break // Real EOF (including 0-byte files)
                    activeStreamRef.set(stream)
                    _streamsOpened.incrementAndGet()
                    stream.totalLength?.let { total ->
                        if (total >= 0L) cachedSize.compareAndSet(-1L, total)
                    }
                } else {
                    _streamReuses.incrementAndGet()
                }

                val readNow = try {
                    stream.readUpTo(data, totalCopied, remaining)
                } catch (e: IOException) {
                    closeActiveStream()
                    if (released.get()) {
                        throw ErrnoException("onRead", OsConstants.ECANCELED)
                    }
                    if (reused && !hasRetriedStream) {
                        // Single reconnect if an idle pooled stream was closed by rclone
                        hasRetriedStream = true
                        continue
                    }
                    if (totalCopied > 0) {
                        break
                    }
                    throw ErrnoException("onRead", OsConstants.EIO)
                }

                if (readNow <= 0) {
                    closeActiveStream()
                    if (reused && !hasRetriedStream) {
                        val sizeNow = cachedSize.get().takeIf { it >= 0L }
                        if (sizeNow == null || currentOffset < sizeNow) {
                            hasRetriedStream = true
                            continue
                        }
                    }
                    break
                }

                recordIntoCaches(currentOffset, data, totalCopied, readNow)
                totalCopied += readNow

                if (stream.isAtEnd) {
                    closeActiveStream()
                }
            }

            if (released.get()) {
                throw ErrnoException("onRead", OsConstants.ECANCELED)
            }

            _bytesServed.addAndGet(totalCopied.toLong())
            diagnostics(
                SafDiagnosticEvent(
                    operation = "onRead",
                    protocol = endpoint.protocol.rcloneType,
                    offset = offset,
                    requestedBytes = size,
                    receivedBytes = totalCopied,
                    latencyMs = (System.nanoTime() - startedNs) / 1_000_000L,
                    cacheHit = prefixHit > 0,
                    streamReused = _streamReuses.get() > 0 && activeStreamRef.get() != null,
                ),
            )
            return totalCopied
        }
    }

    @Throws(ErrnoException::class)
    private fun openFreshStream(offset: Long, requestedBytes: Int, knownTotalSize: Long?): SafRangeStream? {
        return try {
            val maxLen = if (useOpenEndedStreaming) null else requestedBytes.toLong()
            httpClient.openRangeStream(
                endpoint = endpoint,
                relativePath = relativePath,
                offset = offset,
                maxLength = maxLen,
                expectedTotalSize = knownTotalSize,
                onCallCreated = ::registerCall,
                onCallFinished = activeCalls::remove,
            )
        } catch (_: SafRangeNotSupportedException) {
            throw ErrnoException("onRead", OsConstants.ENOTSUP)
        } catch (_: SafAuthException) {
            throw ErrnoException("onRead", OsConstants.EACCES)
        } catch (_: FileNotFoundException) {
            throw ErrnoException("onRead", OsConstants.ENOENT)
        } catch (_: IOException) {
            throw ErrnoException("onRead", if (released.get()) OsConstants.ECANCELED else OsConstants.EIO)
        } catch (_: IllegalArgumentException) {
            throw ErrnoException("onRead", OsConstants.EINVAL)
        }
    }

    private fun registerCall(call: Call) {
        activeCalls.add(call)
        if (released.get()) {
            activeCalls.remove(call)
            runCatching { call.cancel() }
        }
    }

    private fun closeActiveStream() {
        val stream = activeStreamRef.getAndSet(null) ?: return
        stream.close()
    }

    // ---- Bounded in-memory caches (strictly capped; guarded by readLock) ----

    private fun readFullyFromCaches(offset: Long, length: Int, dst: ByteArray): Int {
        // Check head cache first
        val head = headCache
        if (head != null && offset >= 0L && offset + length <= headValidLen.toLong()) {
            System.arraycopy(head, offset.toInt(), dst, 0, length)
            return length
        }
        // Check rolling window cache
        val rolling = rollingCache
        if (rolling != null && rollingLen > 0) {
            val rollingEnd = rollingStart + rollingLen.toLong()
            if (offset >= rollingStart && offset + length <= rollingEnd) {
                val srcPos = (offset - rollingStart).toInt()
                System.arraycopy(rolling, srcPos, dst, 0, length)
                return length
            }
        }
        return 0
    }

    private fun readPrefixFromCaches(offset: Long, length: Int, dst: ByteArray): Int {
        val head = headCache
        if (head != null && offset >= 0L && offset < headValidLen.toLong()) {
            val avail = minOf(length.toLong(), headValidLen.toLong() - offset).toInt()
            if (avail > 0) {
                System.arraycopy(head, offset.toInt(), dst, 0, avail)
                return avail
            }
        }
        val rolling = rollingCache
        if (rolling != null && rollingLen > 0) {
            val rollingEnd = rollingStart + rollingLen.toLong()
            if (offset >= rollingStart && offset < rollingEnd) {
                val avail = minOf(length.toLong(), rollingEnd - offset).toInt()
                if (avail > 0) {
                    System.arraycopy(rolling, (offset - rollingStart).toInt(), dst, 0, avail)
                    return avail
                }
            }
        }
        return 0
    }

    private fun recordIntoCaches(fileOffset: Long, src: ByteArray, srcOffset: Int, len: Int) {
        if (len <= 0 || fileOffset < 0L) return

        // Update contiguous head cache [0, headValidLen)
        if (headCacheCapacity > 0 && fileOffset <= headValidLen.toLong() && fileOffset < headCacheCapacity.toLong()) {
            val head = headCache ?: ByteArray(headCacheCapacity).also { headCache = it }
            val startInHead = fileOffset.toInt()
            val copyLen = minOf(len, headCacheCapacity - startInHead)
            if (copyLen > 0) {
                System.arraycopy(src, srcOffset, head, startInHead, copyLen)
                headValidLen = maxOf(headValidLen, startInHead + copyLen)
            }
        }

        // Update rolling window cache (holds the latest <= rollingCacheCapacity bytes)
        if (rollingCacheCapacity > 0) {
            val rolling = rollingCache ?: ByteArray(rollingCacheCapacity).also { rollingCache = it }
            if (len >= rollingCacheCapacity) {
                val tailSrcStart = srcOffset + (len - rollingCacheCapacity)
                System.arraycopy(src, tailSrcStart, rolling, 0, rollingCacheCapacity)
                rollingStart = fileOffset + (len - rollingCacheCapacity).toLong()
                rollingLen = rollingCacheCapacity
                return
            }

            val rollingEnd = rollingStart + rollingLen.toLong()
            if (rollingLen > 0 && fileOffset == rollingEnd) {
                val combinedLen = rollingLen + len
                if (combinedLen <= rollingCacheCapacity) {
                    System.arraycopy(src, srcOffset, rolling, rollingLen, len)
                    rollingLen = combinedLen
                } else {
                    val drop = combinedLen - rollingCacheCapacity
                    val keep = rollingLen - drop
                    if (keep > 0) {
                        System.arraycopy(rolling, drop, rolling, 0, keep)
                    }
                    System.arraycopy(src, srcOffset, rolling, keep, len)
                    rollingStart += drop.toLong()
                    rollingLen = rollingCacheCapacity
                }
            } else if (rollingLen == 0 || fileOffset < rollingStart || fileOffset > rollingEnd) {
                System.arraycopy(src, srcOffset, rolling, 0, len)
                rollingStart = fileOffset
                rollingLen = len
            }
        }
    }

    @Throws(ErrnoException::class)
    override fun onWrite(offset: Long, size: Int, data: ByteArray): Int {
        throw ErrnoException("onWrite", OsConstants.EROFS)
    }

    @Throws(ErrnoException::class)
    override fun onFsync() {
        // Read-only virtual file descriptor: nothing to flush.
    }

    override fun onRelease() {
        if (released.compareAndSet(false, true)) {
            closeActiveStream()
            val snapshot = activeCalls.toList()
            activeCalls.clear()
            for (call in snapshot) {
                runCatching { call.cancel() }
            }
            diagnostics(
                SafDiagnosticEvent(
                    operation = "onRelease",
                    protocol = endpoint.protocol.rcloneType,
                    receivedBytes = _bytesServed.get().coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                    streamReused = _streamReuses.get() > 0,
                ),
            )
        }
    }

    companion object {
        const val DEFAULT_HEAD_CACHE_BYTES = 256 * 1024 // 256 KiB
        const val DEFAULT_ROLLING_CACHE_BYTES = 256 * 1024 // 256 KiB
        const val DEFAULT_MAX_FORWARD_SKIP_BYTES = 64L * 1024L // 64 KiB
        private const val SKIP_SCRATCH_BYTES = 16 * 1024
    }
}
