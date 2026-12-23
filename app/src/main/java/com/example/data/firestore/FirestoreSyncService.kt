package com.example.data.firestore

import android.content.Context
import android.util.Log
import com.example.data.firestore.model.FirestoreLedgerBook
import com.example.data.firestore.model.FirestoreTransactionRecord
import com.example.data.model.LedgerBook
import com.example.data.model.TransactionRecord
import com.example.data.repository.LedgerRepository
import com.google.firebase.auth.FirebaseUser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface SyncStatus {
    data object Idle : SyncStatus
    data object Syncing : SyncStatus
    data class Synced(val lastSyncMillis: Long) : SyncStatus
    data class Error(val message: String) : SyncStatus
}

class FirestoreSyncService(
    private val firestoreRepository: FirestoreRepository,
    private val ledgerRepository: LedgerRepository,
    private val scope: CoroutineScope
) {
    private val _syncStatus = MutableStateFlow<SyncStatus>(SyncStatus.Idle)
    val syncStatus: StateFlow<SyncStatus> = _syncStatus.asStateFlow()

    private var activeUser: FirebaseUser? = null
    private var syncJob: Job? = null
    private var observeBooksJob: Job? = null
    private var observeTxJob: Job? = null
    private var isApplyingRemoteUpdates = false

    fun onUserAuthenticated(user: FirebaseUser?) {
        if (user == null) {
            syncJob?.cancel()
            syncJob = null
            observeBooksJob?.cancel()
            observeBooksJob = null
            observeTxJob?.cancel()
            observeTxJob = null
            activeUser = null
            _syncStatus.value = SyncStatus.Idle
            return
        }

        if (activeUser?.uid == user.uid && observeBooksJob?.isActive == true) {
            return
        }

        activeUser = user
        syncJob?.cancel()
        observeBooksJob?.cancel()
        observeTxJob?.cancel()

        syncJob = scope.launch {
            try {
                _syncStatus.value = SyncStatus.Syncing
                firestoreRepository.saveUserProfile(
                    userId = user.uid,
                    email = user.email ?: "",
                    displayName = user.displayName ?: "User",
                    photoUrl = user.photoUrl?.toString() ?: ""
                )
                performFullSync(user.uid)
                startRealtimeSync(user.uid)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("FirestoreSyncService", "Error during initial user sync", e)
                _syncStatus.value = SyncStatus.Error(e.localizedMessage ?: "Sync error")
            }
        }
    }

    suspend fun triggerManualSync(): Boolean = withContext(Dispatchers.IO) {
        val user = activeUser ?: return@withContext false
        try {
            _syncStatus.value = SyncStatus.Syncing
            performFullSync(user.uid)
            _syncStatus.value = SyncStatus.Synced(System.currentTimeMillis())
            true
        } catch (e: Exception) {
            Log.e("FirestoreSyncService", "Manual sync failed", e)
            _syncStatus.value = SyncStatus.Error(e.localizedMessage ?: "Manual sync failed")
            false
        }
    }

    private suspend fun performFullSync(userId: String) = withContext(Dispatchers.IO) {
        // 1. Fetch remote data from Firestore
        val remoteBooks = firestoreRepository.getBooksDirect(userId)
        val remoteTransactions = firestoreRepository.getTransactionsDirect(userId)

        // 2. Fetch local data from Room
        val localBooks = ledgerRepository.getActiveBooksDirect()
        val localTransactions = ledgerRepository.getAllTransactionsDirect()

        // 3. Push any local books/transactions to Firestore if missing on remote
        val remoteBookIds = remoteBooks.map { it.id }.toSet()
        val remoteTxIds = remoteTransactions.map { it.id }.toSet()

        for (localBook in localBooks) {
            if (!remoteBookIds.contains(localBook.id.toString())) {
                try {
                    firestoreRepository.saveBook(userId, FirestoreLedgerBook.fromLocal(localBook, userId))
                } catch (e: Exception) {
                    Log.e("FirestoreSyncService", "Error syncing local book ${localBook.id}", e)
                }
            }
        }

        for (localTx in localTransactions) {
            if (!remoteTxIds.contains(localTx.id.toString())) {
                try {
                    firestoreRepository.saveTransaction(userId, FirestoreTransactionRecord.fromLocal(localTx, userId))
                } catch (e: Exception) {
                    Log.e("FirestoreSyncService", "Error syncing local tx ${localTx.id}", e)
                }
            }
        }

        // 4. Merge any remote books/transactions that are not yet local
        isApplyingRemoteUpdates = true
        try {
            val localBookIds = localBooks.map { it.id }.toSet()
            val localTxIds = localTransactions.map { it.id }.toSet()

            for (rBook in remoteBooks) {
                val localB = rBook.toLocalLedgerBook()
                if (!localBookIds.contains(localB.id)) {
                    ledgerRepository.insertBook(localB)
                }
            }

            for (rTx in remoteTransactions) {
                val localT = rTx.toLocalTransactionRecord()
                if (!localTxIds.contains(localT.id)) {
                    ledgerRepository.insertTransaction(localT)
                }
            }
        } finally {
            isApplyingRemoteUpdates = false
        }

        _syncStatus.value = SyncStatus.Synced(System.currentTimeMillis())
    }

    suspend fun checkAndRestorePreviousData(userId: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        try {
            _syncStatus.value = SyncStatus.Syncing
            val remoteBooks = firestoreRepository.getBooksDirect(userId)
            val remoteTransactions = firestoreRepository.getTransactionsDirect(userId)
            if (remoteBooks.isNotEmpty() || remoteTransactions.isNotEmpty()) {
                isApplyingRemoteUpdates = true
                try {
                    val mergedBooks = remoteBooks.map { it.toLocalLedgerBook() }
                    val mergedTxs = remoteTransactions.map { it.toLocalTransactionRecord() }
                    ledgerRepository.restoreAllData(mergedBooks, mergedTxs)
                } finally {
                    isApplyingRemoteUpdates = false
                }
                _syncStatus.value = SyncStatus.Synced(System.currentTimeMillis())
                Pair(true, "Restored ${remoteBooks.size} books and ${remoteTransactions.size} records from cloud.")
            } else {
                _syncStatus.value = SyncStatus.Synced(System.currentTimeMillis())
                Pair(false, "No previous cloud records found. Starting clean.")
            }
        } catch (e: Exception) {
            Log.e("FirestoreSyncService", "Failed to check and restore cloud records", e)
            _syncStatus.value = SyncStatus.Error(e.localizedMessage ?: "Sync error")
            Pair(false, "Connected to cloud. Starting ledger.")
        }
    }

    private fun startRealtimeSync(userId: String) {
        observeBooksJob?.cancel()
        observeTxJob?.cancel()

        observeBooksJob = firestoreRepository.observeBooks(userId)
            .onEach { books ->
                if (isApplyingRemoteUpdates || books.isEmpty()) return@onEach
                withContext(Dispatchers.IO) {
                    for (book in books) {
                        val local = book.toLocalLedgerBook()
                        val existing = ledgerRepository.getBookByIdDirect(local.id)
                        if (existing == null) {
                            ledgerRepository.createBook(
                                name = local.name,
                                currencySymbol = local.currencySymbol,
                                currencyCode = local.currencyCode,
                                colorHex = local.colorHex,
                                iconName = local.iconName
                            )
                        } else {
                            ledgerRepository.updateBook(local)
                        }
                    }
                }
            }
            .catch { e -> Log.e("FirestoreSyncService", "Books stream error", e) }
            .launchIn(scope)

        observeTxJob = firestoreRepository.observeTransactions(userId)
            .onEach { txs ->
                if (isApplyingRemoteUpdates || txs.isEmpty()) return@onEach
                withContext(Dispatchers.IO) {
                    for (tx in txs) {
                        val local = tx.toLocalTransactionRecord()
                        ledgerRepository.insertOrUpdateTransaction(local)
                    }
                }
            }
            .catch { e -> Log.e("FirestoreSyncService", "Transactions stream error", e) }
            .launchIn(scope)
    }

    // Handlers called when user modifies data locally
    fun onLocalBookSaved(book: LedgerBook) {
        val user = activeUser ?: return
        if (isApplyingRemoteUpdates) return
        scope.launch(Dispatchers.IO) {
            try {
                firestoreRepository.saveBook(user.uid, FirestoreLedgerBook.fromLocal(book, user.uid))
            } catch (e: Exception) {
                Log.e("FirestoreSyncService", "Failed to sync book to Firestore", e)
            }
        }
    }

    fun onLocalBookDeleted(bookId: Long) {
        val user = activeUser ?: return
        if (isApplyingRemoteUpdates) return
        scope.launch(Dispatchers.IO) {
            try {
                firestoreRepository.deleteBook(user.uid, bookId.toString())
            } catch (e: Exception) {
                Log.e("FirestoreSyncService", "Failed to delete book in Firestore", e)
            }
        }
    }

    fun onLocalTransactionSaved(tx: TransactionRecord) {
        val user = activeUser ?: return
        if (isApplyingRemoteUpdates) return
        scope.launch(Dispatchers.IO) {
            try {
                firestoreRepository.saveTransaction(user.uid, FirestoreTransactionRecord.fromLocal(tx, user.uid))
            } catch (e: Exception) {
                Log.e("FirestoreSyncService", "Failed to sync transaction to Firestore", e)
            }
        }
    }

    fun onLocalTransactionDeleted(txId: Long) {
        val user = activeUser ?: return
        if (isApplyingRemoteUpdates) return
        scope.launch(Dispatchers.IO) {
            try {
                firestoreRepository.deleteTransaction(user.uid, txId.toString())
            } catch (e: Exception) {
                Log.e("FirestoreSyncService", "Failed to delete transaction in Firestore", e)
            }
        }
    }
}
