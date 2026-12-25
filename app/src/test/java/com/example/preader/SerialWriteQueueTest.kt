package com.example.preader

import com.example.preader.data.SerialWriteQueue
import com.example.preader.data.sanitizeRatio
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SerialWriteQueueTest {

    @Test
    fun executesWritesStrictlyInFifoOrder() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val recorded = mutableListOf<Int>()
            val queue = SerialWriteQueue(scope = scope, onError = { throw it })

            assertTrue(queue.enqueue {
                delay(40)
                recorded.add(50)
            })
            assertTrue(queue.enqueue {
                recorded.add(0)
            })
            assertTrue(queue.enqueue {
                delay(10)
                recorded.add(75)
            })

            queue.awaitPending()

            assertEquals(listOf(50, 0, 75), recorded)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun catchesOperationErrorAndContinuesProcessing() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val errors = mutableListOf<Throwable>()
            val recorded = mutableListOf<String>()
            val queue = SerialWriteQueue(scope = scope, onError = { errors.add(it) })

            queue.enqueue { recorded.add("first") }
            queue.enqueue { throw IllegalStateException("disk full") }
            queue.enqueue { recorded.add("third") }

            queue.awaitPending()

            assertEquals(listOf("first", "third"), recorded)
            assertEquals(1, errors.size)
            assertEquals("disk full", errors.single().message)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun catchesInternalCancellationExceptionAndContinuesProcessing() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val errors = mutableListOf<Throwable>()
            val recorded = mutableListOf<String>()
            val queue = SerialWriteQueue(scope = scope, onError = { errors.add(it) })

            assertTrue(queue.enqueue { recorded.add("first") })
            assertTrue(queue.enqueue { throw CancellationException("inner timeout") })
            assertTrue(queue.enqueue { recorded.add("third") })

            queue.awaitPending()

            assertEquals(listOf("first", "third"), recorded)
            assertEquals(1, errors.size)
            assertEquals("inner timeout", errors.single().message)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun cancelledScopeClosesQueueAndDoesNotHangAwaitPending() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val queue = SerialWriteQueue(scope = scope, onError = {})

        scope.cancel()
        queue.awaitPending()
        scope.coroutineContext.job.join()
        assertFalse(queue.enqueue { })
    }

    @Test
    fun sanitizeRatioHandlesNonFiniteAndOutOfBoundsValues() {
        assertEquals(0.0, sanitizeRatio(Double.NaN), 0.0)
        assertEquals(0.0, sanitizeRatio(Double.POSITIVE_INFINITY), 0.0)
        assertEquals(0.0, sanitizeRatio(Double.NEGATIVE_INFINITY), 0.0)
        assertEquals(0.0, sanitizeRatio(-0.1), 0.0)
        assertEquals(1.0, sanitizeRatio(1.2), 0.0)
        assertEquals(0.42, sanitizeRatio(0.42), 0.0)
    }
}
