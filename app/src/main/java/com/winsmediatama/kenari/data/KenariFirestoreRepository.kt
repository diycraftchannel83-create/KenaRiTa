package com.winsmediatama.kenari.data

import android.content.Context
import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.auth
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.snapshots
import com.winsmediatama.kenari.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.tasks.await

class KenariFirestoreRepository(
    private val db: FirebaseFirestore,
    private val auth: FirebaseAuth = Firebase.auth
) {
    constructor(context: Context) : this(
        FirebaseFirestore.getInstance(
            context.applicationContext.getString(R.string.firestore_database_id)
        )
    )

    private fun requireUserId(): String {
        return auth.currentUser?.uid?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Pengguna harus masuk dengan Google terlebih dahulu.")
    }

    fun observeBirds(userId: String): Flow<List<FirestoreBird>> = flow {
        val uid = requireUserId()
        check(uid == userId) { "Akun Google berubah; akses dibatalkan." }
        val path = "users/$uid/birds"
        emitAll(
            db.collection("users").document(uid).collection("birds")
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(
                        FirestoreBird::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    )
                }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val exceptionToLog = firestoreError ?: (error as? Exception)
                    if (exceptionToLog != null && auth.currentUser?.uid == uid) {
                        handleFirestoreError(exceptionToLog, OperationType.LIST, path)
                    }
                    throw error
                }
        )
    }

    fun observeBreedingAlarms(userId: String): Flow<List<FirestoreBreedingAlarm>> = flow {
        val uid = requireUserId()
        check(uid == userId) { "Akun Google berubah; akses dibatalkan." }
        val path = "users/$uid/breedingAlarms"
        emitAll(
            db.collection("users").document(uid).collection("breedingAlarms")
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(
                        FirestoreBreedingAlarm::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    )
                }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val exceptionToLog = firestoreError ?: (error as? Exception)
                    if (exceptionToLog != null && auth.currentUser?.uid == uid) {
                        handleFirestoreError(exceptionToLog, OperationType.LIST, path)
                    }
                    throw error
                }
        )
    }

    suspend fun getBirdsOnce(userId: String): Result<List<FirestoreBird>> {
        val path = "users/$userId/birds"
        return try {
            val uid = requireUserId()
            check(uid == userId) { "Akun Google berubah; akses dibatalkan." }
            val snap = db.collection("users").document(uid).collection("birds").get().await()
            Result.success(snap.toObjects(FirestoreBird::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.LIST, path)
            Result.failure(e)
        }
    }

    suspend fun getBreedingAlarmsOnce(userId: String): Result<List<FirestoreBreedingAlarm>> {
        val path = "users/$userId/breedingAlarms"
        return try {
            val uid = requireUserId()
            check(uid == userId) { "Akun Google berubah; akses dibatalkan." }
            val snap = db.collection("users").document(uid).collection("breedingAlarms").get().await()
            Result.success(snap.toObjects(FirestoreBreedingAlarm::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.LIST, path)
            Result.failure(e)
        }
    }

    suspend fun upsertBird(
        userId: String,
        bird: BirdEntity,
        fatherRingId: String?,
        motherRingId: String?,
        photoUrlOrUri: String?,
        photoBase64: String?
    ): Result<Unit> {
        val docId = toFirestoreDocId(bird.ringId)
        val path = "users/$userId/birds/$docId"
        return try {
            val uid = requireUserId()
            check(uid == userId) { "Akun Google berubah; menolak penulisan lintas pengguna." }
            val ring = bird.ringId.trim()
            require(ring.isNotEmpty() && ring.length <= 60) { "Nomor ring harus 1-60 karakter." }
            val validSex = bird.sex.takeIf { it in listOf("Jantan", "Betina", "Belum diketahui") } ?: "Belum diketahui"
            val validCategory = bird.category.takeIf { it in listOf("INDUKAN", "ANAKAN") } ?: "INDUKAN"
            val safeName = bird.name.trim().take(100)
            val safeBreed = bird.breed.trim().take(100)
            val safeColor = bird.colorMutation.trim().take(100)
            val safeOrigin = bird.origin.trim().take(150)
            val safeNotes = bird.notes.trim().take(1000)
            val safeCage = bird.cage.trim().take(100)
            val safeFather = fatherRingId?.trim()?.takeIf { it.isNotEmpty() }?.take(60)
            val safeMother = motherRingId?.trim()?.takeIf { it.isNotEmpty() }?.take(60)
            val safePhotoUri = photoUrlOrUri?.trim()?.takeIf { it.isNotEmpty() }?.take(500)
            val safePhotoBase64 = photoBase64?.takeIf { it.isNotEmpty() && it.length <= 350_000 }
            val safeClientCreatedAt = bird.createdAt.coerceAtLeast(0L)

            val docRef = db.collection("users").document(uid).collection("birds").document(docId)
            val existing = docRef.get().await()
            if (!existing.exists()) {
                val createMap = mapOf(
                    "userId" to uid,
                    "ringId" to ring,
                    "name" to safeName,
                    "sex" to validSex,
                    "hatchDate" to bird.hatchDate,
                    "breed" to safeBreed,
                    "colorMutation" to safeColor,
                    "origin" to safeOrigin,
                    "fatherRingId" to safeFather,
                    "motherRingId" to safeMother,
                    "photoUri" to safePhotoUri,
                    "photoBase64" to safePhotoBase64,
                    "notes" to safeNotes,
                    "category" to validCategory,
                    "cage" to safeCage,
                    "clientCreatedAt" to safeClientCreatedAt,
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp()
                ).filterValues { it != null }
                docRef.set(createMap).await()
            } else {
                val updateMap = mapOf<String, Any>(
                    "ringId" to ring,
                    "name" to safeName,
                    "sex" to validSex,
                    "hatchDate" to (bird.hatchDate ?: FieldValue.delete()),
                    "breed" to safeBreed,
                    "colorMutation" to safeColor,
                    "origin" to safeOrigin,
                    "fatherRingId" to (safeFather ?: FieldValue.delete()),
                    "motherRingId" to (safeMother ?: FieldValue.delete()),
                    "photoUri" to (safePhotoUri ?: FieldValue.delete()),
                    "photoBase64" to (safePhotoBase64 ?: FieldValue.delete()),
                    "notes" to safeNotes,
                    "category" to validCategory,
                    "cage" to safeCage,
                    "clientCreatedAt" to safeClientCreatedAt,
                    "updatedAt" to FieldValue.serverTimestamp()
                )
                docRef.update(updateMap).await()
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, path)
            Result.failure(e)
        }
    }

    suspend fun deleteBird(userId: String, ringId: String): Result<Unit> {
        val docId = toFirestoreDocId(ringId)
        val path = "users/$userId/birds/$docId"
        return try {
            val uid = requireUserId()
            check(uid == userId) { "Akun Google berubah; menolak penghapusan lintas pengguna." }
            db.collection("users").document(uid).collection("birds").document(docId).delete().await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, path)
            Result.failure(e)
        }
    }

    suspend fun upsertBreedingAlarm(
        userId: String,
        alarm: BreedingAlarmEntity,
        fatherRingId: String,
        motherRingId: String
    ): Result<Unit> {
        val docId = toFirestoreDocId("${alarm.eggDate}_${fatherRingId}_${motherRingId}")
        val path = "users/$userId/breedingAlarms/$docId"
        return try {
            val uid = requireUserId()
            check(uid == userId) { "Akun Google berubah; menolak penulisan lintas pengguna." }
            require(alarm.eggDate > 0L) { "Tanggal bertelur tidak valid." }
            val safeFather = fatherRingId.trim().take(60)
            val safeMother = motherRingId.trim().take(60)
            require(safeFather.isNotEmpty() && safeMother.isNotEmpty()) { "Indukan jantan dan betina wajib dipilih." }
            val safeNote = alarm.note.trim().take(500)
            val safeClientCreatedAt = alarm.createdAt.coerceAtLeast(0L)

            val docRef = db.collection("users").document(uid).collection("breedingAlarms").document(docId)
            val existing = docRef.get().await()
            if (!existing.exists()) {
                val createMap = mapOf(
                    "userId" to uid,
                    "eggDate" to alarm.eggDate,
                    "fatherRingId" to safeFather,
                    "motherRingId" to safeMother,
                    "note" to safeNote,
                    "clientCreatedAt" to safeClientCreatedAt,
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
                docRef.set(createMap).await()
            } else {
                val updateMap = mapOf<String, Any>(
                    "eggDate" to alarm.eggDate,
                    "fatherRingId" to safeFather,
                    "motherRingId" to safeMother,
                    "note" to safeNote,
                    "clientCreatedAt" to safeClientCreatedAt,
                    "updatedAt" to FieldValue.serverTimestamp()
                )
                docRef.update(updateMap).await()
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, path)
            Result.failure(e)
        }
    }

    suspend fun deleteBreedingAlarm(
        userId: String,
        eggDate: Long,
        fatherRingId: String,
        motherRingId: String
    ): Result<Unit> {
        val docId = toFirestoreDocId("${eggDate}_${fatherRingId}_${motherRingId}")
        val path = "users/$userId/breedingAlarms/$docId"
        return try {
            val uid = requireUserId()
            check(uid == userId) { "Akun Google berubah; menolak penghapusan lintas pengguna." }
            db.collection("users").document(uid).collection("breedingAlarms").document(docId).delete().await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, path)
            Result.failure(e)
        }
    }
}
