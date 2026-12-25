package com.example.preader.data

import android.content.Context
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.preader.domain.ReadingPage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "settings")

private const val TAG = "SettingsRepository"

internal fun sanitizeRatio(ratio: Double): Double =
    if (ratio.isFinite()) ratio.coerceIn(0.0, 1.0) else 0.0

/**
 * Executes async persistence operations strictly in FIFO order and prevents failures
 * from crashing the process, stalling subsequent writes, or hanging awaitPending().
 */
internal class SerialWriteQueue(
    scope: CoroutineScope,
    private val onError: (Throwable) -> Unit
) {
    private sealed interface QueuedItem {
        class Operation(val block: suspend () -> Unit) : QueuedItem
        class Marker(val deferred: CompletableDeferred<Unit>) : QueuedItem
    }

    private val channel = Channel<QueuedItem>(Channel.UNLIMITED)

    init {
        val job = scope.launch {
            for (item in channel) {
                when (item) {
                    is QueuedItem.Operation -> {
                        try {
                            item.block()
                        } catch (e: CancellationException) {
                            if (!currentCoroutineContext().isActive) {
                                throw e
                            }
                            onError(e)
                        } catch (e: Throwable) {
                            onError(e)
                        }
                    }
                    is QueuedItem.Marker -> item.deferred.complete(Unit)
                }
            }
        }
        job.invokeOnCompletion {
            channel.close()
            while (true) {
                val pending = channel.tryReceive().getOrNull() ?: break
                if (pending is QueuedItem.Marker) {
                    pending.deferred.complete(Unit)
                }
            }
        }
    }

    fun enqueue(operation: suspend () -> Unit): Boolean {
        return channel.trySend(QueuedItem.Operation(operation)).isSuccess
    }

    suspend fun awaitPending() {
        val marker = CompletableDeferred<Unit>()
        if (channel.trySend(QueuedItem.Marker(marker)).isSuccess) {
            marker.await()
        }
    }
}

// Process-wide scope and FIFO queue so saves triggered from lifecycle/onDispose are not cancelled
// on navigation and cannot overtake each other on Dispatchers.IO.
private val persistenceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
private val persistenceQueue = SerialWriteQueue(
    scope = persistenceScope,
    onError = { error -> Log.e(TAG, "Failed to persist reading progress", error) }
)

class SettingsRepository(context: Context) {

    private val appContext = context.applicationContext
    private val PAGES_KEY = stringPreferencesKey("pages_history")
    
    // Configured JSON to ignore unknown keys for backwards compatibility
    private val json = Json { ignoreUnknownKeys = true }

    val pagesFlow: Flow<List<ReadingPage>> = appContext.dataStore.data.map { preferences ->
        val jsonString = preferences[PAGES_KEY] ?: "[]"
        try {
            json.decodeFromString<List<ReadingPage>>(jsonString)
        } catch (e: Exception) {
            emptyList()
        }
    }

    suspend fun addOrUpdatePage(page: ReadingPage) {
        appContext.dataStore.edit { preferences ->
            val jsonString = preferences[PAGES_KEY] ?: "[]"
            val currentPages = try {
                json.decodeFromString<List<ReadingPage>>(jsonString).toMutableList()
            } catch (e: Exception) {
                mutableListOf()
            }

            val existingIndex = currentPages.indexOfFirst { it.id == page.id }
            if (existingIndex != -1) {
                // Update existing page but preserve firstOpenedAt to maintain order
                val existingPage = currentPages[existingIndex]
                currentPages[existingIndex] = page.copy(firstOpenedAt = existingPage.firstOpenedAt)
            } else {
                currentPages.add(page)
            }

            // Sort by firstOpenedAt (first open - first display implies descending or ascending? 
            // "first open - first display" means oldest first or newest first? 
            // Usually history is newest first, but "first open - first display" translates to sorting by firstOpenedAt ascending or descending. 
            // Actually, "Порядок списка: first open - first display. Файлы отображаются в том порядке, в котором они были впервые добавлены в историю. Повторное открытие файла не меняет его позицию в списке."
            // This means we just append and keep the original insertion order, which is sorting by firstOpenedAt ascending, or simply appending.
            
            // To ensure strict order according to firstOpenedAt:
            currentPages.sortBy { it.firstOpenedAt }

            preferences[PAGES_KEY] = json.encodeToString(currentPages)
        }
    }

    fun updateProgressAsync(pageId: String, positionRatio: Double, progressPercent: Int) {
        val safeRatio = sanitizeRatio(positionRatio)
        val safePercent = progressPercent.coerceIn(0, 100)
        persistenceQueue.enqueue {
            updateProgress(pageId, safeRatio, safePercent)
        }
    }

    suspend fun awaitPendingWrites() {
        persistenceQueue.awaitPending()
    }

    suspend fun updateProgress(pageId: String, positionRatio: Double, progressPercent: Int) {
        val clampedRatio = sanitizeRatio(positionRatio)
        val clampedPercent = progressPercent.coerceIn(0, 100)
        appContext.dataStore.edit { preferences ->
            val jsonString = preferences[PAGES_KEY] ?: "[]"
            val currentPages = try {
                json.decodeFromString<List<ReadingPage>>(jsonString).toMutableList()
            } catch (e: Exception) {
                return@edit
            }

            val existingIndex = currentPages.indexOfFirst { it.id == pageId }
            if (existingIndex != -1) {
                currentPages[existingIndex] = currentPages[existingIndex].copy(
                    positionRatio = clampedRatio,
                    progressPercent = clampedPercent
                )
                preferences[PAGES_KEY] = json.encodeToString(currentPages)
            }
        }
    }

    suspend fun resetProgress(pageId: String) {
        updateProgress(pageId, 0.0, 0)
    }

    suspend fun deletePage(pageId: String) {
        appContext.dataStore.edit { preferences ->
            val jsonString = preferences[PAGES_KEY] ?: "[]"
            val currentPages = try {
                json.decodeFromString<List<ReadingPage>>(jsonString).toMutableList()
            } catch (e: Exception) {
                mutableListOf()
            }

            val existingIndex = currentPages.indexOfFirst { it.id == pageId }
            if (existingIndex != -1) {
                currentPages.removeAt(existingIndex)
                preferences[PAGES_KEY] = json.encodeToString(currentPages)
            }
        }
    }
}
