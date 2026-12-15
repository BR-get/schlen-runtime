// SPDX-FileCopyrightText: 2026 Shundebo
// SPDX-License-Identifier: Apache-2.0

package top.schlen.terminal.runtime

import top.schlen.terminal.ipc.OperationDto
import top.schlen.terminal.ipc.OperationPage
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

class OperationRegistry {
    private val operations = ConcurrentHashMap<String, OperationDto>()
    private val order = mutableListOf<String>()
    private val sequence = AtomicLong(0)

    @Synchronized
    fun create(type: String, targetType: String, targetId: String, requestedBy: String = "runtime"): OperationDto {
        val id = "op-${sequence.incrementAndGet()}"
        val now = System.currentTimeMillis()
        val op = OperationDto(
            id, type, targetType, targetId, "running", 0, "Running", now, now, now, 0L,
            requestedBy, id, false, null, null, null, null, 1,
        )
        operations[id] = op
        order += id
        return op
    }

    @Synchronized
    fun complete(id: String, label: String = "Completed", resultRef: String? = null): OperationDto? {
        val old = operations[id] ?: return null
        val now = System.currentTimeMillis()
        val updated = OperationDto(
            old.id, old.type, old.targetType, old.targetId, "completed", 100, label,
            old.createdAt, now, old.startedAt, now, old.requestedBy, old.idempotencyKey,
            old.cancelRequested, null, null, old.resumePayloadRef, resultRef, old.protocolVersion,
        )
        operations[id] = updated
        return updated
    }

    @Synchronized
    fun progress(id: String, percent: Int, label: String): OperationDto? {
        val old = operations[id] ?: return null
        val updated = OperationDto(
            old.id, old.type, old.targetType, old.targetId, "running", percent.coerceIn(0, 100), label,
            old.createdAt, System.currentTimeMillis(), old.startedAt, 0L, old.requestedBy, old.idempotencyKey,
            old.cancelRequested, old.errorCode, old.errorMessage, old.resumePayloadRef, old.resultRef, old.protocolVersion,
        )
        operations[id] = updated
        return updated
    }

    @Synchronized
    fun fail(id: String, code: String, message: String): OperationDto? {
        val old = operations[id] ?: return null
        val now = System.currentTimeMillis()
        val updated = OperationDto(
            old.id, old.type, old.targetType, old.targetId, "failed", old.progress, message,
            old.createdAt, now, old.startedAt, now, old.requestedBy, old.idempotencyKey,
            old.cancelRequested, code, message, old.resumePayloadRef, old.resultRef, old.protocolVersion,
        )
        operations[id] = updated
        return updated
    }

    fun get(id: String?): OperationDto {
        val existing = id?.let { operations[it] }
        if (existing != null) return existing
        val now = System.currentTimeMillis()
        return OperationDto(
            id ?: "", "", "", "", "failed", 0, "Unknown operation", now, now, 0L, now,
            "runtime", "", false, "NOT_FOUND", "Unknown operation", null, null, 1,
        )
    }

    fun list(): OperationPage = OperationPage(order.mapNotNull { operations[it] }, null, operations.size)

    fun count(): Int = operations.size
}
