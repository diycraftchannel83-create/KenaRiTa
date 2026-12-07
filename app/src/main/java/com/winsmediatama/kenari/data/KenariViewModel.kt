package com.winsmediatama.kenari.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.room.withTransaction
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.google.firebase.firestore.FirebaseFirestoreException
import com.winsmediatama.kenari.notifications.HatchReminderWorker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Calendar
import java.util.concurrent.TimeUnit

sealed interface SyncStatus {
    data object Idle : SyncStatus
    data object Syncing : SyncStatus
    data class Active(val lastSyncedAt: Long) : SyncStatus
    data class Paused(val reason: String) : SyncStatus
    data class Error(val message: String) : SyncStatus
}

class KenariViewModel(
    private val appContext: Context,
    private val db: KenariDatabase,
    private val firestoreRepo: KenariFirestoreRepository,
    private val prefsRepo: UserPreferencesRepository,
    private val currentUserId: String
) : ViewModel() {

    private val repository = BirdRepository(db.birdDao())
    private val alarmDao = db.breedingAlarmDao()
    private val workManager = WorkManager.getInstance(appContext)

    val birds: StateFlow<List<BirdEntity>> = repository.birds
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val breedingAlarms: StateFlow<List<BreedingAlarmEntity>> = alarmDao.observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val userPreferences: StateFlow<UserPreferences> = prefsRepo.preferencesFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), UserPreferences())

    private val _syncStatus = MutableStateFlow<SyncStatus>(SyncStatus.Idle)
    val syncStatus: StateFlow<SyncStatus> = _syncStatus.asStateFlow()

    private var realtimeBirdsJob: Job? = null
    private var realtimeAlarmsJob: Job? = null
    private var initialUploadDone = false

    init {
        viewModelScope.launch {
            repository.seedDemoIfEmpty()
            prefsRepo.preferencesFlow.collectLatest { prefs ->
                if (prefs.autoRealtimeSyncEnabled) {
                    startRealtimeSync()
                } else {
                    stopRealtimeSync()
                    _syncStatus.value = SyncStatus.Paused("Sinkronisasi real-time dijeda")
                }
            }
        }
    }

    fun startRealtimeSync() {
        if (currentUserId.isBlank()) return
        if (realtimeBirdsJob?.isActive == true && realtimeAlarmsJob?.isActive == true) return

        _syncStatus.value = SyncStatus.Syncing

        realtimeBirdsJob?.cancel()
        realtimeBirdsJob = viewModelScope.launch {
            firestoreRepo.observeBirds(currentUserId)
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val rootError = firestoreError ?: error
                    Log.w(TAG, "Real-time bird sync error", rootError)
                    _syncStatus.value = SyncStatus.Error(
                        rootError.localizedMessage ?: "Gagal menyinkronkan data kenari"
                    )
                }
                .collect { cloudBirds ->
                    mergeCloudBirdsToRoom(cloudBirds)
                    if (!initialUploadDone) {
                        initialUploadDone = true
                        pushLocalRecordsToCloud(cloudBirds)
                    }
                    val now = System.currentTimeMillis()
                    prefsRepo.setLastCloudSyncAt(now)
                    _syncStatus.value = SyncStatus.Active(now)
                }
        }

        realtimeAlarmsJob?.cancel()
        realtimeAlarmsJob = viewModelScope.launch {
            firestoreRepo.observeBreedingAlarms(currentUserId)
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val rootError = firestoreError ?: error
                    Log.w(TAG, "Real-time alarm sync error", rootError)
                    _syncStatus.value = SyncStatus.Error(
                        rootError.localizedMessage ?: "Gagal menyinkronkan jadwal breeding"
                    )
                }
                .collect { cloudAlarms ->
                    mergeCloudAlarmsToRoom(cloudAlarms)
                    val now = System.currentTimeMillis()
                    prefsRepo.setLastCloudSyncAt(now)
                    _syncStatus.value = SyncStatus.Active(now)
                }
        }
    }

    fun stopRealtimeSync() {
        realtimeBirdsJob?.cancel()
        realtimeBirdsJob = null
        realtimeAlarmsJob?.cancel()
        realtimeAlarmsJob = null
    }

    private suspend fun pushLocalRecordsToCloud(cloudBirds: List<FirestoreBird>) {
        val localBirds = repository.birds.first()
        val cloudRings = cloudBirds.map { it.ringId }.toSet()
        val ringById = localBirds.associate { it.id to it.ringId }

        localBirds.filterNot { it.origin.startsWith("Demo") && it.ringId in cloudRings }.forEach { bird ->
            if (bird.ringId !in cloudRings) {
                val (photoUriToStore, photoBase64) = prepareCloudPhoto(bird)
                firestoreRepo.upsertBird(
                    userId = currentUserId,
                    bird = bird,
                    fatherRingId = bird.fatherId?.let { ringById[it] },
                    motherRingId = bird.motherId?.let { ringById[it] },
                    photoUrlOrUri = photoUriToStore,
                    photoBase64 = photoBase64
                )
            }
        }

        val localAlarms = alarmDao.observeAll().first()
        val cloudAlarmsResult = firestoreRepo.getBreedingAlarmsOnce(currentUserId)
        val cloudAlarmKeys = cloudAlarmsResult.getOrNull()?.map {
            "${it.eggDate}_${it.fatherRingId}_${it.motherRingId}"
        }?.toSet().orEmpty()

        localAlarms.forEach { alarm ->
            val fatherRing = ringById[alarm.fatherId] ?: return@forEach
            val motherRing = ringById[alarm.motherId] ?: return@forEach
            val key = "${alarm.eggDate}_${fatherRing}_${motherRing}"
            if (key !in cloudAlarmKeys) {
                firestoreRepo.upsertBreedingAlarm(currentUserId, alarm, fatherRing, motherRing)
            }
        }
    }

    private suspend fun mergeCloudBirdsToRoom(cloudBirds: List<FirestoreBird>) {
        if (cloudBirds.isEmpty()) return
        val known = repository.birds.first().associateBy { it.ringId }.toMutableMap()
        val parentRefs = mutableMapOf<String, Pair<String?, String?>>()

        cloudBirds.forEach { doc ->
            val ring = doc.ringId.ifBlank { doc.id }
            val existing = known[ring]
            val localPhoto = resolveLocalPhotoFromCloud(ring, existing?.photoUri, doc)

            val candidate = BirdEntity(
                id = existing?.id ?: 0L,
                ringId = ring,
                name = doc.name,
                sex = doc.sex.ifBlank { "Belum diketahui" },
                hatchDate = doc.hatchDate,
                breed = doc.breed,
                colorMutation = doc.colorMutation,
                origin = doc.origin,
                fatherId = existing?.fatherId,
                motherId = existing?.motherId,
                photoUri = localPhoto,
                notes = doc.notes,
                category = doc.category.ifBlank { "INDUKAN" },
                cage = doc.cage,
                createdAt = if (doc.clientCreatedAt > 0L) doc.clientCreatedAt else (existing?.createdAt ?: System.currentTimeMillis())
            )

            val saved = if (existing == null) {
                val id = db.birdDao().insert(candidate)
                candidate.copy(id = id)
            } else if (!existing.origin.startsWith("Demo") || doc.origin != existing.origin || doc.name != existing.name || doc.notes != existing.notes || doc.cage != existing.cage) {
                db.birdDao().update(candidate)
                candidate
            } else {
                existing
            }
            known[ring] = saved
            parentRefs[ring] = doc.fatherRingId to doc.motherRingId
        }

        parentRefs.forEach { (ring, parents) ->
            val bird = known[ring] ?: return@forEach
            val resolvedFatherId = parents.first?.let { known[it]?.id } ?: bird.fatherId
            val resolvedMotherId = parents.second?.let { known[it]?.id } ?: bird.motherId
            if (resolvedFatherId != bird.fatherId || resolvedMotherId != bird.motherId) {
                db.birdDao().update(bird.copy(fatherId = resolvedFatherId, motherId = resolvedMotherId))
            }
        }
    }

    private suspend fun mergeCloudAlarmsToRoom(cloudAlarms: List<FirestoreBreedingAlarm>) {
        if (cloudAlarms.isEmpty()) return
        val allBirds = repository.birds.first()
        val byRing = allBirds.associateBy { it.ringId }
        val byId = allBirds.associate { it.id to it.ringId }
        val existingAlarmKeys = alarmDao.observeAll().first().map { alarm ->
            "${alarm.eggDate}_${byId[alarm.fatherId]}_${byId[alarm.motherId]}"
        }.toSet()

        cloudAlarms.forEach { doc ->
            val eggDate = doc.eggDate
            if (eggDate <= 0L) return@forEach
            val father = byRing[doc.fatherRingId] ?: return@forEach
            val mother = byRing[doc.motherRingId] ?: return@forEach
            val key = "${eggDate}_${father.ringId}_${mother.ringId}"
            if (key !in existingAlarmKeys) {
                val insertedId = alarmDao.insert(
                    BreedingAlarmEntity(
                        eggDate = eggDate,
                        fatherId = father.id,
                        motherId = mother.id,
                        note = doc.note,
                        createdAt = if (doc.clientCreatedAt > 0L) doc.clientCreatedAt else System.currentTimeMillis()
                    )
                )
                scheduleReminders(
                    BreedingAlarmEntity(
                        id = insertedId,
                        eggDate = eggDate,
                        fatherId = father.id,
                        motherId = mother.id,
                        note = doc.note
                    )
                )
            }
        }
    }

    fun syncCloud(onResult: (Result<String>) -> Unit) {
        viewModelScope.launch {
            _syncStatus.value = SyncStatus.Syncing
            runCatching {
                val cloudBirdsBefore = firestoreRepo.getBirdsOnce(currentUserId).getOrThrow()
                val cloudRings = cloudBirdsBefore.map { it.ringId }.toSet()
                val localBirds = repository.birds.first()
                val localAlarms = alarmDao.observeAll().first()
                val ringById = localBirds.associate { it.id to it.ringId }

                localBirds.filterNot { it.origin.startsWith("Demo") && it.ringId in cloudRings }.forEach { bird ->
                    val (photoUriToStore, photoBase64) = prepareCloudPhoto(bird)
                    firestoreRepo.upsertBird(
                        userId = currentUserId,
                        bird = bird,
                        fatherRingId = bird.fatherId?.let { ringById[it] },
                        motherRingId = bird.motherId?.let { ringById[it] },
                        photoUrlOrUri = photoUriToStore,
                        photoBase64 = photoBase64
                    ).getOrThrow()
                }

                localAlarms.forEach { alarm ->
                    val fatherRing = ringById[alarm.fatherId] ?: return@forEach
                    val motherRing = ringById[alarm.motherId] ?: return@forEach
                    firestoreRepo.upsertBreedingAlarm(currentUserId, alarm, fatherRing, motherRing).getOrThrow()
                }

                val cloudBirds = firestoreRepo.getBirdsOnce(currentUserId).getOrThrow()
                mergeCloudBirdsToRoom(cloudBirds)

                val cloudAlarms = firestoreRepo.getBreedingAlarmsOnce(currentUserId).getOrThrow()
                mergeCloudAlarmsToRoom(cloudAlarms)

                val now = System.currentTimeMillis()
                prefsRepo.setLastCloudSyncAt(now)
                _syncStatus.value = SyncStatus.Active(now)
                "Sinkronisasi selesai. Data lokal dan data cloud Firebase berhasil digabung secara real-time."
            }.onFailure { err ->
                _syncStatus.value = SyncStatus.Error(err.localizedMessage ?: "Sinkronisasi gagal")
            }.let(onResult)
        }
    }

    fun exportBackup(uri: Uri, onResult: (Result<Unit>) -> Unit) {
        viewModelScope.launch {
            runCatching {
                BackupManager.export(
                    appContext,
                    uri,
                    repository.birds.first(),
                    alarmDao.observeAll().first()
                )
            }.let(onResult)
        }
    }

    fun restoreBackup(uri: Uri, onResult: (Result<BackupManager.Restored>) -> Unit) {
        viewModelScope.launch {
            runCatching {
                val restored = BackupManager.import(appContext, uri)
                db.withTransaction {
                    alarmDao.deleteAll()
                    db.birdDao().deleteAll()
                    db.birdDao().insertAll(restored.birds)
                    alarmDao.insertAll(restored.alarms)
                }
                restored.alarms.forEach { scheduleReminders(it) }
                val ringById = restored.birds.associate { it.id to it.ringId }
                restored.birds.forEach { bird ->
                    val (photoUriToStore, photoBase64) = prepareCloudPhoto(bird)
                    firestoreRepo.upsertBird(
                        userId = currentUserId,
                        bird = bird,
                        fatherRingId = bird.fatherId?.let { ringById[it] },
                        motherRingId = bird.motherId?.let { ringById[it] },
                        photoUrlOrUri = photoUriToStore,
                        photoBase64 = photoBase64
                    )
                }
                restored.alarms.forEach { alarm ->
                    val fatherRing = ringById[alarm.fatherId] ?: return@forEach
                    val motherRing = ringById[alarm.motherId] ?: return@forEach
                    firestoreRepo.upsertBreedingAlarm(currentUserId, alarm, fatherRing, motherRing)
                }
                restored
            }.let(onResult)
        }
    }

    fun save(bird: BirdEntity, onResult: (Result<Long>) -> Unit) {
        viewModelScope.launch {
            val persistedPhotoBird = persistPickedPhotoLocally(bird)
            val saveResult = repository.save(persistedPhotoBird)
            saveResult.onSuccess { savedId ->
                val savedBird = persistedPhotoBird.copy(id = savedId)
                val allBirds = repository.birds.first()
                val ringById = allBirds.associate { it.id to it.ringId }
                val (photoUriToStore, photoBase64) = prepareCloudPhoto(savedBird)
                firestoreRepo.upsertBird(
                    userId = currentUserId,
                    bird = savedBird,
                    fatherRingId = savedBird.fatherId?.let { ringById[it] },
                    motherRingId = savedBird.motherId?.let { ringById[it] },
                    photoUrlOrUri = photoUriToStore,
                    photoBase64 = photoBase64
                ).onFailure { err ->
                    _syncStatus.value = SyncStatus.Error(err.localizedMessage ?: "Gagal sinkronisasi ke cloud")
                }
            }
            onResult(saveResult)
        }
    }

    fun delete(bird: BirdEntity) {
        viewModelScope.launch {
            repository.delete(bird)
            firestoreRepo.deleteBird(currentUserId, bird.ringId)
                .onFailure { err ->
                    _syncStatus.value = SyncStatus.Error(err.localizedMessage ?: "Gagal menghapus data di cloud")
                }
        }
    }

    fun saveBreedingAlarm(alarm: BreedingAlarmEntity, onResult: (Result<Long>) -> Unit) {
        viewModelScope.launch {
            val result = runCatching {
                val id = if (alarm.id == 0L) alarmDao.insert(alarm) else {
                    alarmDao.update(alarm)
                    alarm.id
                }
                val savedAlarm = alarm.copy(id = id)
                scheduleReminders(savedAlarm)
                val allBirds = repository.birds.first()
                val ringById = allBirds.associate { it.id to it.ringId }
                val fatherRing = ringById[savedAlarm.fatherId]
                val motherRing = ringById[savedAlarm.motherId]
                if (!fatherRing.isNullOrBlank() && !motherRing.isNullOrBlank()) {
                    firestoreRepo.upsertBreedingAlarm(currentUserId, savedAlarm, fatherRing, motherRing)
                        .onFailure { err ->
                            _syncStatus.value = SyncStatus.Error(err.localizedMessage ?: "Gagal menyinkronkan jadwal")
                        }
                }
                id
            }
            onResult(result)
        }
    }

    fun deleteBreedingAlarm(alarm: BreedingAlarmEntity) {
        viewModelScope.launch {
            cancelReminders(alarm.id)
            val allBirds = repository.birds.first()
            val ringById = allBirds.associate { it.id to it.ringId }
            alarmDao.delete(alarm)
            val fatherRing = ringById[alarm.fatherId]
            val motherRing = ringById[alarm.motherId]
            if (!fatherRing.isNullOrBlank() && !motherRing.isNullOrBlank()) {
                firestoreRepo.deleteBreedingAlarm(currentUserId, alarm.eggDate, fatherRing, motherRing)
            }
        }
    }

    fun setSelectedTab(tab: Int) {
        viewModelScope.launch { prefsRepo.setSelectedTab(tab) }
    }

    fun setCategoryFilter(filter: String) {
        viewModelScope.launch { prefsRepo.setCategoryFilter(filter) }
    }

    fun setMasteranTrack(trackIndex: Int) {
        viewModelScope.launch { prefsRepo.setMasteranTrack(trackIndex) }
    }

    fun setMasteranRepeat(enabled: Boolean) {
        viewModelScope.launch { prefsRepo.setMasteranRepeat(enabled) }
    }

    fun setAutoRealtimeSync(enabled: Boolean) {
        viewModelScope.launch { prefsRepo.setAutoRealtimeSync(enabled) }
    }

    private suspend fun persistPickedPhotoLocally(bird: BirdEntity): BirdEntity = withContext(Dispatchers.IO) {
        val rawUri = bird.photoUri ?: return@withContext bird
        if (!rawUri.startsWith("content://")) return@withContext bird
        val copied = runCatching {
            val uri = Uri.parse(rawUri)
            val bytes = appContext.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            if (bytes != null && bytes.isNotEmpty()) {
                val file = File(appContext.filesDir, "kenari_photos/${toFirestoreDocId(bird.ringId)}.jpg")
                file.parentFile?.mkdirs()
                file.writeBytes(bytes)
                Uri.fromFile(file).toString()
            } else {
                rawUri
            }
        }.getOrDefault(rawUri)
        bird.copy(photoUri = copied)
    }

    private suspend fun prepareCloudPhoto(bird: BirdEntity): Pair<String?, String?> = withContext(Dispatchers.IO) {
        val source = bird.photoUri
        when {
            source.isNullOrBlank() -> null to null
            source.startsWith("https://") -> source to null
            source.startsWith("android.resource://") -> source to null
            source.startsWith("content://") || source.startsWith("file://") -> {
                val compressed = compressPhotoToBase64(Uri.parse(source))
                null to compressed
            }
            else -> null to null
        }
    }

    private fun compressPhotoToBase64(uri: Uri): String? {
        return runCatching {
            val bytes = if (uri.scheme == "file") {
                File(uri.path ?: "").takeIf { it.exists() }?.readBytes()
            } else {
                appContext.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            } ?: return null

            val original = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
            val maxEdge = 480
            val scale = minOf(1f, maxEdge.toFloat() / maxOf(original.width, original.height))
            val scaled = if (scale < 1f) {
                Bitmap.createScaledBitmap(
                    original,
                    (original.width * scale).toInt().coerceAtLeast(1),
                    (original.height * scale).toInt().coerceAtLeast(1),
                    true
                )
            } else {
                original
            }
            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, 70, out)
            if (scaled != original) scaled.recycle()
            original.recycle()
            val encoded = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
            if (encoded.length <= 350_000) encoded else null
        }.getOrNull()
    }

    private suspend fun resolveLocalPhotoFromCloud(
        ringId: String,
        existingLocalUri: String?,
        doc: FirestoreBird
    ): String? = withContext(Dispatchers.IO) {
        val cloudBase64 = doc.photoBase64
        if (!cloudBase64.isNullOrBlank()) {
            val file = File(appContext.filesDir, "kenari_cloud_photos/${toFirestoreDocId(ringId)}.jpg")
            if (!file.exists() || existingLocalUri.isNullOrBlank() || !existingLocalUri.startsWith("file://")) {
                runCatching {
                    val bytes = Base64.decode(cloudBase64, Base64.DEFAULT)
                    file.parentFile?.mkdirs()
                    file.writeBytes(bytes)
                }
            }
            if (file.exists()) return@withContext Uri.fromFile(file).toString()
        }
        val cloudUri = doc.photoUri
        when {
            !cloudUri.isNullOrBlank() && (cloudUri.startsWith("https://") || cloudUri.startsWith("android.resource://")) -> cloudUri
            !existingLocalUri.isNullOrBlank() -> existingLocalUri
            else -> null
        }
    }

    private fun scheduleReminders(alarm: BreedingAlarmEntity) {
        cancelReminders(alarm.id)
        val hatchDate = alarm.eggDate + 14L * 24 * 60 * 60 * 1000
        scheduleOne(
            alarm.id,
            "day_before",
            hatchDate - 24L * 60 * 60 * 1000,
            "Besok telur kenari diprediksi menetas",
            "Besok adalah perkiraan hari menetas. Siapkan pemeriksaan telur."
        )
        scheduleOne(
            alarm.id,
            "hatch_day",
            hatchDate,
            "Hari ini perkiraan telur kenari menetas",
            "Hari H penetasan. Periksa telur dan kondisi indukan."
        )
    }

    private fun scheduleOne(id: Long, event: String, dateMillis: Long, title: String, detail: String) {
        val calendar = Calendar.getInstance().apply {
            timeInMillis = dateMillis
            set(Calendar.HOUR_OF_DAY, 9)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        if (calendar.timeInMillis <= System.currentTimeMillis()) return
        val delay = calendar.timeInMillis - System.currentTimeMillis()
        val request = OneTimeWorkRequestBuilder<HatchReminderWorker>()
            .setInitialDelay(delay, TimeUnit.MILLISECONDS)
            .setInputData(
                workDataOf(
                    "event" to event,
                    "title" to title,
                    "detail" to detail,
                    "notificationId" to (id * 10 + if (event == "day_before") 1 else 2).toInt()
                )
            )
            .build()
        workManager.enqueueUniqueWork("hatch_alarm_${id}_${event}", ExistingWorkPolicy.REPLACE, request)
    }

    private fun cancelReminders(id: Long) {
        workManager.cancelUniqueWork("hatch_alarm_${id}_day_before")
        workManager.cancelUniqueWork("hatch_alarm_${id}_hatch_day")
    }

    override fun onCleared() {
        stopRealtimeSync()
        db.close()
        super.onCleared()
    }

    private companion object {
        const val TAG = "KenariVM"
    }
}
