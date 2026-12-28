package com.example.provider

import android.os.ProxyFileDescriptorCallback
import android.system.ErrnoException
import android.system.OsConstants
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import okhttp3.Call

/**
 * Thread-safe [ProxyFileDescriptorCallback] backed by stateless HTTP `Range` requests
 * against KiwaSync's running `rclone serve` HTTP/WebDAV instance.
 *
 * - Never downloads the entire file into memory or disk.
 * - Supports arbitrary offsets, partial reads, random seeks, and concurrent opens.
 * - Handles empty (0-byte) files and EOF cleanly by returning `0`.
 * - Surfaces errors explicitly via [ErrnoException] if the server ignores HTTP `Range`,
 *   denies authentication, drops the connection, or disappears.
 * - Cancels every in-flight HTTP call immediately when [onRelease] runs.
 */
class RemoteRangeProxyCallback(
    private val endpoint: SafServerEndpoint,
    private val relativePath: String,
    private val rootDisplayName: String,
    private val httpClient: SafHttpRangeClient,
    initialKnownSize: Long = -1L,
) : ProxyFileDescriptorCallback() {

    private val cachedSize = AtomicLong(if (initialKnownSize >= 0L) initialKnownSize else -1L)
    private val released = AtomicBoolean(false)
    private val activeCalls = ConcurrentHashMap.newKeySet<Call>()

    val isReleased: Boolean
        get() = released.get()

    val activeCallCount: Int
        get() = activeCalls.size

    @Throws(ErrnoException::class)
    override fun onGetSize(): Long {
        if (released.get()) {
            throw ErrnoException("onGetSize", OsConstants.EBADF)
        }
        val known = cachedSize.get()
        if (known >= 0L) return known

        return try {
            val meta = httpClient.stat(endpoint, relativePath, rootDisplayName)
            if (meta.isDir) {
                throw ErrnoException("onGetSize", OsConstants.EISDIR)
            }
            if (meta.sizeBytes < 0L) {
                throw ErrnoException("onGetSize", OsConstants.EIO)
            }
            cachedSize.set(meta.sizeBytes)
            meta.sizeBytes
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
            return 0 // Standard EOF (including empty 0-byte files)
        }

        return try {
            val read = httpClient.readRange(
                endpoint = endpoint,
                relativePath = relativePath,
                offset = offset,
                requestedSize = size,
                destination = data,
                expectedTotalSize = knownSize,
                onCallCreated = { call ->
                    activeCalls.add(call)
                    if (released.get()) {
                        activeCalls.remove(call)
                        call.cancel()
                    }
                },
                onCallFinished = { call ->
                    activeCalls.remove(call)
                },
            )
            if (released.get()) {
                throw ErrnoException("onRead", OsConstants.ECANCELED)
            }
            read
        } catch (e: ErrnoException) {
            throw e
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
            val snapshot = activeCalls.toList()
            activeCalls.clear()
            for (call in snapshot) {
                runCatching { call.cancel() }
            }
        }
    }
}
